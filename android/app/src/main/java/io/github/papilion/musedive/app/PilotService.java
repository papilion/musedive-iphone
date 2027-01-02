package io.github.papilion.musedive.app;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import io.github.papilion.musedive.core.AppState;
import io.github.papilion.musedive.core.Json;
import io.github.papilion.musedive.phone.PhoneController;
import io.github.papilion.musedive.protocol.MuseBridge;
import io.github.papilion.musedive.voice.RealtimeCall;
import io.github.papilion.musedive.voice.TalkController;

/**
 * The waiting state, as a foreground service. Running this service IS "armed":
 * the persistent notification is up the whole time Muse may act, with a stop
 * action that disarms immediately. No stealth, no background surprises — the
 * user starts it from the app, the QS tile or a shortcut, and stop blocks at once
 * (AppState flips first, then connections are torn down).
 *
 * <p>Foreground-service types (target 34): declared dataSync|microphone.
 * dataSync covers the long-lived Muse/relay connections; microphone is required
 * to record a voice note or hold a realtime call while another app is in front
 * (camera.capture is a screenshot, so no camera type). Android refuses a
 * microphone FGS whose runtime permission is not granted, so the type mask
 * passed to startForeground only includes what is actually granted. A service
 * started before the microphone was granted therefore starts as dataSync only;
 * starting a call or a voice note re-calls startForeground with the mask as it
 * stands then, so the microphone type is claimed before the microphone opens
 * rather than assumed. specialUse was rejected:
 * it needs a declared subtype and store review, and dataSync describes this
 * honestly. Known limit: Android 15 caps dataSync FGS at 6 h per day — after
 * that the user starts waiting again. Stated in ANDROID.md, not hidden.
 *
 * <p>The bridge/controller/relay objects outlive the service (pairing import and
 * the plan test need them while not armed); the service owns their armed
 * lifecycle. Reconnection while armed is the bridge's job.
 *
 * <p>The service also owns the two voice paths (the realtime call and the voice
 * note) and the overlay bubble, for the same reason it owns arming: a call must
 * survive the activity going away, the bubble must be able to start one with no
 * activity at all, and stop - from the notification, the tile, a bubble long
 * press or the app - must hang the call up, cancel a note in flight and take the
 * bubble down in one place, not in whichever screen happened to be open. Voice
 * state is kept here as plain snapshots the activity paints; the activity
 * registers one "something changed" runnable and owns no voice objects.
 *
 * <p>One choke point runs phone commands ({@link #executeCommand}): the Muse
 * connection, the relay and the in-app tests all go through it, so the avatar
 * shows WORKING and the bubble goes touch-through for exactly the span Muse's
 * hands are moving, in a finally, whoever asked.
 */
public final class PilotService extends Service {

    public static final String ACTION_STOP = "io.github.papilion.musedive.STOP";
    private static final String CHANNEL = "waiting";
    private static final int NOTIFICATION_ID = 1;
    private static final String PREFS = "settings";
    private static final String PREF_BUBBLE = "overlay_bubble_enabled";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static MuseBridge bridge;
    private static PhoneController controller;
    private static RelayBridge relay;
    private static volatile PilotService instance;
    private static volatile String statusText = "대기 중이 아닙니다.";
    private static volatile boolean connected;
    private static Context appCtx;
    private static RealtimeCall call;
    private static TalkController talker;
    private static OverlayBubble bubble;
    /** Commands inside executeCommand right now; >0 means WORKING + touch-through. */
    private static final AtomicInteger working = new AtomicInteger();
    private static volatile String callDetail = "";
    private static volatile String callMuseText = "";
    private static volatile String callUserText = "";
    private static volatile String talkStatus = "";
    private static volatile String talkHeard = "";
    private static volatile String talkReply = "";
    private static volatile Runnable voiceUi;
    /**
     * A bubble tap started a call that has not been admitted yet. If the
     * server refuses it (404 and friends) the tap falls back to a voice note
     * instead of leaving the user talking to a dead bubble; admission or any
     * terminal state consumes the flag, so one tap falls back at most once.
     */
    private static volatile boolean bubbleCallPending;
    private static volatile boolean bubbleCallAdmitted;
    /** Shown in the notification while a fallback note runs, then cleared. */
    private static volatile String fallbackNotice = "";

