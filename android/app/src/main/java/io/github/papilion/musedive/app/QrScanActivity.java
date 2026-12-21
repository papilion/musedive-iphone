package io.github.papilion.musedive.app;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.graphics.SurfaceTexture;
import android.graphics.drawable.GradientDrawable;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.provider.Settings;
import android.util.Size;
import android.view.Gravity;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.LuminanceSource;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.ReaderException;
import com.google.zxing.Result;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.github.papilion.musedive.app.Ui.s;

/**
 * Scan one QR code and hand the text back. Camera2 directly - a TextureView
 * preview and a YUV ImageReader - with ZXing core doing the decoding. No
 * CameraX, no Play services, so this works on a phone without Google's stack
 * and the only library in the app is one pure-Java jar.
 *
 * <p>The contract is small on purpose: {@link Activity#RESULT_OK} with the
 * decoded text in {@link #EXTRA_QR_TEXT}, whatever that text is. Whether it is
 * pairing JSON, and whether that JSON is any good, is the caller's judgement -
 * this screen must not grow a second copy of the pairing rules. Cancelling,
 * or leaving, is RESULT_CANCELED with nothing.
 *
 * <p>Camera permission is asked here and nowhere else: a user who never scans
 * is never asked. Frames are decoded on the camera thread and dropped while
 * one is in flight, nothing is stored, nothing is logged (a pairing QR carries
 * tokens), and the camera is closed the moment the screen pauses. QR codes
 * carry their own orientation, so frames need no rotation before decoding;
 * every fourth frame is also tried inverted, for a white-on-black code.
 */
public final class QrScanActivity extends Activity {

    public static final String EXTRA_QR_TEXT = "qr_text";
    private static final int REQ_CAMERA = 71;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Object lock = new Object();
    private final AtomicBoolean decoding = new AtomicBoolean();
    private final AtomicBoolean delivered = new AtomicBoolean();
    private final QRCodeReader qr = new QRCodeReader();
    private final Map<DecodeHintType, Object> hints = new EnumMap<>(DecodeHintType.class);

    private FrameLayout host;
    private TextureView texture;
    private TextView status;
    private Button permissionButton;

    private HandlerThread thread;
    private Handler cameraHandler;
    private CameraDevice device;
    private CameraCaptureSession session;
    private ImageReader reader;
    private Size previewSize;
    private Size readerSize;
    private int sensorOrientation = 90;
    private volatile boolean resumed;
    private volatile boolean opening;
    private boolean asked;
    private long frames;

    public QrScanActivity() {
        // A pairing QR is dense (it carries tokens), so effort beats frame rate:
        // frames that arrive while one decodes are dropped anyway.
        hints.put(DecodeHintType.TRY_HARDER, Boolean.TRUE);
        hints.put(DecodeHintType.CHARACTER_SET, "UTF-8");
    }

    // -------------------------------------------------------------------- ui

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        LinearLayout col = Ui.column(this);
        col.setBackgroundColor(0xFF000000);

        status = new TextView(this);
        status.setText(s("QR 코드를 화면 안에 비춰 주세요.", "Point the camera at the QR code."));
        status.setTextSize(16);
        status.setTextColor(0xFFFFFFFF);
        status.setPadding(Ui.dp(this, 20), Ui.dp(this, 18), Ui.dp(this, 20), Ui.dp(this, 12));
        col.addView(status);

