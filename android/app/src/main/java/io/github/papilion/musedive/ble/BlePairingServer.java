package io.github.papilion.musedive.ble;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattServer;
import android.bluetooth.BluetoothGattServerCallback;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertiseSettings;
import android.bluetooth.le.BluetoothLeAdvertiser;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;

import java.io.ByteArrayOutputStream;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import io.github.papilion.musedive.protocol.BleFraming;
import io.github.papilion.musedive.protocol.MuseBridge;
import io.github.papilion.musedive.protocol.PairingRecord;
import io.github.papilion.musedive.protocol.PairingSession;

/**
 * BLE pairing peripheral: advertises the Muse gadget setup service so a second
 * phone running the official Muse app can provision this one, the same route
 * upstream offers on iPhone. A phone cannot pair with itself.
 *
 * <p>Wire compatibility is the point, so the service/characteristic UUIDs, the
 * 0xFE chunk framing (3-byte header, 160-byte packet cap, 8192-byte message cap),
 * the action names, the status strings, the plaintext-after-hello refusal, the
 * allowed server hosts and the /fetch_vms credential check all match upstream's
 * MuseBLEConstants / MuseBLEFraming / MuseBLEPeripheral. The crypto state machine and
 * all message routing live in protocol.PairingSession (framing in
 * protocol.BleFraming); this class is only the GATT transport.
 *
 * <p>Android differences, stated plainly:
 * <ul>
 *   <li>The advertised name is "MG-and" (upstream iOS: "MG-ios", Mac: "MG-mac").
 *       Six bytes, so name plus one 128-bit service UUID fits a legacy packet.
 *   <li>Android's AdvertiseData cannot carry a custom local name — it can only
 *       include the adapter's name. So while pairing runs we temporarily rename
 *       the Bluetooth adapter to MG-and and restore the old name on stop. If the
 *       rename is refused we still advertise the service UUID, which upstream
 *       found to be the part the Muse app actually requires. Unverified on
 *       hardware; see notes.
 *   <li>RX/TX properties mirror upstream (RX write + write-without-response,
 *       TX read + notify) plus the CCCD descriptor Android needs for notify.
 * </ul>
 *
 * <p>No token is ever logged. Callbacks arrive on the main thread.
 */
public final class BlePairingServer {

    public static final String ADVERTISED_NAME = "MG-and";
    static final UUID SERVICE = UUID.fromString(PairingRecord.BleConstants.SERVICE_UUID);
    static final UUID RX = UUID.fromString(PairingRecord.BleConstants.RX_UUID);
    static final UUID TX = UUID.fromString(PairingRecord.BleConstants.TX_UUID);
    private static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    private static final long CHUNK_STAGGER_MS = 50;
    public interface Listener {
        void onStatus(String status, boolean running);
        /** Return null when the record was stored, else a user-facing error. */
        String onPaired(PairingRecord record);
    }