    private PowerManager.WakeLock wakeLock;

    // ------------------------------------------------------------ shared bits

    public static synchronized MuseBridge ensureBridge(Context ctx) {
        Context app = ctx.getApplicationContext();
        appCtx = app;
        if (bridge == null) {
            bridge = new MuseBridge(app, (status, isConnected) -> {
                connected = isConnected;
                if (status != null && !status.isEmpty()) statusText = status;
                PilotService s = instance;
                if (s != null) s.refreshNotification();
            });
            controller = new PhoneController(app, () -> bridge);
            bridge.setCommandHandler(PilotService::executeCommand);
            relay = new RelayBridge(app);
            relay.setPlanRunner(plan -> executeCommand("phone.run", Json.obj("plan", plan)));
            call = new RealtimeCall(app, () -> bridge);
            call.setListener(new RealtimeCall.Listener() {
                @Override public void onCallState(RealtimeCall.State s, String detail) {
                    callDetail = detail == null ? "" : detail;
                    if (s == RealtimeCall.State.IN_CALL || s == RealtimeCall.State.SPEAKING) {
                        bubbleCallAdmitted = true;
                        bubbleCallPending = false;
                    }
                    boolean fallBack = VoiceBadge.shouldFallBack(
                            bubbleCallPending, bubbleCallAdmitted, s);
                    if (s == RealtimeCall.State.ERROR || s == RealtimeCall.State.ENDED) {
                        bubbleCallPending = false;
                        bubbleCallAdmitted = false;
                    }
                    refreshMood();
                    PilotService svc = instance;
                    if (svc != null) svc.refreshNotification();
                    notifyVoiceUi();
                    if (fallBack) startFallbackNote();
                }
                @Override public void onTranscript(String who, String text) {
                    if ("muse".equals(who)) callMuseText = text;
                    else if ("user".equals(who)) callUserText = text;
                    notifyVoiceUi();
                }
            });
            talker = new TalkController(app, () -> bridge);
            talker.setListener(new TalkController.Listener() {
                @Override public void onPhase(TalkController.Phase p, String status) {
                    talkStatus = status == null ? "" : status;
                    if (p == TalkController.Phase.IDLE) fallbackNotice = "";
                    refreshMood();
                    PilotService svc = instance;
                    if (svc != null) svc.refreshNotification();
                    notifyVoiceUi();
                }
                @Override public void onHeard(String text) { talkHeard = text; notifyVoiceUi(); }
                @Override public void onReply(String text) { talkReply = text; notifyVoiceUi(); }
                @Override public void onLevel(double level) {
                    OverlayBubble b = bubble;
                    if (b != null) b.setLevel(level);
                }
            });
            bubble = new OverlayBubble(app, new OverlayBubble.Actions() {
                @Override public void onTap() { bubbleTap(); }
                @Override public void onLongPress() { stop(app); }
            });
        }
        return bridge;
    }

    public static MuseBridge bridge() { return bridge; }
    public static PhoneController controller() { return controller; }
    public static RelayBridge relay() { return relay; }
    public static String statusText() { return statusText; }
    public static boolean connected() { return connected; }
    public static boolean running() { return instance != null; }
    public static RealtimeCall call() { return call; }
    public static TalkController talker() { return talker; }
    public static String callDetail() { return callDetail; }
    public static String callMuseText() { return callMuseText; }
    public static String callUserText() { return callUserText; }
    public static String talkStatus() { return talkStatus; }
    public static String talkHeard() { return talkHeard; }
    public static String talkReply() { return talkReply; }

    /** The one screen painting voice state, if any. Called on the main thread. */
    public static void setVoiceUi(Runnable r) { voiceUi = r; }

    public static void clearVoiceUi(Runnable r) { if (voiceUi == r) voiceUi = null; }

    private static void notifyVoiceUi() {
        Runnable r = voiceUi;
        if (r != null) MAIN.post(r);
    }

