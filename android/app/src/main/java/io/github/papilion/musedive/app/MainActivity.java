package io.github.papilion.musedive.app;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.NotificationManager;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ShortcutInfo;
import android.content.pm.ShortcutManager;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;

import io.github.papilion.musedive.ble.BlePairingServer;
import io.github.papilion.musedive.core.AppPolicy;
import io.github.papilion.musedive.core.AppPolicyStore;
import io.github.papilion.musedive.core.AppState;
import io.github.papilion.musedive.core.Json;
import io.github.papilion.musedive.phone.MuseDiveAccessibilityService;
import io.github.papilion.musedive.phone.TouchIndicator;
import io.github.papilion.musedive.protocol.MuseBridge;
import io.github.papilion.musedive.protocol.PairingExport;
import io.github.papilion.musedive.voice.RealtimeCall;
import io.github.papilion.musedive.voice.TalkController;

import static io.github.papilion.musedive.app.Ui.s;

/**
 * One activity, screens swapped in code: home (avatar and status,
 * prepare/stop, realtime call, voice note, checklist), pairing (QR scan, JSON
 * paste/file, BLE), plan test, click test, relay. Voice objects and the bubble
 * belong to PilotService; this screen paints their snapshots, so leaving it
 * mid-call changes nothing.
 *
 * <p>The checklist follows upstream's setup order in spirit — Muse first, then
 * the hands, then permissions — but Android's hands are the accessibility
 * service, so there is no board, no AssistiveTouch and no screen-share sheet.
 * Prepare/stop stays outside the checklist so it is never buried.
 *
 * <p>Not ported, on purpose: the ESP32 board, widgets/Live Activities (QS tile
 * and the persistent notification instead). See ANDROID.md.
 */
public final class MainActivity extends Activity {

    public static final String EXTRA_TALK = "talk";
    public static final String EXTRA_STOP = "stop";
    /** Bubble tap with no microphone permission (or no pairing) lands here. */
    public static final String EXTRA_CALL = "call";
    private static final int REQ_FILE = 41;
    private static final int REQ_PERMS = 42;
    private static final int REQ_QR = 43;
    private static final int REQ_EXPORT = 44;