    private final Context ctx;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());

    private BluetoothAdapter adapter;
    private BluetoothGattServer gatt;
    private BluetoothLeAdvertiser advertiser;
    private BluetoothGattCharacteristic txChar;
    private BluetoothDevice central;
    private PairingSession session;
    private String savedAdapterName;
    private boolean renamed;
    private volatile boolean running;
    private boolean verifying;
    private int mtu = 23;
    private byte[] lastTx = new byte[0];
    private int generation;

    private final ArrayDeque<byte[]> txQueue = new ArrayDeque<>();
    private boolean txTimer;

    private final BleFraming.Assembler assembler = new BleFraming.Assembler();
    // Prepared (long) write accumulation
    private final ByteArrayOutputStream prepared = new ByteArrayOutputStream();

    public BlePairingServer(Context ctx, Listener listener) {
        this.ctx = ctx.getApplicationContext();
        this.listener = listener;
    }

    public boolean isRunning() {
        return running;
    }

    /** Caller has already secured BLUETOOTH_ADVERTISE/CONNECT (API 31+). */
    @SuppressLint("MissingPermission")
    public void start(String rawToken) {
        String token = rawToken == null ? "" : rawToken.trim();
        if (!token.startsWith("mgst_") || token.length() < 12) {
            status("mgst_ 로 시작하는 Muse SDK 토큰을 입력해 주세요.", false);
            return;
        }
        stop();
        BluetoothManager bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
        adapter = bm == null ? null : bm.getAdapter();
        if (adapter == null || !adapter.isMultipleAdvertisementSupported()) {
            status("이 기기는 블루투스 LE 광고를 지원하지 않습니다.", false);
            return;
        }
        if (!adapter.isEnabled()) {
            status("설정에서 블루투스를 켜고 다시 시도해 주세요.", false);
            return;
        }
        session = new PairingSession(token);
        verifying = false;
        generation++;

        BluetoothGattService service =
                new BluetoothGattService(SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY);
        BluetoothGattCharacteristic rx = new BluetoothGattCharacteristic(RX,
                BluetoothGattCharacteristic.PROPERTY_WRITE
                        | BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                BluetoothGattCharacteristic.PERMISSION_WRITE);
        txChar = new BluetoothGattCharacteristic(TX,
                BluetoothGattCharacteristic.PROPERTY_READ
                        | BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                BluetoothGattCharacteristic.PERMISSION_READ);
        BluetoothGattDescriptor cccd = new BluetoothGattDescriptor(CCCD,
                BluetoothGattDescriptor.PERMISSION_READ | BluetoothGattDescriptor.PERMISSION_WRITE);
        txChar.addDescriptor(cccd);
        service.addCharacteristic(rx);
        service.addCharacteristic(txChar);

        gatt = bm.openGattServer(ctx, gattCallback);
        if (gatt == null) {
            status("블루투스 GATT 서버를 열지 못했습니다.", false);
            return;
        }
        running = true;
        status("블루투스 페어링을 시작하는 중입니다.", true);
        if (!gatt.addService(service)) {
            status("페어링 서비스를 등록하지 못했습니다.", false);
            stop();
        }
        // Advertising starts from onServiceAdded.
    }

    @SuppressLint("MissingPermission")
    public void stop() {
        generation++;
        running = false;
        if (advertiser != null) {
            try { advertiser.stopAdvertising(advertiseCallback); } catch (RuntimeException ignored) { }
            advertiser = null;
        }
        if (gatt != null) {
            try { gatt.close(); } catch (RuntimeException ignored) { }
            gatt = null;
        }
        if (renamed && adapter != null && savedAdapterName != null) {
            try { adapter.setName(savedAdapterName); } catch (RuntimeException ignored) { }
        }
        renamed = false;
        savedAdapterName = null;
        central = null;
        txChar = null;
        session = null;
        verifying = false;
        mtu = 23;
        lastTx = new byte[0];
        txQueue.clear();
        txTimer = false;
        assembler.reset();
        prepared.reset();
    }

    @SuppressLint("MissingPermission")
    private void advertise() {
        advertiser = adapter.getBluetoothLeAdvertiser();
        if (advertiser == null) {
            status("이 기기는 블루투스 LE 광고를 지원하지 않습니다.", false);
            stop();
            return;
        }
        // See class comment: Android advertises the adapter name or no name.
        try {
            savedAdapterName = adapter.getName();
            renamed = adapter.setName(ADVERTISED_NAME);
        } catch (RuntimeException e) {
            renamed = false;
        }
        AdvertiseSettings settings = new AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                .setConnectable(true)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                .build();
        AdvertiseData data = new AdvertiseData.Builder()
                .setIncludeDeviceName(renamed)
                .addServiceUuid(new ParcelUuid(SERVICE))
                .build();
        advertiser.startAdvertising(settings, data, advertiseCallback);
    }

    private final AdvertiseCallback advertiseCallback = new AdvertiseCallback() {
        @Override public void onStartSuccess(AdvertiseSettings inEffect) {
            main.post(() -> status("다른 폰의 Muse 앱에서 " + ADVERTISED_NAME
                    + " 를 선택해 주세요. (커뮤니티 기기 허용 필요)", true));
        }

        @Override public void onStartFailure(int errorCode) {
            main.post(() -> {
                status("블루투스 광고를 시작하지 못했습니다 (코드 " + errorCode + ").", false);
                stop();
            });
        }
    };

    // ------------------------------------------------------------------ GATT

    private final BluetoothGattServerCallback gattCallback = new BluetoothGattServerCallback() {
        @Override public void onServiceAdded(int status, BluetoothGattService service) {
            main.post(() -> {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    status("페어링 서비스를 등록하지 못했습니다 (코드 " + status + ").", false);
                    stop();
                    return;
                }
                advertise();
            });
        }

        @Override public void onConnectionStateChange(BluetoothDevice device, int status, int newState) {
            main.post(() -> {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    if (central == null) {
                        central = device;
                        status("다른 폰이 연결됐습니다. 페어링을 진행 중입니다.", true);
                    }
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED
                        && central != null && central.getAddress().equals(device.getAddress())) {
                    // Same reset upstream does on unsubscribe: a half-finished
                    // session must not carry keys into the next connection.
                    central = null;
                    txQueue.clear();
                    txTimer = false;
                    verifying = false;
                    mtu = 23;
                    assembler.reset();
                    prepared.reset();
                    if (session != null) session.reset();
                    if (running) status("연결이 끊겼습니다. 다른 폰에서 다시 선택해 주세요.", true);
                }
            });
        }

        @Override public void onMtuChanged(BluetoothDevice device, int newMtu) {
            main.post(() -> mtu = Math.max(23, newMtu));
        }

        @Override public void onCharacteristicReadRequest(BluetoothDevice device, int requestId,
                int offset, BluetoothGattCharacteristic characteristic) {
            main.post(() -> {
                if (gatt == null) return;
                if (!TX.equals(characteristic.getUuid()) || !isCentral(device)) {
                    gatt.sendResponse(device, requestId, BluetoothGatt.GATT_READ_NOT_PERMITTED, offset, null);
                    return;
                }
                if (offset > lastTx.length) {
                    gatt.sendResponse(device, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null);
                    return;
                }
                gatt.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset,
                        Arrays.copyOfRange(lastTx, offset, lastTx.length));
            });
        }

        @Override public void onCharacteristicWriteRequest(BluetoothDevice device, int requestId,
                BluetoothGattCharacteristic characteristic, boolean preparedWrite,
                boolean responseNeeded, int offset, byte[] value) {
            byte[] v = value == null ? new byte[0] : value.clone();
            main.post(() -> {
                if (gatt == null) return;
                if (!RX.equals(characteristic.getUuid()) || !isCentral(device)) {
                    if (responseNeeded) {
                        gatt.sendResponse(device, requestId,
                                BluetoothGatt.GATT_WRITE_NOT_PERMITTED, offset, null);
                    }
                    return;
                }
                if (responseNeeded) {
                    gatt.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, v);
                }
                if (preparedWrite) {
                    if (offset == 0) prepared.reset();
                    prepared.write(v, 0, v.length);
                    return;
                }
                feed(v);
            });
        }

        @Override public void onExecuteWrite(BluetoothDevice device, int requestId, boolean execute) {
            main.post(() -> {
                if (gatt != null) {
                    gatt.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null);
                }
                byte[] all = prepared.toByteArray();
                prepared.reset();
                if (execute && all.length > 0 && isCentral(device)) feed(all);
            });
        }

        @Override public void onDescriptorWriteRequest(BluetoothDevice device, int requestId,
                BluetoothGattDescriptor descriptor, boolean preparedWrite,
                boolean responseNeeded, int offset, byte[] value) {
            main.post(() -> {
                if (gatt == null) return;
                descriptor.setValue(value);
                if (responseNeeded) {
                    gatt.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value);
                }
                drainTx();
            });
        }

        @Override public void onDescriptorReadRequest(BluetoothDevice device, int requestId,
                int offset, BluetoothGattDescriptor descriptor) {
            main.post(() -> {
                if (gatt != null) {
                    gatt.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset,
                            descriptor.getValue());
                }
            });
        }

        @Override public void onNotificationSent(BluetoothDevice device, int status) {
            // The 50 ms stagger timer drives the queue; nothing to do here.
        }
    };

    private boolean isCentral(BluetoothDevice device) {
        if (central == null) central = device; // first writer wins, as upstream's first subscriber
        return central.getAddress().equals(device.getAddress());
    }

    // ------------------------------------------------- transport <-> session

    private void feed(byte[] packet) {
        byte[] message = assembler.feed(packet);
        if (message == null) return;
        int gen = generation;
        main.postDelayed(() -> {
            if (gen == generation && session != null) onMessage(message);
        }, 20);
    }

    /** All protocol routing lives in PairingSession; this is only the wire. */
    private void onMessage(byte[] message) {
        sendAll(session.handleMessage(message));
        PairingRecord record = session.takeProvisionedRecord();
        if (record == null || verifying) return;
        verifying = true;
        int gen = generation;
        new Thread(() -> {
            boolean authOk = MuseBridge.verifyPairing(record);
            main.post(() -> {
                if (gen != generation || session == null) return;
                verifying = false;
                String saveError = authOk ? listener.onPaired(record) : null;
                boolean saved = authOk && saveError == null;
                sendAll(session.finishProvision(authOk, saved));
                if (!authOk) {
                    status("받은 자격증명을 서버에서 확인하지 못했습니다.", true);
                } else if (!saved) {
                    status(saveError, false);
                    stop();
                } else {
                    status("Muse와 연결됐습니다 (" + session.nodeId + ").", false);
                    int stopGen = generation;
                    main.postDelayed(() -> {
                        if (stopGen == generation) stop();
                    }, 1200);
                }
            });
        }, "musedive-ble-verify").start();
    }

    private void sendAll(List<byte[]> messages) {
        for (byte[] m : messages) {
            // Upstream chunks JSON and sends a bare plaintext status raw.
            if (m.length == 0 || m[0] != '{') {
                txQueue.add(m);
            } else {
                try {
                    txQueue.addAll(BleFraming.encodeChunks(m, mtu));
                } catch (Exception ignored) {
                    // Oversized reply: dropped rather than truncated, as upstream.
                }
            }
        }
        drainTx();
    }

    @SuppressLint("MissingPermission")
    private void drainTx() {
        if (txTimer || txQueue.isEmpty() || gatt == null || txChar == null || central == null) return;
        byte[] next = txQueue.peek();
        lastTx = next;
        txChar.setValue(next);
        boolean sent;
        try {
            sent = gatt.notifyCharacteristicChanged(central, txChar, false);
        } catch (RuntimeException e) {
            sent = false;
        }
        if (!sent) return; // retried on the next enqueue / descriptor write
        txQueue.poll();
        txTimer = true;
        int gen = generation;
        main.postDelayed(() -> {
            if (gen != generation) return;
            txTimer = false;
            drainTx();
        }, CHUNK_STAGGER_MS);
    }

    private void status(String text, boolean isRunning) {
        main.post(() -> listener.onStatus(text, isRunning));
    }
}