    public static void noteCallDetail(String s) {
        callDetail = s == null ? "" : s;
        PilotService svc = instance;
        if (svc != null) svc.refreshNotification();
        notifyVoiceUi();
    }

    public static void noteTalkStatus(String s) {
        talkStatus = s == null ? "" : s;
        PilotService svc = instance;
        if (svc != null) svc.refreshNotification();
        notifyVoiceUi();
    }

    // ------------------------------------------------------------- commands

    /**
     * The single door every phone command goes through: Muse's connection, the
     * relay's plans and the in-app plan/click tests. While one runs the avatar
     * is WORKING and the bubble is touch-through, so an injected tap can neither
     * land on the bubble nor be swallowed by it; the finally is what guarantees
     * the bubble comes back, because a touch-through bubble cannot be tapped
     * back. device.health is exempt: it touches nothing, answers while disarmed,
     * and flashing WORKING for a status question would be a lie.
     */
    public static Map<String, Object> executeCommand(String command, Map<String, Object> params) {
        PhoneController c = controller;
        if (c == null) return Json.obj("ok", false, "error", "no command handler installed");
        if ("device.health".equals(command)) return c.handle(command, params);
        working.incrementAndGet();
        refreshMood();
        try {
            return c.handle(command, params);
        } catch (Throwable e) {
            return Json.obj("ok", false,
                    "error", "command failed (" + e.getClass().getSimpleName() + ")");
        } finally {
            working.decrementAndGet();
            refreshMood();
            notifyVoiceUi();
        }
    }

    // ----------------------------------------------------------------- mood

    /**
     * What the avatar shows, bubble and display alike. Hands moving beats
     * everything; a live call beats a voice note (they are never allowed to run
     * at once, but a state can lag a callback); a refused call stays ERROR only
     * until something else happens, so a note started after a 404 is not painted
     * as an error.
     */
    public static PixelAvatar.Mood currentMood() {
        if (working.get() > 0) return PixelAvatar.Mood.WORKING;
        RealtimeCall c = call;
        if (c != null) {
            switch (c.state()) {
                case CONNECTING: return PixelAvatar.Mood.THINKING;
                case IN_CALL: return PixelAvatar.Mood.LISTENING;
                case SPEAKING: return PixelAvatar.Mood.SPEAKING;
                default: break;
            }
        }
        TalkController t = talker;
        if (t != null) {
            switch (t.phase()) {
                case LISTENING: return PixelAvatar.Mood.LISTENING;
                case THINKING: return PixelAvatar.Mood.THINKING;
                case SPEAKING: return PixelAvatar.Mood.SPEAKING;
                default: break;
            }
        }
        if (c != null && c.state() == RealtimeCall.State.ERROR) return PixelAvatar.Mood.ERROR;
        return PixelAvatar.Mood.IDLE;
    }

    /** Re-read the picked avatar character onto the bubble, now. */
    public static void refreshAvatar() {
        OverlayBubble b = bubble;
        Context ctx = appCtx;
        if (b == null || ctx == null) return;
        b.setCharacter(PixelAvatar.selected(ctx));
        refreshMood();
    }

    private static void refreshMood() {
        OverlayBubble b = bubble;
        if (b == null) return;
        b.setMood(currentMood());
        b.setVoiceBadge(currentBadge());
        b.setTouchThrough(working.get() > 0);
    }

    /** The voice stage the bubble ring/label and notification icon paint. */
    static VoiceBadge currentBadge() {
        RealtimeCall c = call;
        TalkController t = talker;
        return VoiceBadge.of(c == null ? null : c.state(), t == null ? null : t.phase());
    }

    // ---------------------------------------------------------------- voice