        host = new FrameLayout(this);
        texture = new TextureView(this);
        texture.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) {
                maybeOpen();
            }
            @Override public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) { }
            @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
                closeCamera();
                return true;
            }
            @Override public void onSurfaceTextureUpdated(SurfaceTexture st) { }
        });
        host.addView(texture, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER));
        // A guide, not a crop: the whole frame is decoded, so a code outside
        // the square still reads. The square just tells the hand where to aim.
        View guide = new View(this);
        GradientDrawable frame = new GradientDrawable();
        frame.setColor(0x00000000);
        frame.setCornerRadius(Ui.dp(this, 18));
        frame.setStroke(Ui.dp(this, 2), Ui.ORANGE);
        guide.setBackground(frame);
        guide.setClickable(false);
        int side = Ui.dp(this, 260);
        host.addView(guide, new FrameLayout.LayoutParams(side, side, Gravity.CENTER));
        col.addView(host, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        permissionButton = Ui.primary(this,
                s("카메라 권한 허용", "Allow camera"), v -> requestCamera());
        permissionButton.setVisibility(View.GONE);
        LinearLayout.LayoutParams bp = Ui.row(this, 12);
        bp.leftMargin = bp.rightMargin = Ui.dp(this, 20);
        col.addView(permissionButton, bp);

        Button cancel = Ui.button(this, s("취소", "Cancel"), v -> {
            setResult(RESULT_CANCELED);
            finish();
        });
        LinearLayout.LayoutParams cp = Ui.row(this, 12);
        cp.leftMargin = cp.rightMargin = Ui.dp(this, 20);
        cp.bottomMargin = Ui.dp(this, 20);
        col.addView(cancel, cp);
        setContentView(col);
    }

    private void say(String text) {
        main.post(() -> status.setText(text));
    }

    // ------------------------------------------------------------- permission

    private boolean granted() {
        return checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestCamera() {
        asked = true;
        if (!shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)
                && permissionButton.getTag() != null) {
            // Denied for good: the system dialog would not appear again.
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + getPackageName())));
            return;
        }
        requestPermissions(new String[] { Manifest.permission.CAMERA }, REQ_CAMERA);
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions,
            int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request != REQ_CAMERA) return;
        if (granted()) {
            permissionButton.setVisibility(View.GONE);
            status.setText(s("QR 코드를 화면 안에 비춰 주세요.",
                    "Point the camera at the QR code."));
            maybeOpen();
        } else {
            permissionButton.setTag("denied");
            permissionButton.setVisibility(View.VISIBLE);
            permissionButton.setText(shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)
                    ? s("카메라 권한 허용", "Allow camera")
                    : s("설정에서 카메라 허용하기", "Allow camera in settings"));
            status.setText(s("QR을 읽으려면 카메라 권한이 필요합니다. 이 화면에서만 씁니다.",
                    "Scanning needs the camera. It is used on this screen only."));
        }
    }

    // -------------------------------------------------------------- lifecycle

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        thread = new HandlerThread("musedive-qr");
        thread.start();
        cameraHandler = new Handler(thread.getLooper());
        if (granted()) {
            permissionButton.setVisibility(View.GONE);
            maybeOpen();
        } else if (!asked) {
            requestCamera();
        } else {
            permissionButton.setVisibility(View.VISIBLE);
        }
    }

    @Override protected void onPause() {
        resumed = false;
        closeCamera();
        if (thread != null) {
            thread.quitSafely();
            thread = null;
            cameraHandler = null;
        }
        super.onPause();
    }

    private void closeCamera() {
        synchronized (lock) {
            opening = false;
            if (session != null) { session.close(); session = null; }
            if (device != null) { device.close(); device = null; }
            if (reader != null) { reader.close(); reader = null; }
        }
    }

    // ----------------------------------------------------------------- camera

    private void maybeOpen() {
        if (!resumed || !granted() || !texture.isAvailable() || cameraHandler == null) return;
        synchronized (lock) {
            if (device != null || opening) return;
            opening = true;
        }
        cameraHandler.post(this::open);
    }

    private void open() {
        try {
            CameraManager manager = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
            String id = chooseCamera(manager);
            if (id == null) {
                opening = false;
                say(s("이 기기에서 쓸 수 있는 카메라가 없습니다.",
                        "No usable camera on this device."));
                return;
            }
            if (!granted()) { opening = false; return; }
            manager.openCamera(id, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice d) {
                    synchronized (lock) {
                        opening = false;
                        if (!resumed) { d.close(); return; }
                        device = d;
                    }
                    startSession(d);
                }
                @Override public void onDisconnected(CameraDevice d) {
                    d.close();
                    synchronized (lock) { if (device == d) device = null; opening = false; }
                }
                @Override public void onError(CameraDevice d, int error) {
                    d.close();
                    synchronized (lock) { if (device == d) device = null; opening = false; }
                    say(s("카메라를 열지 못했습니다 (오류 " + error + "). 다른 앱이 쓰고 있는지 확인해 주세요.",
                            "Could not open the camera (error " + error + ")."));
                }
            }, cameraHandler);
        } catch (CameraAccessException | SecurityException | IllegalArgumentException e) {
            opening = false;
            say(s("카메라를 열지 못했습니다: " + e.getMessage(),
                    "Could not open the camera: " + e.getMessage()));
        }
    }

    /** Back camera if there is one; sizes are settled here too. */
    private String chooseCamera(CameraManager manager) throws CameraAccessException {
        String fallback = null;
        for (String id : manager.getCameraIdList()) {
            CameraCharacteristics c = manager.getCameraCharacteristics(id);
            StreamConfigurationMap map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            if (map == null || map.getOutputSizes(ImageFormat.YUV_420_888) == null) continue;
            Integer facing = c.get(CameraCharacteristics.LENS_FACING);
            if (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) {
                settleSizes(c, map);
                return id;
            }
            if (fallback == null) fallback = id;
        }
        if (fallback != null) {
            CameraCharacteristics c = manager.getCameraCharacteristics(fallback);
            settleSizes(c, c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP));
        }
        return fallback;
    }

    private void settleSizes(CameraCharacteristics c, StreamConfigurationMap map) {
        Integer orientation = c.get(CameraCharacteristics.SENSOR_ORIENTATION);
        sensorOrientation = orientation == null ? 90 : orientation;
        // Decode stream first: the largest YUV up to 1920 x 1440, because a
        // token-carrying QR has small modules and resolution is what reads it.
        readerSize = largestWithin(map.getOutputSizes(ImageFormat.YUV_420_888), 1920, 1440);
        // Preview in the same aspect, so what the user frames is what decodes
        // (mismatched aspects make the HAL crop one of them).
        Size[] previews = map.getOutputSizes(SurfaceTexture.class);
        previewSize = null;
        if (previews != null && readerSize != null) {
            double want = (double) readerSize.getWidth() / readerSize.getHeight();
            for (Size size : previews) {
                if (size.getWidth() > 1920 || size.getHeight() > 1440) continue;
                double aspect = (double) size.getWidth() / size.getHeight();
                if (Math.abs(aspect - want) > 0.02) continue;
                if (previewSize == null
                        || Math.abs(size.getWidth() - 1280) < Math.abs(previewSize.getWidth() - 1280)) {
                    previewSize = size;
                }
            }
        }
        if (previewSize == null) previewSize = largestWithin(previews, 1280, 960);
        if (previewSize == null) previewSize = readerSize;
        main.post(this::layoutPreview);
    }

    private static Size largestWithin(Size[] sizes, int maxW, int maxH) {
        Size best = null;
        if (sizes == null) return null;
        for (Size size : sizes) {
            if (size.getWidth() > maxW || size.getHeight() > maxH) continue;
            if (best == null || (long) size.getWidth() * size.getHeight()
                    > (long) best.getWidth() * best.getHeight()) {
                best = size;
            }
        }
        if (best == null && sizes.length > 0) best = sizes[sizes.length - 1];
        return best;
    }

    /**
     * Letterbox the preview to its own aspect instead of stretching it. The
     * camera hands the SurfaceTexture an upright picture, so a 90/270 degree
     * sensor means the on-screen aspect is the buffer's, swapped. Portrait is
     * locked in the manifest, which keeps this to one case.
     */
    private void layoutPreview() {
        if (previewSize == null) return;
        if (host.getWidth() == 0 || host.getHeight() == 0) {
            host.post(this::layoutPreview);
            return;
        }
        boolean swapped = sensorOrientation == 90 || sensorOrientation == 270;
        double aspect = swapped
                ? (double) previewSize.getHeight() / previewSize.getWidth()
                : (double) previewSize.getWidth() / previewSize.getHeight();
        int w = host.getWidth();
        int h = (int) Math.round(w / aspect);
        if (h > host.getHeight()) {
            h = host.getHeight();
            w = (int) Math.round(h * aspect);
        }
        texture.setLayoutParams(new FrameLayout.LayoutParams(w, h, Gravity.CENTER));
    }

    private void startSession(CameraDevice d) {
        try {
            SurfaceTexture st = texture.getSurfaceTexture();
            if (st == null || previewSize == null || readerSize == null) return;
            st.setDefaultBufferSize(previewSize.getWidth(), previewSize.getHeight());
            Surface preview = new Surface(st);
            ImageReader r = ImageReader.newInstance(readerSize.getWidth(), readerSize.getHeight(),
                    ImageFormat.YUV_420_888, 2);
            r.setOnImageAvailableListener(this::onFrame, cameraHandler);
            synchronized (lock) { reader = r; }
            Handler handler = cameraHandler;
            d.createCaptureSession(new SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    Arrays.asList(new OutputConfiguration(preview),
                            new OutputConfiguration(r.getSurface())),
                    command -> { if (handler != null) handler.post(command); },
                    new CameraCaptureSession.StateCallback() {
                        @Override public void onConfigured(CameraCaptureSession s) {
                            synchronized (lock) {
                                if (!resumed || device != d) { s.close(); return; }
                                session = s;
                            }
                            try {
                                CaptureRequest.Builder b =
                                        d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                                b.addTarget(preview);
                                b.addTarget(r.getSurface());
                                b.set(CaptureRequest.CONTROL_AF_MODE,
                                        CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
                                b.set(CaptureRequest.CONTROL_AE_MODE,
                                        CaptureRequest.CONTROL_AE_MODE_ON);
                                s.setRepeatingRequest(b.build(), null, cameraHandler);
                            } catch (CameraAccessException | IllegalStateException e) {
                                say(s("카메라 미리보기를 시작하지 못했습니다: " + e.getMessage(),
                                        "Could not start the preview: " + e.getMessage()));
                            }
                        }
                        @Override public void onConfigureFailed(CameraCaptureSession s) {
                            say(s("카메라 설정을 맞추지 못했습니다. 이 기기에서는 QR 스캔을 쓸 수 없을 수 있습니다.",
                                    "Camera configuration failed on this device."));
                        }
                    }));
        } catch (CameraAccessException | IllegalStateException e) {
            say(s("카메라를 시작하지 못했습니다: " + e.getMessage(),
                    "Could not start the camera: " + e.getMessage()));
        }
    }

    // ----------------------------------------------------------------- decode

    private void onFrame(ImageReader r) {
        Image image;
        try {
            image = r.acquireLatestImage();
        } catch (IllegalStateException e) {
            return;     // reader closed under us on pause
        }
        if (image == null) return;
        if (delivered.get() || !decoding.compareAndSet(false, true)) {
            image.close();
            return;
        }
        try {
            // Copy the luma plane and give the image back before decoding, so a
            // slow decode never starves the camera of buffers.
            Image.Plane y = image.getPlanes()[0];
            int w = image.getWidth(), h = image.getHeight();
            int rowStride = y.getRowStride(), pixelStride = y.getPixelStride();
            ByteBuffer buf = y.getBuffer();
            byte[] data;
            int dataWidth;
            if (pixelStride == 1) {
                data = new byte[buf.remaining()];
                buf.get(data);
                dataWidth = rowStride;      // ZXing takes the stride as data width
            } else {
                data = new byte[w * h];
                for (int row = 0; row < h; row++) {
                    int base = row * rowStride;
                    for (int col = 0; col < w; col++) {
                        data[row * w + col] = buf.get(base + col * pixelStride);
                    }
                }
                dataWidth = w;
            }
            image.close();
            image = null;
            if (data.length < dataWidth * (h - 1) + w) return;
            PlanarYUVLuminanceSource source =
                    new PlanarYUVLuminanceSource(data, dataWidth, h, 0, 0, w, h, false);
            String text = decode(source);
            if (text == null && (++frames % 4) == 0) text = decode(source.invert());
            if (text != null && !text.isEmpty() && delivered.compareAndSet(false, true)) {
                String found = text;
                main.post(() -> {
                    if (isFinishing()) return;
                    setResult(RESULT_OK, new Intent().putExtra(EXTRA_QR_TEXT, found));
                    finish();
                });
            }
        } catch (RuntimeException e) {
            // One bad frame (a stride we did not expect, a ZXing edge) must not
            // end the scan; the next frame is already on its way.
        } finally {
            if (image != null) image.close();
            decoding.set(false);
        }
    }

    private String decode(LuminanceSource source) {
        try {
            Result result = qr.decode(new BinaryBitmap(new HybridBinarizer(source)), hints);
            return result == null ? null : result.getText();
        } catch (ReaderException e) {
            return null;    // no code in this frame, which is most frames
        } finally {
            qr.reset();
        }
    }
}