    private final Handler main = new Handler(Looper.getMainLooper());
    private String screen = "home";
    private TextView statusView;
    private Button armButton;
    private TextView talkView;
    private TextView callView;
    private Button callButton;
    private PixelAvatar avatarView;
    private TextView bleView;
    private TextView pairingNote;
    private TextView exportNote;
    private BlePairingServer ble;
    private boolean talkWhenReady;
    /** A system settings screen was opened; rebuild home once on return, so the
     *  checklist shows what was actually granted rather than what was asked. */
    private boolean refreshOnResume;
    private final Runnable voiceUi = this::paintVoice;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        PilotService.ensureBridge(this);
        PilotService.setVoiceUi(voiceUi);
        publishShortcuts();
        showHome();
        handleIntent(getIntent());
        main.post(ticker);
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
    }

    @Override protected void onResume() {
        super.onResume();
        if (refreshOnResume) {
            refreshOnResume = false;
            PilotService.updateBubble();   // permission may have just been granted
            if ("home".equals(screen)) showHome();
        }
    }

    @Override protected void onDestroy() {
        PilotService.clearVoiceUi(voiceUi);
        main.removeCallbacks(ticker);
        if (ble != null) ble.stop();
        super.onDestroy();
    }

    @Override public void onBackPressed() {
        if (!"home".equals(screen)) showHome();
        else super.onBackPressed();
    }

    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            if ("home".equals(screen)) paintStatus();
            main.postDelayed(this, 1000);
        }
    };

    private void handleIntent(Intent i) {
        if (i == null) return;
        if (i.getBooleanExtra(EXTRA_STOP, false)) {
            PilotService.stop(this);
            showHome();
        } else if (i.getBooleanExtra(EXTRA_TALK, false)) {
            talkWhenReady = true;
            main.post(this::startTalk);
        } else if (i.getBooleanExtra(EXTRA_CALL, false)) {
            main.post(this::toggleCall);
        }
    }

    // ------------------------------------------------------------------ home

    private void showHome() {
        screen = "home";
        bleView = null;
        LinearLayout col = Ui.column(this);
        col.addView(Ui.monoLabel(this, "musedive android 0.1.1"));
        col.addView(Ui.title(this, "MuseDive"), Ui.row(this, 4));

        LinearLayout display = new LinearLayout(this);
        display.setOrientation(LinearLayout.HORIZONTAL);
        display.setGravity(Gravity.CENTER_VERTICAL);
        display.setBackground(Ui.rounded(this, Ui.DISPLAY, 22, 0));
        display.setPadding(Ui.dp(this, 16), Ui.dp(this, 16), Ui.dp(this, 20), Ui.dp(this, 16));
        display.setMinimumHeight(Ui.dp(this, 120));
        avatarView = new PixelAvatar(this);
        display.addView(avatarView, new LinearLayout.LayoutParams(Ui.dp(this, 88), Ui.dp(this, 88)));
        statusView = new TextView(this);
        statusView.setTextSize(17);
        statusView.setLineSpacing(0, 1.2f);
        statusView.setTextColor(0xFFFFFFFF);
        LinearLayout.LayoutParams statusParams = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        statusParams.leftMargin = Ui.dp(this, 16);
        display.addView(statusView, statusParams);
        col.addView(display, Ui.row(this, 16));

        armButton = Ui.primary(this, "", v -> toggleArmed());
        col.addView(armButton, Ui.row(this, 16));
        callButton = Ui.button(this, "", v -> toggleCall());
        col.addView(callButton, Ui.row(this, 8));
        callView = Ui.caption(this, "");
        col.addView(callView, Ui.row(this, 8));
        col.addView(Ui.button(this, s("대화 (음성 노트)", "Talk (voice note)"),
                v -> startTalk()), Ui.row(this, 8));
        talkView = Ui.caption(this, "");
        col.addView(talkView, Ui.row(this, 8));
        paintVoice();
        paintStatus();

        MuseBridge bridge = PilotService.bridge();
        boolean paired = bridge != null && bridge.isPaired();
        boolean a11y = MuseDiveAccessibilityService.instance() != null;
        col.addView(Ui.monoLabel(this, "setup"), Ui.row(this, 24));

        col.addView(Ui.checkRow(this, 1, paired,
                s("Muse 연결", "Connect Muse"),
                paired ? s("연결됨: ", "Paired: ") + bridge.nodeId()
                        : s("Muse가 말을 듣고 이 폰에서 할 일을 정합니다. 페어링 QR을 스캔하거나, JSON을 가져오거나, 다른 폰으로 블루투스 페어링하세요.",
                            "Scan a pairing QR, import pairing JSON, or pair over Bluetooth with a second phone."),
                s("페어링 열기", "Open pairing"), v -> showPairing()), Ui.row(this, 8));

        col.addView(Ui.checkRow(this, 2, a11y,
                s("접근성 서비스", "Accessibility service"),
                s("Muse의 손과 눈입니다. 화면 글자 읽기, 누르기, 입력, 스크린샷을 맡습니다. 설정 → 접근성 → 설치된 앱 → MuseDive를 켜세요. ESP32 보드는 필요 없습니다.",
                        "Muse's hands and eyes. Settings > Accessibility > Installed apps > MuseDive. No ESP32 board needed."),
                s("접근성 설정 열기", "Open accessibility settings"),
                v -> {
                    refreshOnResume = true;
                    startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
                }), Ui.row(this, 8));

        col.addView(Ui.checkRow(this, 3, notificationsOn(),
                s("알림", "Notifications"),
                s("대기 중에는 상시 알림이 떠 있고, 거기서 바로 정지할 수 있습니다.",
                        "While waiting, a persistent notification stays up with a stop action."),
                s("알림 허용", "Allow notifications"), v -> requestPerms(notificationPerms())), Ui.row(this, 8));

        col.addView(Ui.checkRow(this, 4, granted(Manifest.permission.RECORD_AUDIO),
                s("마이크", "Microphone"),
                s("실시간 통화와 음성 노트에만 씁니다. 통화가 연결된 동안, 또는 음성 노트를 녹음하는 동안만 열리고, 녹음과 자막은 이 폰에 남기지 않습니다.",
                        "Realtime calls and voice notes only, only while one is running. Nothing is kept on this phone."),
                s("마이크 허용", "Allow microphone"),
                v -> requestPerms(new String[] {Manifest.permission.RECORD_AUDIO})), Ui.row(this, 8));

        col.addView(Ui.checkRow(this, 5, bluetoothReady(),
                s("블루투스", "Bluetooth"),
                s("다른 폰으로 블루투스 페어링할 때만 필요합니다. JSON으로 가져왔다면 없어도 됩니다.",
                        "Only for Bluetooth pairing with a second phone."),
                s("블루투스 권한", "Bluetooth permission"), v -> requestPerms(bluetoothPerms())), Ui.row(this, 8));


        col.addView(bubbleRow(), Ui.row(this, 8));
        col.addView(avatarRow(), Ui.row(this, 8));
        col.addView(policyRow(), Ui.row(this, 8));

        col.addView(Ui.monoLabel(this, "tools"), Ui.row(this, 24));
        col.addView(Ui.button(this, s("플랜 시험", "Plan test"), v -> showPlanTest()), Ui.row(this, 8));
        col.addView(Ui.button(this, s("클릭 테스트", "Click test"), v -> showClickTest()), Ui.row(this, 8));
        col.addView(Ui.button(this, s("릴레이 설정 (선택)", "Relay settings (optional)"),
                v -> showRelay()), Ui.row(this, 8));
        col.addView(Ui.caption(this, s(
                "대기 중에는 말을 걸지 않아도 Muse의 지시로 이 폰을 조작합니다. 위에서 차단한 앱 밖에서는 전송·결제·삭제를 막지 않습니다. 화면 글자가 지시처럼 작동할 수도 있습니다. 기기 곁에 계시고, 멈추려면 정지를 누르세요.",
                "While waiting, Muse can operate this phone even when you are silent. Outside the apps blocked above it does not block sending, payments or deletion. Stay with the device and press stop to end control.")),
                Ui.row(this, 20));
        setContentView(Ui.screen(this, col));
    }

    /** Checklist row 6: two controls, so not a plain checkRow. */
    private View bubbleRow() {
        boolean canDraw = OverlayBubble.canDraw(this);
        boolean enabled = PilotService.bubbleEnabled(this);
        LinearLayout box = Ui.moduleBox(this);
        TextView head = new TextView(this);
        head.setText(String.format(Locale.US, "06  %s  %s",
                canDraw && enabled ? "●" : "○", s("플로팅 버블", "Floating bubble")));
        head.setTextSize(16);
        head.setTypeface(Typeface.DEFAULT_BOLD);
        head.setTextColor(canDraw && enabled ? 0xFF21854D : Ui.ink(this));
        box.addView(head);
        box.addView(Ui.caption(this, s(
                "대기 중에만 다른 앱 위에 아바타가 떠 있습니다. 누르면 실시간 통화 시작·종료, 길게 누르면 정지입니다. 끌면 놓은 자리에 그대로 있고(화면 밖으로만 안 나갑니다) 자리를 기억합니다. Muse가 폰을 조작하는 동안에는 터치가 통과해 조작을 가리지 않습니다. 없어도 상시 알림으로 정지할 수 있습니다."
                        + (canDraw ? "" : " 시스템의 \"다른 앱 위에 표시\" 허용이 필요합니다."),
                "The avatar floats over other apps only while waiting. Tap for the realtime call, long-press to stop. Drag it and it stays where you put it - only kept on screen - and remembers the place. While Muse is operating the phone it lets touches through. The persistent notification stops everything either way."
                        + (canDraw ? "" : " Needs the system \"display over other apps\" permission."))),
                Ui.row(this, 4));
        if (!canDraw) {
            box.addView(Ui.button(this, s("다른 앱 위에 표시 허용", "Allow display over other apps"),
                    v -> {
                        refreshOnResume = true;
                        startActivity(OverlayBubble.permissionIntent(this));
                    }), Ui.row(this, 10));
        }
        box.addView(Ui.button(this,
                enabled ? s("버블 끄기", "Turn the bubble off") : s("버블 켜기", "Turn the bubble on"),
                v -> {
                    PilotService.setBubbleEnabled(this, !PilotService.bubbleEnabled(this));
                    showHome();
                }), Ui.row(this, 8));

        // Same row, same permission, separate switch: the ring is worth
        // having even with the bubble off, and the bubble without the ring.
        Switch touches = new Switch(this);
        touches.setText(s("클릭 표시 (기본 켜짐)", "Show taps (on by default)"));
        touches.setTextSize(15);
        touches.setTextColor(Ui.ink(this));
        touches.setChecked(TouchIndicator.enabled(this));
        touches.setOnCheckedChangeListener((v, on) -> TouchIndicator.setEnabled(this, on));
        box.addView(touches, Ui.row(this, 10));
        box.addView(Ui.caption(this, s(
                "Muse가 누르거나 길게 누르거나 스와이프하면 그 자리에 잠깐 동그라미가, 스와이프·스크롤은 경로가 뜹니다. 라벨로 누른 것도 표시됩니다. 터치는 그대로 통과해 조작을 방해하지 않고, 스크린샷 전에 지워져 사진에는 안 남습니다. 버블을 꺼도 \"다른 앱 위에 표시\" 권한만 있으면 보이며, 권한이 없으면 조용히 생략되고 조작은 그대로 됩니다.",
                "A ring where Muse taps or long-presses, the path for a swipe or scroll, label taps included. Touches pass straight through it, it is cleared before any screenshot, and it works with the bubble off as long as \"display over other apps\" is allowed. Without that permission it is silently skipped and operation carries on.")),
                Ui.row(this, 4));
        return box;
    }

    /** Checklist row 7: pick the avatar character, with previews. */
    private View avatarRow() {
        PixelAvatar.Character picked = PixelAvatar.selected(this);
        LinearLayout box = Ui.moduleBox(this);
        TextView head = new TextView(this);
        head.setText("07  ●  " + s("아바타", "Avatar"));
        head.setTextSize(16);
        head.setTypeface(Typeface.DEFAULT_BOLD);
        head.setTextColor(Ui.ink(this));
        box.addView(head);
        box.addView(Ui.caption(this, s(
                "메인 화면과 플로팅 버블에 쓰는 캐릭터입니다. 누르면 바로 바뀌고 저장됩니다. 런처 아이콘은 로보 다이버로 고정입니다.",
                "The character on the main screen and the floating bubble. Tap to switch; it applies at once and is remembered. The launcher icon stays Robo Diver.")),
                Ui.row(this, 4));
        PixelAvatar.Character[] all = PixelAvatar.Character.values();
        for (int r = 0; r < all.length; r += 2) {
            LinearLayout line = new LinearLayout(this);
            line.setOrientation(LinearLayout.HORIZONTAL);
            for (int i = r; i < Math.min(r + 2, all.length); i++) {
                PixelAvatar.Character c = all[i];
                boolean on = c == picked;
                LinearLayout cell = new LinearLayout(this);
                cell.setOrientation(LinearLayout.VERTICAL);
                cell.setGravity(Gravity.CENTER_HORIZONTAL);
                cell.setPadding(Ui.dp(this, 8), Ui.dp(this, 8), Ui.dp(this, 8), Ui.dp(this, 8));
                cell.setBackground(Ui.rounded(this, Ui.DISPLAY, 14,
                        on ? Ui.ORANGE : Ui.border(this)));
                cell.setContentDescription(c.displayName()
                        + (on ? s(" (선택됨)", " (selected)") : ""));
                PixelAvatar preview = new PixelAvatar(this);
                preview.setCharacter(c);
                preview.setReducedMotion(true);   // a still preview, not four animations
                cell.addView(preview, new LinearLayout.LayoutParams(
                        Ui.dp(this, 72), Ui.dp(this, 72)));
                TextView name = new TextView(this);
                name.setText((on ? "● " : "○ ") + c.displayName());
                name.setTextSize(13);
                name.setGravity(Gravity.CENTER);
                name.setTextColor(on ? Ui.ORANGE : 0xFFFFFFFF);
                cell.addView(name, Ui.row(this, 4));
                cell.setClickable(true);
                cell.setFocusable(true);
                cell.setOnClickListener(v -> {
                    PixelAvatar.save(this, c);
                    if (avatarView != null) avatarView.setCharacter(c);
                    PilotService.refreshAvatar();
                    showHome();   // repaint the selection marks
                });
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                if (i > r) lp.leftMargin = Ui.dp(this, 8);
                line.addView(cell, lp);
            }
            box.addView(line, Ui.row(this, 8));
        }
        return box;
    }

    /**
     * Checklist row 8: the app operation policy. This screen is its only writer -
     * no command carries a policy field, and MuseDive's own package is blocked for
     * remote commands, so these switches cannot be tapped from the other end.
     */
    private View policyRow() {
        AppPolicy policy = AppPolicyStore.load(this);
        LinearLayout box = Ui.moduleBox(this);
        TextView head = new TextView(this);
        head.setText("08  ●  " + s("앱 조작 정책", "App operation policy"));
        head.setTextSize(16);
        head.setTypeface(Typeface.DEFAULT_BOLD);
        head.setTextColor(Ui.ink(this));
        box.addView(head);
        box.addView(Ui.caption(this, s(
                "이 폰에서만 정하고, Muse 명령으로는 바꿀 수 없습니다. 차단된 앱은 누르기·입력뿐 아니라 화면 글자 읽기와 스크린샷도 거부합니다. 홈으로 나가기, 상태 확인, 가이드는 항상 됩니다. MuseDive 자신도 원격 명령으로는 조작할 수 없습니다.",
                "Set only on this phone; no Muse command can change it. A blocked app is refused screen reading and screenshots as well as taps and typing. Home, health and the guide always work, and MuseDive itself is off limits to remote commands.")),
                Ui.row(this, 4));

        Switch kakao = new Switch(this);
        kakao.setText(s("카카오톡 조작 허용 (기본 꺼짐)", "Allow KakaoTalk (off by default)"));
        kakao.setTextSize(15);
        kakao.setTextColor(Ui.ink(this));
        kakao.setChecked(policy.kakaoAllowed);
        box.addView(kakao, Ui.row(this, 10));
        box.addView(Ui.caption(this, s(
                "켜면 카카오톡을 읽고 조작할 수 있습니다. 자동화로 카카오 계정이 제한될 위험이 있고, 카카오페이도 카카오톡 안에 있습니다.",
                "On, Muse may read and operate KakaoTalk. Automation can get a Kakao account restricted, and KakaoPay lives inside KakaoTalk.")),
                Ui.row(this, 4));

        Switch finance = new Switch(this);
        finance.setText(s("금융·인증 앱 조작 허용 (기본 꺼짐)", "Allow finance/auth apps (off by default)"));
        finance.setTextSize(15);
        finance.setTextColor(Ui.ink(this));
        finance.setChecked(policy.financeAllowed);
        box.addView(finance, Ui.row(this, 10));
        box.addView(Ui.caption(this, s(
                "꺼져 있으면 알려진 한국 은행·카드·증권·토스·PASS·삼성페이 등을 막습니다. 켜면 읽고 조작할 수 있습니다. 목록은 최선을 다한 것일 뿐 완전하지 않습니다 — 목록에 없는 앱이나 일반 앱 안의 금융 화면(예: 네이버 안 네이버페이)은 못 잡으니, 아는 앱은 아래에 직접 더하세요.",
                "Off, known Korean banks, cards, brokerages, Toss, PASS and Samsung Pay are blocked; on, Muse may read and operate them. Best-effort, not complete: an unlisted app, or a finance screen inside a general app, is not caught - add packages you know below.")),
                Ui.row(this, 4));

        EditText extra = Ui.field(this,
                s("추가로 차단할 패키지 (쉼표 구분, 예: com.example.bank)",
                        "Extra blocked packages (comma-separated)"), false, false);
        extra.setText(AppPolicyStore.extraText(this));
        box.addView(extra, Ui.row(this, 8));
        box.addView(Ui.caption(this, s(
                "여기 적은 패키지는 위 토글과 무관하게 항상 차단됩니다.",
                "Packages named here are always blocked, whatever the switches say.")),
                Ui.row(this, 4));

        Runnable save = () -> AppPolicyStore.save(this, kakao.isChecked(), finance.isChecked(),
                extra.getText().toString());
        kakao.setOnCheckedChangeListener((v, on) -> save.run());
        finance.setOnCheckedChangeListener((v, on) -> save.run());
        box.addView(Ui.button(this, s("추가 차단 저장", "Save extra blocked packages"),
                v -> save.run()), Ui.row(this, 8));
        return box;
    }

    private void paintVoice() {
        paintCall();
        paintTalk();
        if (avatarView != null) avatarView.setMood(PilotService.currentMood());
    }

    private void paintCall() {
        RealtimeCall call = PilotService.call();
        boolean active = call != null && call.active();
        if (callButton != null) {
            callButton.setText(active ? s("통화 종료", "End the call")
                    : s("실시간 통화", "Realtime call"));
            callButton.setBackground(Ui.rounded(this,
                    active ? Ui.RED : Ui.key(this), 10, Ui.border(this)));
        }
        if (callView == null) return;
        // The detail is shown as it came, refusal included: a server that does
        // not admit paired devices to realtime voice answers 404, and saying
        // so beats a spinner. The voice note below still works.
        StringBuilder sb = new StringBuilder(PilotService.callDetail());
        if (!PilotService.callUserText().isEmpty()) {
            if (sb.length() > 0) sb.append("\n");
            sb.append(s("나: ", "you: ")).append(PilotService.callUserText());
        }
        if (!PilotService.callMuseText().isEmpty()) {
            if (sb.length() > 0) sb.append("\n");
            sb.append("Muse: ").append(PilotService.callMuseText());
        }
        callView.setText(sb.toString());
    }

    private void toggleCall() {
        PilotService.ensureBridge(this);
        if (PilotService.call().active()) {
            PilotService.endCall();
            return;
        }
        if (!"home".equals(screen)) showHome();
        if (!PilotService.bridge().isPaired()) {
            showPairing();
            return;
        }
        if (!granted(Manifest.permission.RECORD_AUDIO)) {
            requestPerms(new String[] {Manifest.permission.RECORD_AUDIO});
            PilotService.noteCallDetail(s("마이크를 허용한 뒤 실시간 통화를 다시 눌러 주세요.",
                    "Allow the microphone, then press realtime call again."));
            return;
        }
        if (!PilotService.running()) PilotService.start(this); // a call prepares first
        PilotService.startCall(this);   // a refusal is already the call detail
        paintVoice();
    }

    private void paintStatus() {
        if (statusView == null) return;
        MuseBridge b = PilotService.bridge();
        String head = AppState.isArmed()
                ? (PilotService.connected() ? s("● 지시 대기 중", "● Waiting for instructions")
                                            : s("○ 준비 중", "○ Preparing"))
                : s("○ 대기 중이 아닙니다", "○ Not waiting");
        String node = b != null && b.isPaired() ? "\n" + b.nodeId() : "";
        String last = AppState.lastCommand == null || AppState.lastCommand.isEmpty()
                ? "" : "\n" + s("마지막 명령: ", "last: ") + AppState.lastCommand;
        statusView.setText(head + "\n" + PilotService.statusText() + node + last);
        if (avatarView != null) avatarView.setMood(PilotService.currentMood());
        if (armButton != null) {
            boolean armed = AppState.isArmed();
            armButton.setText(armed ? s("정지", "Stop") : s("준비하고 대기", "Prepare and wait"));
            armButton.setBackground(Ui.rounded(this, armed ? Ui.RED : Ui.ORANGE, 10, Ui.border(this)));
        }
    }

    private void paintTalk() {
        if (talkView == null) return;
        StringBuilder sb = new StringBuilder(PilotService.talkStatus());
        if (!PilotService.talkHeard().isEmpty()) {
            sb.append("\n").append(s("들은 말: ", "heard: ")).append(PilotService.talkHeard());
        }
        if (!PilotService.talkReply().isEmpty()) {
            sb.append("\nMuse: ").append(PilotService.talkReply());
        }
        talkView.setText(sb.toString());
    }

    private void toggleArmed() {
        if (AppState.isArmed() || PilotService.running()) {
            PilotService.stop(this);   // hangs the call up and cancels a note too
            showHome();
            return;
        }
        MuseBridge b = PilotService.ensureBridge(this);
        if (!b.isPaired()) {
            showPairing();
            return;
        }
        if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS)) {
            requestPerms(notificationPerms());
        }
        PilotService.start(this);
        paintStatus();
    }

    private void startTalk() {
        talkWhenReady = false;
        if (!"home".equals(screen)) showHome();
        PilotService.ensureBridge(this);
        TalkController talker = PilotService.talker();
        if (talker.busy()) {
            talker.talk(); // listening: finish and send; otherwise cancel
            return;
        }
        if (PilotService.call().active()) {
            PilotService.noteTalkStatus(s("실시간 통화 중에는 음성 노트를 보낼 수 없습니다. 통화를 먼저 종료해 주세요.",
                    "No voice note during a realtime call. End the call first."));
            return;
        }
        MuseBridge b = PilotService.ensureBridge(this);
        if (!b.isPaired()) {
            showPairing();
            return;
        }
        if (!granted(Manifest.permission.RECORD_AUDIO)) {
            requestPerms(new String[] {Manifest.permission.RECORD_AUDIO});
            PilotService.noteTalkStatus(s("마이크를 허용한 뒤 대화를 다시 눌러 주세요.",
                    "Allow the microphone, then press talk again."));
            return;
        }
        if (!PilotService.running()) PilotService.start(this); // talk prepares first
        PilotService.prepareVoiceNote();
        talker.talk();
    }

    // --------------------------------------------------------------- pairing

    private LinearLayout subScreen(String name, String title) {
        screen = name;
        statusView = null;
        armButton = null;
        talkView = null;
        callView = null;
        callButton = null;
        avatarView = null;
        pairingNote = null;
        exportNote = null;
        LinearLayout col = Ui.column(this);
        col.addView(Ui.button(this, s("← 돌아가기", "← Back"), v -> showHome()));
        col.addView(Ui.title(this, title), Ui.row(this, 16));
        return col;
    }

    private void showPairing() {
        LinearLayout col = subScreen("pairing", s("Muse 연결", "Connect Muse"));
        MuseBridge bridge = PilotService.ensureBridge(this);
        TextView note = Ui.caption(this, bridge.isPaired()
                ? s("이미 연결돼 있습니다: ", "Already paired: ") + bridge.nodeId()
                : s("세 가지 길이 있습니다. 페어링 QR을 스캔하거나, PC에서 한 번 페어링해 만든 JSON을 가져오거나, Muse 앱이 있는 다른 폰으로 블루투스 페어링하세요. 이 폰 혼자서는 자기 자신과 페어링할 수 없습니다.",
                        "Scan a pairing QR, import pairing JSON made on a PC, or pair over Bluetooth with a second phone. This phone cannot pair with itself."));
        col.addView(note, Ui.row(this, 8));

        col.addView(Ui.monoLabel(this, "01 qr"), Ui.row(this, 24));
        col.addView(Ui.caption(this, s(
                "페어링 JSON이 담긴 QR을 이 폰 카메라로 읽습니다. 카메라 권한은 스캔 화면에서만 묻고, 읽은 내용은 저장도 기록도 하지 않습니다. QR에 토큰이 들어 있으니 남의 화면에 띄운 코드는 스캔하지 마세요.",
                "Reads a QR carrying pairing JSON with this phone's camera. Camera permission is asked on the scan screen only, and nothing read is stored or logged. A pairing QR carries tokens: do not scan one off someone else's screen.")),
                Ui.row(this, 8));
        pairingNote = Ui.caption(this, "");
        col.addView(Ui.primary(this, s("QR 코드 스캔", "Scan a QR code"),
                v -> startActivityForResult(new Intent(this, QrScanActivity.class), REQ_QR)),
                Ui.row(this, 8));
        col.addView(pairingNote, Ui.row(this, 8));

        col.addView(Ui.monoLabel(this, "02 json"), Ui.row(this, 24));
        EditText json = Ui.field(this, s("페어링 JSON 붙여넣기", "Paste pairing JSON"), false, true);
        col.addView(json, Ui.row(this, 8));
        TextView jsonNote = Ui.caption(this, "");
        col.addView(Ui.primary(this, s("JSON 가져오기", "Import JSON"), v -> {
            String err = PilotService.ensureBridge(this)
                    .importPairingJson(json.getText().toString().trim());
            json.setText("");
            if (err == null) showHome();
            else jsonNote.setText(err);
        }), Ui.row(this, 8));
        col.addView(Ui.button(this, s("파일에서 가져오기", "Import from file"), v -> {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
            startActivityForResult(i, REQ_FILE);
        }), Ui.row(this, 8));
        col.addView(jsonNote, Ui.row(this, 8));

        col.addView(Ui.monoLabel(this, "03 bluetooth"), Ui.row(this, 24));
        col.addView(Ui.caption(this, s(
                "Muse SDK 토큰(mgst_…)을 넣고 시작하세요. 다른 폰의 Muse 앱에서 커뮤니티 기기를 허용하고 MG-and 를 고른 뒤 \"Use current connection\"을 누르세요. 페어링 동안 이 폰의 블루투스 이름이 잠시 MG-and 로 바뀌었다가 돌아옵니다.",
                "Enter your Muse SDK token and start. On the other phone, allow community devices, pick MG-and, then \"Use current connection\". This phone's Bluetooth name becomes MG-and during pairing and is restored after.")),
                Ui.row(this, 8));
        EditText token = Ui.field(this, "mgst_…", true, false);
        col.addView(token, Ui.row(this, 8));
        bleView = Ui.caption(this, "");
        col.addView(Ui.primary(this, s("블루투스 페어링 시작 (MG-and)", "Start Bluetooth pairing (MG-and)"), v -> {
            if (!bluetoothPermsGranted()) {
                requestPerms(bluetoothPerms());
                bleView.setText(s("블루투스 권한을 허용한 뒤 다시 눌러 주세요.",
                        "Allow Bluetooth, then press again."));
                return;
            }
            String t = token.getText().toString();
            token.setText("");
            if (ble == null) {
                ble = new BlePairingServer(this, new BlePairingServer.Listener() {
                    @Override public void onStatus(String status, boolean running) {
                        if (bleView != null) bleView.setText(status);
                        PilotService.noteStatus(status);
                    }
                    @Override public String onPaired(
                            io.github.papilion.musedive.protocol.PairingRecord record) {
                        return PilotService.ensureBridge(MainActivity.this).importRecord(record);
                    }
                });
            }
            ble.start(t);
        }), Ui.row(this, 8));
        col.addView(Ui.button(this, s("블루투스 페어링 중지", "Stop Bluetooth pairing"), v -> {
            if (ble != null) ble.stop();
            bleView.setText(s("중지했습니다.", "Stopped."));
        }), Ui.row(this, 8));
        col.addView(bleView, Ui.row(this, 8));
        col.addView(Ui.caption(this, s(
                "바로 끊기면 다른 폰의 설정 → 블루투스에서 이 기기의 옛 등록을 지우고, 양쪽 블루투스를 껐다 켠 뒤 다시 시도하세요.",
                "If it drops at once, forget any stale entry for this device on the other phone, toggle Bluetooth on both, and retry.")),
                Ui.row(this, 8));

        if (bridge.isPaired()) {
            col.addView(Ui.monoLabel(this, "04 export"), Ui.row(this, 24));
            col.addView(Ui.caption(this, s(
                    "지금 페어링을 JSON 파일로 저장해 재설치 뒤 \"파일에서 가져오기\"로 되돌릴 수 있습니다. 파일에는 자격증명이 평문으로 들어 있으니, 누르면 먼저 경고를 확인합니다. 이 화면에서 직접 누를 때만 되고, Muse 명령으로는 내보낼 수 없습니다.",
                    "Save the current pairing as a JSON file so a reinstall can restore it with \"Import from file\". The file holds plaintext credentials, so a warning comes first. Only a press on this screen can do it; no Muse command can export it.")),
                    Ui.row(this, 8));
            exportNote = Ui.caption(this, "");
            col.addView(Ui.button(this, s("페어링 JSON 내보내기", "Export pairing JSON"),
                    v -> confirmPairingExport()), Ui.row(this, 8));
            col.addView(exportNote, Ui.row(this, 8));
            col.addView(Ui.stopButton(this, s("페어링 지우기", "Forget pairing"), v -> {
                PilotService.stop(this);
                PilotService.ensureBridge(this).forget();
                showHome();
            }), Ui.row(this, 24));
        }
        setContentView(Ui.screen(this, col));
    }

    /** Credential warning first; the JSON itself is read only after the
     *  user has picked a destination, so plaintext is never held while a
     *  picker sits open, and it is never shown, copied or logged. */
    private void confirmPairingExport() {
        new AlertDialog.Builder(this)
                .setTitle(s("자격증명 파일입니다", "This file is a credential"))
                .setMessage(s(
                        "저장할 JSON에는 이 기기의 페어링 토큰이 평문으로 들어 있습니다. 파일을 가진 사람은 토큰이 바뀌거나 기기가 제거될 때까지 이 기기처럼 행동할 수 있습니다.\n\n안전한 곳에만 저장하고, 메일·메신저·공유 클라우드로 보내지 말고, 가져온 뒤에는 사본을 지우세요. 내보낸 뒤 이 앱이 토큰을 갱신하면 파일이 낡아 가져오기가 실패할 수 있으니, 재설치 직전에 내보내는 것이 좋습니다.",
                        "The JSON holds this device's pairing tokens in plaintext. Whoever has the file can act as this device until the tokens rotate or the device is removed.\n\nStore it somewhere safe, do not send it by mail, messenger or shared cloud, and delete copies after importing. If this app refreshes its tokens after the export the file can go stale, so export right before reinstalling."))
                .setNegativeButton(s("취소", "Cancel"), null)
                .setPositiveButton(s("이해했고 저장", "I understand, save"), (d, w) -> {
                    Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT)
                            .addCategory(Intent.CATEGORY_OPENABLE)
                            .setType(PairingExport.MIME_TYPE)
                            .putExtra(Intent.EXTRA_TITLE, PairingExport.FILE_NAME);
                    startActivityForResult(i, REQ_EXPORT);
                })
                .show();
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == REQ_EXPORT) {
            if (result != RESULT_OK || data == null || data.getData() == null) return;
            Uri uri = data.getData();
            new Thread(() -> {
                String note;
                String json = PilotService.ensureBridge(this).exportPairingJsonForUi();
                if (json == null) {
                    note = s("내보낼 페어링이 없습니다. 방금 만든 빈 파일은 지워 주세요.",
                            "No pairing to export. Delete the empty file just created.");
                } else {
                    // "wt": truncate, so overwriting a longer old export can
                    // never leave a credential tail behind the new JSON.
                    try (OutputStream out = getContentResolver().openOutputStream(uri, "wt")) {
                        if (out == null) throw new Exception("no stream");
                        out.write(json.getBytes(StandardCharsets.UTF_8));
                        out.write('\n');
                        note = s("저장했습니다. 자격증명 파일이니 안전하게 보관하고, 가져온 뒤 사본을 지우세요.",
                                "Saved. It is a credential file: keep it safe and delete copies after importing.");
                    } catch (Exception e) {
                        note = s("파일을 쓰지 못했습니다.", "Could not write that file.");
                    }
                }
                String done = note;
                main.post(() -> { if (exportNote != null) exportNote.setText(done); });
            }, "musedive-export").start();
            return;
        }
        if (request == REQ_QR) {
            if (result != RESULT_OK || data == null) return;   // backed out; nothing to say
            String text = data.getStringExtra(QrScanActivity.EXTRA_QR_TEXT);
            String err = text == null || text.trim().isEmpty()
                    ? s("QR에서 읽은 내용이 없습니다.", "That QR carried nothing.")
                    : PilotService.ensureBridge(this).importPairingJson(text.trim());
            if (err == null) {
                showHome();
            } else if (pairingNote != null) {
                // The code's contents are never echoed back: a pairing QR, or a
                // near miss of one, carries tokens.
                pairingNote.setText(s("이 QR로는 페어링하지 못했습니다: ", "That QR did not pair: ") + err
                        + s(". 페어링 JSON이 담긴 QR인지 확인하거나, JSON 붙여넣기를 쓰세요.",
                                ". Check it is a pairing-JSON QR, or paste the JSON instead."));
            }
            return;
        }
        if (request != REQ_FILE || result != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        new Thread(() -> {
            String err;
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                if (in == null) throw new Exception("no stream");
                ByteArrayOutputStream buf = new ByteArrayOutputStream();
                byte[] chunk = new byte[4096];
                int n;
                while ((n = in.read(chunk)) > 0) {
                    buf.write(chunk, 0, n);
                    if (buf.size() > 65536) throw new Exception("too large");
                }
                err = PilotService.ensureBridge(this)
                        .importPairingJson(new String(buf.toByteArray(), StandardCharsets.UTF_8).trim());
            } catch (Exception e) {
                err = s("파일을 읽지 못했습니다.", "Could not read that file.");
            }
            String done = err;
            main.post(() -> {
                if (done == null) showHome();
                else if (pairingNote != null) pairingNote.setText(done);
            });
        }, "musedive-import").start();
    }

    // ----------------------------------------------------------------- tests

    private void showPlanTest() {
        LinearLayout col = subScreen("plan", s("플랜 시험", "Plan test"));
        col.addView(Ui.caption(this, s(
                "ADVPILOT 1 플랜을 이 폰에서 바로 실행합니다. 내가 누른 시험이라 대기 상태와 무관하게 실행되니, 내용을 확인하고 누르세요. 접근성 서비스가 켜져 있어야 합니다.",
                "Runs an ADVPILOT 1 plan right here, armed or not, because you pressed it. Read it first. Accessibility must be on.")),
                Ui.row(this, 8));
        EditText plan = Ui.field(this, "ADVPILOT 1; …; END", false, true);
        plan.setText("ADVPILOT 1; OPEN 설정 | Settings; SEE 배터리 | Battery; END");
        col.addView(plan, Ui.row(this, 12));
        TextView out = Ui.caption(this, "");
        out.setTextIsSelectable(true);
        Button run = Ui.primary(this, s("실행", "Run"), null);
        run.setOnClickListener(v -> {
            String text = plan.getText().toString().trim();
            run.setEnabled(false);
            out.setText(s("실행 중입니다. 화면을 건드리지 마세요.", "Running. Do not touch the screen."));
            new Thread(() -> {
                String result;
                try {
                    PilotService.ensureBridge(this);
                    Map<String, Object> r = AppState.runLocally(
                            () -> PilotService.executeCommand("phone.run", Json.obj("plan", text)));
                    result = Json.stringify(r);
                } catch (RuntimeException e) {
                    result = s("오류: ", "Error: ") + e;
                }
                String done = result;
                main.post(() -> {
                    run.setEnabled(true);
                    out.setText(done);
                });
            }, "musedive-plan-test").start();
        });
        col.addView(run, Ui.row(this, 8));
        col.addView(out, Ui.row(this, 12));
        setContentView(Ui.screen(this, col));
    }

    private void showClickTest() {
        LinearLayout col = subScreen("click", s("클릭 테스트", "Click test"));
        col.addView(Ui.caption(this, s(
                "접근성 서비스가 빨간 칸 한가운데를 한 번 누릅니다. 클릭이 닿으면 초록으로 바뀝니다. 빨강과 초록은 화면 취득 검사 신호라 원본 그대로 둡니다.",
                "The accessibility service taps the middle of the red square once. It turns green when the click arrives.")),
                Ui.row(this, 8));
        TextView target = new TextView(this);
        target.setText(s("아래 \"클릭 테스트 시작\"을 누르세요", "Tap \"Start the click test\" below"));
        target.setTextColor(0xFFFFFFFF);
        target.setTextSize(17);
        target.setGravity(Gravity.CENTER);
        target.setBackground(Ui.rounded(this, 0xFFB51F24, 22, 0));
        target.setContentDescription("probe-target");
        boolean[] armedTest = {false};
        target.setOnClickListener(v -> {
            if (!armedTest[0]) return;
            target.setBackground(Ui.rounded(this, 0xFF03AD40, 22, 0));
            target.setTextColor(0xFF111111);
            target.setText(s("닿았습니다", "It arrived"));
        });
        LinearLayout.LayoutParams tp = Ui.row(this, 16);
        tp.height = Ui.dp(this, 240);
        col.addView(target, tp);
        TextView note = Ui.caption(this, "");
        col.addView(Ui.primary(this, s("클릭 테스트 시작", "Start the click test"), v -> {
            if (MuseDiveAccessibilityService.instance() == null) {
                note.setText(s("먼저 접근성 서비스를 켜 주세요.", "Turn the accessibility service on first."));
                return;
            }
            armedTest[0] = true;
            target.setBackground(Ui.rounded(this, 0xFFB51F24, 22, 0));
            target.setTextColor(0xFFFFFFFF);
            target.setText(s("시험 중… 화면을 건드리지 마세요", "Testing… do not touch the screen"));
            int[] at = new int[2];
            target.getLocationOnScreen(at);
            int x = at[0] + target.getWidth() / 2;
            int y = at[1] + target.getHeight() / 2;
            new Thread(() -> {
                try { Thread.sleep(600); } catch (InterruptedException ignored) { }
                String result;
                try {
                    PilotService.ensureBridge(this);
                    Map<String, Object> r = AppState.runLocally(
                            () -> PilotService.executeCommand("phone.tap", Json.obj("x", x, "y", y)));
                    result = Json.bool(r, "ok", false)
                            ? s("탭을 보냈습니다 (" + x + ", " + y + " px).", "Tap sent (" + x + ", " + y + " px).")
                            : s("탭 실패: ", "Tap failed: ") + Json.str(r, "error", "?");
                } catch (RuntimeException e) {
                    result = s("오류: ", "Error: ") + e;
                }
                String done = result;
                main.post(() -> note.setText(done));
            }, "musedive-click-test").start();
        }), Ui.row(this, 16));
        col.addView(note, Ui.row(this, 8));
        setContentView(Ui.screen(this, col));
    }

    // ----------------------------------------------------------------- relay

    private void showRelay() {
        LinearLayout col = subScreen("relay", s("릴레이 설정", "Relay settings"));
        PilotService.ensureBridge(this);
        RelayBridge relay = PilotService.relay();
        col.addView(Ui.caption(this, s(
                "선택 사항입니다. 설정하지 않으면 꺼져 있습니다. 원격 에이전트가 지시를 올려 두는 중계 서비스(docs/API-REFERENCE.md)에 붙을 때만 씁니다. https만 받고, 플랜만 실행하며, 화면 이미지와 글자는 보내지 않습니다.",
                "Optional, off unless configured. https only, plans only, never screen images or text.")),
                Ui.row(this, 8));
        TextView state = Ui.text(this, relay.label());
        col.addView(state, Ui.row(this, 12));
        EditText origin = Ui.field(this, "https://relay.example.com", false, false);
        origin.setText(relay.origin());
        EditText header = Ui.field(this, s("게이트웨이 헤더 이름", "Gateway header name"), false, false);
        header.setText(relay.gatewayHeader());
        EditText key = Ui.field(this, s("연결 키", "Connection key"), true, false);
        EditText code = Ui.field(this, s("페어링 코드 (16진수 48자리)", "Pairing code (48 hex)"), true, false);
        col.addView(origin, Ui.row(this, 8));
        col.addView(header, Ui.row(this, 8));
        col.addView(key, Ui.row(this, 8));
        col.addView(code, Ui.row(this, 8));
        col.addView(Ui.primary(this, s("릴레이 페어링", "Pair relay"), v -> {
            String o = origin.getText().toString();
            String h = header.getText().toString();
            String k = key.getText().toString();
            String cd = code.getText().toString();
            key.setText("");
            code.setText("");
            state.setText(s("페어링 중입니다.", "Pairing."));
            new Thread(() -> {
                String err = relay.pair(o, h, k, cd);
                main.post(() -> state.setText(err == null ? relay.label() : err));
            }, "musedive-relay-pair").start();
        }), Ui.row(this, 8));
        col.addView(Ui.button(this, s("릴레이 연결 지우기", "Forget relay"), v -> {
            relay.forget();
            state.setText(relay.label());
        }), Ui.row(this, 8));
        setContentView(Ui.screen(this, col));
    }

    // ------------------------------------------------------- permissions etc

    private boolean granted(String p) {
        return checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean notificationsOn() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        return nm != null && nm.areNotificationsEnabled();
    }

    private String[] notificationPerms() {
        return Build.VERSION.SDK_INT >= 33
                ? new String[] {Manifest.permission.POST_NOTIFICATIONS} : new String[0];
    }

    private String[] bluetoothPerms() {
        return Build.VERSION.SDK_INT >= 31
                ? new String[] {Manifest.permission.BLUETOOTH_ADVERTISE,
                        Manifest.permission.BLUETOOTH_CONNECT}
                : new String[0];
    }

    private boolean bluetoothPermsGranted() {
        for (String p : bluetoothPerms()) if (!granted(p)) return false;
        return true;
    }

    private boolean bluetoothReady() {
        BluetoothManager bm = (BluetoothManager) getSystemService(BLUETOOTH_SERVICE);
        BluetoothAdapter a = bm == null ? null : bm.getAdapter();
        return a != null && a.isEnabled() && bluetoothPermsGranted();
    }

    private void requestPerms(String[] perms) {
        if (perms.length == 0) {
            showHome();
            return;
        }
        requestPermissions(perms, REQ_PERMS);
    }

    @Override public void onRequestPermissionsResult(int request, String[] perms, int[] results) {
        super.onRequestPermissionsResult(request, perms, results);
        if ("home".equals(screen)) showHome();
    }

    /** Dynamic shortcuts: talk and stop, the Android stand-in for the round button. */
    private void publishShortcuts() {
        ShortcutManager sm = getSystemService(ShortcutManager.class);
        if (sm == null) return;
        Intent talk = new Intent(this, MainActivity.class)
                .setAction(Intent.ACTION_VIEW).putExtra(EXTRA_TALK, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        Intent stop = new Intent(this, MainActivity.class)
                .setAction(Intent.ACTION_VIEW).putExtra(EXTRA_STOP, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        try {
            sm.setDynamicShortcuts(Arrays.asList(
                    new ShortcutInfo.Builder(this, "talk")
                            .setShortLabel(s("말하기", "Talk"))
                            .setLongLabel(s("Muse에게 말하기", "Talk to Muse"))
                            .setIcon(PilotService.dotIcon(Ui.ORANGE))
                            .setIntent(talk).build(),
                    new ShortcutInfo.Builder(this, "stop")
                            .setShortLabel(s("정지", "Stop"))
                            .setLongLabel(s("MuseDive 정지", "Stop MuseDive"))
                            .setIcon(PilotService.dotIcon(Ui.RED))
                            .setIntent(stop).build()));
        } catch (RuntimeException ignored) {
            // Launcher without shortcut support; the tile and notification remain.
        }
    }
}