    /**
     * Start the realtime call. The caller has already run the permission flow it
     * can run (the activity asks, the bubble opens the activity); this still
     * checks, and refuses in words rather than opening a silent microphone.
     *
     * @return null if the call is starting, else why not, already shown as the
     *         call detail so every surface says the same thing.
     */
    public static String startCall(Context ctx) {
        ensureBridge(ctx);
        if (call.active()) return null;
        String refusal = null;
        if (talker.busy()) {
            refusal = "음성 노트가 진행 중입니다. 끝나거나 멈춘 뒤 통화를 시작해 주세요.";
        } else if (!bridge.isPaired()) {
            refusal = "Muse와 아직 연결되지 않았습니다. 먼저 페어링해 주세요.";
        } else if (ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            refusal = "마이크 권한이 없습니다. 앱에서 마이크를 허용한 뒤 다시 눌러 주세요.";
        }
        if (refusal != null) {
            noteCallDetail(refusal);
            return refusal;
        }
        callMuseText = "";
        callUserText = "";
        claimMicrophoneForeground();
        call.start();
        return null;
    }

    public static void endCall() {
        RealtimeCall c = call;
        if (c != null) c.end();
    }

    /** Before a voice note: same microphone claim as a call, fresh transcript. */
    public static void prepareVoiceNote() {
        talkHeard = "";
        talkReply = "";
        claimMicrophoneForeground();
        TalkController t = talker;
        if (t != null) t.prewarm();
    }

    /**
     * Re-claim the foreground types as permissions stand now. A service started
     * before RECORD_AUDIO was granted is dataSync only, and a microphone opened
     * from it while another app is in front can be handed silence. Refusal is
     * not fatal here: the call or note then fails at the microphone with its own
     * honest message, instead of this guessing.
     */
    private static void claimMicrophoneForeground() {
        PilotService s = instance;
        if (s == null) return;   // activity in front; onStartCommand claims it
        try {
            s.startForeground(NOTIFICATION_ID, s.buildNotification(), s.fgsTypes());
        } catch (RuntimeException ignored) {
            // Type change refused (permission state, background rules). See above.
        }
    }

    private static void bubbleTap() {
        Context ctx = appCtx;
        if (ctx == null || call == null) return;
        if (call.active()) {
            call.end();
            return;
        }
        if (talker != null && talker.busy()) {
            // Same as the talk button: listening finishes and sends, any
            // other phase cancels. This is also how a fallback note is ended
            // from the bubble that started it.
            talker.talk();
            return;
        }
        if (ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED || !bridge.isPaired()) {
            // A service cannot ask for a runtime permission or show pairing.
            // Open the app on the call flow, which can do both.
            ctx.startActivity(new Intent(ctx, MainActivity.class)
                    .putExtra(MainActivity.EXTRA_CALL, true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP));
            return;
        }
        bubbleCallPending = true;
        bubbleCallAdmitted = false;
        String refusal = startCall(ctx);
        if (refusal != null) {
            bubbleCallPending = false;
            noteStatus(refusal);
        }
    }

    /**
     * The bubble's call was refused before admission: say so, and listen as
     * a voice note instead, so the tap still does what the user meant. Runs
     * once per tap (the pending flag is already consumed); a note that then
     * fails reports its own reason and never re-triggers a call.
     */
    private static void startFallbackNote() {
        Context ctx = appCtx;
        if (ctx == null || talker == null || talker.busy()) return;
        if (ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED || !bridge.isPaired()) {
            noteTalkStatus("통화가 거부됐고, 음성 노트도 시작할 수 없습니다. "
                    + "앱에서 마이크 권한과 페어링을 확인해 주세요.");
            return;
        }
        fallbackNotice = "통화가 거부되어 음성 노트로 전환했습니다.";
        prepareVoiceNote();
        talker.talk();
        PilotService svc = instance;
        if (svc != null) svc.refreshNotification();
        notifyVoiceUi();
    }

    // --------------------------------------------------------------- bubble

    /** On unless turned off; it still only ever shows while waiting, and only
     *  with the system overlay permission. Default-on costs nothing without
     *  that permission: show() returns false and the notification carries on. */
    public static boolean bubbleEnabled(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(PREF_BUBBLE, true);
    }

    public static void setBubbleEnabled(Context ctx, boolean enabled) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(PREF_BUBBLE, enabled).apply();
        updateBubble();
    }

    public static boolean bubbleShowing() {
        OverlayBubble b = bubble;
        return b != null && b.showing();
    }

    /**
     * Bubble + overlay-permission state for device.health. Separates the
     * three facts that were conflated while the tap ring stayed
     * invisible: the setting is on, the system permission is granted
     * (Settings.canDrawOverlays), and the bubble window is really added
     * and attached.
     */
    public static Map<String, Object> bubbleDiagnostics(Context ctx) {
        OverlayBubble b = bubble;
        Map<String, Object> m = b == null ? Json.obj() : b.diagnostics();
        m.put("bubble_object", b != null);
        m.put("enabled", ctx != null && bubbleEnabled(ctx));
        m.put("armed", AppState.isArmed());
        if (ctx != null && b == null) {
            m.put("can_draw_overlays", OverlayBubble.canDraw(ctx));
        }
        return m;
    }

    /**
     * Show the tap indicator inside the bubble's own window. Main thread
     * only. Returns a record ending in "ok", or why the bubble could not
     * host it (caller then falls back to its own window).
     */
    public static String showTapIndicatorInBubble(int x, int y, long holdMs,
                                                  Runnable onRemoved) {
        OverlayBubble b = bubble;
        if (b == null) return "no bubble object";
        return b.showTapIndicator(x, y, holdMs, onRemoved);
    }

    /**
     * Live scroll status on the bubble, in place (direction badge + ring).
     * Any thread, asynchronous: the scroll step pays ~0 ms for it.
     * Refcounted in the bubble; pair every show with a hide.
     */
    public static void showScrollIndicator(boolean down) {
        OverlayBubble b = bubble;
        if (b != null) b.showScrollIndicator(down);
    }

    public static void hideScrollIndicator() {
        OverlayBubble b = bubble;
        if (b != null) b.hideScrollIndicator();
    }

    /** Show or hide to match setting + armed + permission. Main thread only
     *  (service lifecycle, activity clicks, bubble touches all are). */
    public static void updateBubble() {
        OverlayBubble b = bubble;
        Context ctx = appCtx;
        if (b == null || ctx == null) return;
        if (AppState.isArmed() && bubbleEnabled(ctx)) {
            b.show();   // false without the overlay permission; not an error
            refreshAvatar();
        } else {
            b.hide();
        }
    }

    public static void noteStatus(String s) {
        if (s != null && !s.isEmpty()) statusText = s;
        PilotService svc = instance;
        if (svc != null) svc.refreshNotification();
    }

    /** Prepare and wait. Caller has checked pairing; permissions are the UI's job. */
    public static void start(Context ctx) {
        ensureBridge(ctx);
        Intent i = new Intent(ctx, PilotService.class);
        if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i);
        else ctx.startService(i);
    }

    /** Stop now: disarm first so nothing new can run, then tear down. */
    public static void stop(Context ctx) {
        AppState.setArmed(false);
        PilotService s = instance;
        if (s != null) {
            s.shutdown();
        } else {
            endVoiceAndBubble();
            if (relay != null) relay.stopPolling(true);
            if (bridge != null) bridge.disconnect();
            statusText = "멈췄습니다.";
            ctx.stopService(new Intent(ctx, PilotService.class));
        }
    }

    // ---------------------------------------------------------------- service

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            AppState.setArmed(false);
            shutdown();
            return START_NOT_STICKY;
        }
        ensureBridge(this);
        instance = this;
        createChannel();
        startForeground(NOTIFICATION_ID, buildNotification(), fgsTypes());
        AppState.setArmed(true);
        statusText = bridge.isPaired()
                ? "준비 중입니다. Muse에 연결하고 있습니다."
                : "Muse와 페어링되지 않았습니다.";
        // The screen may sleep while waiting; commands still need the CPU.
        // This does not wake the display or unlock anything.
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm != null && (wakeLock == null || !wakeLock.isHeld())) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "musedive:waiting");
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire();
        }
        if (bridge.isPaired()) bridge.connect();
        relay.startPolling();
        updateBubble();
        refreshNotification();
        PilotTileService.requestUpdate(this);
        // Not sticky: if the system kills us, waiting does not silently resume.
        return START_NOT_STICKY;
    }

    /**
     * Hang up, cancel, take the bubble down. The call runs on its own
     * voice-only connection, so disconnecting the bridge would not end it;
     * end() is what attempts end-call on the call thread. Asynchronous by
     * design - stop must not wait on a network round trip to disarm.
     */
    private static void endVoiceAndBubble() {
        bubbleCallPending = false;
        bubbleCallAdmitted = false;
        fallbackNotice = "";
        if (call != null) call.end();
        if (talker != null && talker.busy()) talker.cancel();
        if (bubble != null) bubble.hide();
    }

    private void shutdown() {
        AppState.setArmed(false);
        endVoiceAndBubble();
        if (relay != null) relay.stopPolling(true);
        if (bridge != null) bridge.disconnect();
        connected = false;
        statusText = "멈췄습니다. Muse는 더 이상 이 폰을 조작할 수 없습니다.";
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        instance = null;
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
        PilotTileService.requestUpdate(this);
    }

    @Override public void onDestroy() {
        // System-initiated death must also disarm.
        if (instance == this) {
            AppState.setArmed(false);
            endVoiceAndBubble();
            if (relay != null) relay.stopPolling(false);
            if (bridge != null) bridge.disconnect();
            instance = null;
        }
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        super.onDestroy();
    }

    /** Only the types whose runtime permission is granted; dataSync always. */
    private int fgsTypes() {
        int types = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC;
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            types |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
        }
        return types;
    }

    private void createChannel() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null || nm.getNotificationChannel(CHANNEL) != null) return;
        NotificationChannel ch = new NotificationChannel(CHANNEL,
                "MuseDive 대기", NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("Muse가 이 폰을 조작할 수 있는 동안 계속 표시됩니다.");
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
    }

    private void refreshNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null && instance == this) nm.notify(NOTIFICATION_ID, buildNotification());
    }

    private Notification buildNotification() {
        Intent open = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent openPi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Intent stop = new Intent(this, PilotService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 1, stop,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        String last = AppState.lastCommand;
        String text = statusText + (last == null || last.isEmpty() ? "" : "  ·  " + last);
        // Voice state leads, active or not: a listening note, a connecting
        // call and a refusal with its reason must all be readable here,
        // because this notification is the surface that is always up.
        String voice = voiceLine();
        if (!voice.isEmpty()) text = voice + "  ·  " + text;
        VoiceBadge badge = currentBadge();
        int iconColor = badge != VoiceBadge.NONE ? badge.color
                : (connected ? 0xFF31C66B : 0xFFFF5B14);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(dotIcon(iconColor))
                .setColor(iconColor)
                .setBadgeIconType(Notification.BADGE_ICON_SMALL)
                .setNumber(badge == VoiceBadge.ERROR ? 1 : 0)
                .setContentTitle(AppState.isArmed() ? "MuseDive 대기 중" : "MuseDive")
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setContentIntent(openPi)
                .addAction(new Notification.Action.Builder(dotIcon(0xFFF03A2E), "정지", stopPi).build())
                .build();
    }

    /**
     * The voice line for the notification: whichever path is live, else the
     * last failure reason from either path. A fallback notice rides in front
     * while its note runs, so the switch is explained where it is seen.
     */
    private static String voiceLine() {
        String line = "";
        TalkController t = talker;
        RealtimeCall c = call;
        if (t != null && t.busy() && !talkStatus.isEmpty()) line = talkStatus;
        else if (c != null && c.active() && !callDetail.isEmpty()) line = callDetail;
        else if (!callDetail.isEmpty()) line = callDetail;
        else if (!talkStatus.isEmpty()) line = talkStatus;
        if (!fallbackNotice.isEmpty()) {
            line = line.isEmpty() ? fallbackNotice : fallbackNotice + " " + line;
        }
        return line;
    }

    /** Small lamp icon drawn in code — no R references, no copied artwork. */
    static Icon dotIcon(int color) {
        Bitmap b = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(0xFF111111);
        c.drawRoundRect(4, 4, 92, 92, 22, 22, p);
        p.setColor(color);
        c.drawCircle(48, 48, 20, p);
        return Icon.createWithBitmap(b);
    }
}
