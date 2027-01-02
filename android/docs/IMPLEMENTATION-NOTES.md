# MuseDive Android 구현 노트 (Lead 리뷰용)

2026-12-21. 원본 notef-neighbor/musedive-iphone (Apache-2.0) 텍스트 대조 기반 신규 구현.
원본 스크립트/빌드 실행 없음, 파일·바이너리·아이콘 복사 없음. GitHub 쓰기 없음.

## 결정 요약

- **Java 11, 런타임 의존성 1개** — ZXing core 3.5.3(Apache-2.0, 순수 Java, 전이 의존성
  없음)뿐이다. 처음엔 0이었으나 QR 디코더를 자체 구현하는 것은 JSON·WebSocket·X25519와
  다른 종류의 일이라 받아들였다. jar는 저장소에 없고 Gradle은 Maven Central,
  build-local.sh는 .deps/에 한 번 받아 SHA256 고정값을 매 빌드 검사한다.
  표기는 android/THIRD_PARTY.md (루트 THIRD_PARTY_NOTICES.md는 업스트림 파일이라 안 건드림).
  Kotlin/OkHttp/AndroidX/CameraX 없음. 이유: 이 VM에 Gradle/Kotlin이
  없고 검증된 로컬 파이프라인이 javac(JDK17)+d8+aapt2(SDK 도구)다. CI는
  AGP 8.5.2 + Gradle 8.7(setup-gradle, wrapper jar 없음), testImplementation junit 4.13.2만.
  JSON·WebSocket(RFC6455/SSLSocket)·X25519·P-256은 자체 구현, UI는 프로그래매틱.
- minSdk 30 (AccessibilityService.takeScreenshot), target/compile 34.
  X25519 순수 Java인 이유: 플랫폼 X25519는 API 33+. Noise는 원본 확인 결과 ChaCha가 아니라
  **Noise_XX_25519_AESGCM_SHA256**.
- 음성 두 경로. (1) 음성 노트: 원본 실제 경로(16kHz WAV, /chat/subscribe+/chat/stream) +
  텍스트 답을 기기 TTS로 낭독, 그대로 이식. (2) 실시간 통화: SDK 문서 기반 신규 구현
  (D절). 원본의 통화 가능 여부 확인(call probe)만 이식하는 대신 통화 자체를 구현했고,
  서버가 거절하면 그 상태가 곧 가용성 답이다. 노트는 항상 되는 경로로 남는다.
- armed 게이트는 원본보다 엄격: 대기 전에는 device.health/guide 외 거부. 앱 내 플랜/클릭
  시험만 사용자 버튼 입력에 한해 스레드 로컬 인가(AppState.runLocally), 정지 시 진행 중
  시험도 취소되고 원격 명령 스레드에는 영향이 없다.
- camera.capture는 원본과 같이 스크린샷. CAMERA 권한은 QR 스캔 화면에서만 묻고,
  FGS 타입은 dataSync|microphone뿐이다(camera 타입 없음 — 초기 노트의 camera 선언은
  최종 매니페스트에 없다).

## 실측 (2026-12-21, 이 VM)

- `android/build-local.sh` 전수 실행 통과 (/tmp 깨끗한 복사본, ZXing jar 새로 받아
  SHA256 검사까지): 소스 34개 javac(Java 11, android-34) → d8 → aapt2 compile/link →
  zipalign → apksigner 디버그 서명 v3 검증. APK 417K (ZXing 미축소 포함; 통합 전 129K),
  io.github.papilion.musedive 1/0.1.0, min30/target34. (APK·jar·.deps는 /tmp에만)
- 단위테스트 58/58 통과, **진짜 JUnit 4.13.2**로 실행 (Maven Central jar, SHA1 대조;
  이전 37건 스텁 러너 실측을 대체). 기존 37 + 실시간 프로토콜 9 + 버블/아바타 12.
  RFC7748 X25519 벡터, AES-GCM 변조 거부, Noise XX+트랜스포트 왕복(다중 청크),
  원본 BLE 페어링 v5 벡터 완전 일치, 제어/BLE 프레이밍, VM 선택, 음성 턴 행 파싱,
  플랜 파서, SEE 규칙, 통화 와이어 형태·마이크 게이트, 버블 스냅/클램프, 아바타 프레임.
- Gradle/CI 자체는 미실행 (VM에 Gradle 없음). YAML 파싱 확인만.
- **실기기 미검증**: 실제 Muse 핸드셰이크/등록, BLE 페어링(MG-and 수용), 음성 노트 왕복,
  삼성 One UI 접근성 트리, 스크린샷 제한, settle/SEE 임계값(미측정), QS 타일 FGS,
  Android 15 dataSync 6시간, 릴레이 실서버, 태그 푸시 시 paths 필터 거동.
  통합분도 전부 미검증: 실시간 통화 실서버 입장(404 여부부터 미확인)·에코 제거·
  스피커/블루투스 라우팅·통화 중 착신, Camera2 미리보기 방향과 조밀한 QR 인식률,
  OEM 오버레이 제한, 접근성 제스처와 버블 터치 통과의 실거동, 백그라운드에서
  마이크 FGS 타입 재청구가 받아들여지는지.

## 포크에 넣을 때

- work/ 아래 android/, .github/workflows/android.yml, ANDROID.md가 그대로 들어간다.
  CONTRACT.md, notes-*.md는 빼고 이 파일을 android/docs/IMPLEMENTATION-NOTES.md로.
- 원본 .github 워크플로와 android.yml은 경로 필터로 분리. 첫 태그 android-v0.1.0에서
  paths+tags 거동 확인 필요 (안 돌면 workflow_dispatch 또는 트리거 분리).
- 릴리즈는 디버그 서명 + SHA256. wrapper jar가 없어 로컬 Gradle 사용자는 Gradle 8.7+ 필요,
  또는 build-local.sh.
- QUERY_ALL_PACKAGES는 phone.open용으로 실제 사용됨 (사이드로드 전제).

---


# A. 프로토콜/암호

# Notes A — core/ + protocol/ (2026-12-21)

Read (text only): MuseNoise, MusePairing, MuseVoice, PhoneCommand, CommandGate, CommandTiming,
MuseCallProbe, MuseBridge, MuseBridge+Voice, MuseBLEPeripheral, PhoneController/PilotSession
(gate parts), Tests/MuseProtocolTests (vectors), API-REFERENCE/SECURITY grep.

## Key correction
Upstream Noise is **Noise_XX_25519_AESGCM_SHA256**, not ChaCha20-Poly1305 (task brief said ChaCha).
AES-256-GCM via javax.crypto; pairing records also AES-GCM. No ChaCha anywhere.

## Correspondence
| Upstream | Android | Constants kept exactly |
|---|---|---|
| MuseProto/service envelopes | Noise (Reader, Frame, Header) | field numbers, wire types, service 0/1/2/3/6, reset 0-6, unknown-service/reset rejection |
| MuseNoiseFrame/Decoder | Noise.split/FrameDecoder | 65489 payload, 256 chunks, 16 MiB, 16 pending, 60 s expiry, poison on error, random i64 chunk id |
| CipherState/Symmetric/XX | Noise.CipherState/Symmetric/Initiator/Responder | name zero-padded 32, empty prologue, HKDF2, nonce=4 zero‖BE u64, max nonce 2^53-1, low-order list (7), all-zero DH reject, msg2>=96, msg3>=64, **static key generated fresh per handshake** |
| Transport | Noise.Transport | stream ids from 1, ServiceRequest/Response, server request frame rejected |
| Control framing | Noise.encodeControl/ControlDecoder | LE u32 prefix, 256 KiB out (prefix included), 4 MiB in, empty skipped, bad JSON skipped |
| MuseBLEConstants/Hosts/Record/VM | PairingRecord(+BleConstants, ServerHosts, Vm, VmSelector) | 3 UUIDs, api.muse.ai/hatch-api.meta.ai, hatch.metaaivm.com, record fields/defaults, VM preferred>default>first, sanitize <=64 printable |
| BLE framing | BleFraming | 0xFE, header 3, packet 160, chunks 255, message 8192 |
| PairingSession v5 + peripheral routing | PairingSession | transcript lines, labels, HKDF salt/info, session id 16, record nonce/AAD, counters, sensitive/plaintext status sets, wifi_scan stub, provision_v2 checks, wifi_connecting/connected -> auth_ok |
| MuseVoice | VoiceProtocol | 16 kHz WAV, side-chat UUID 7a4d2c9e-…, mcu-wearable, ack/row spellings, early 64, delta rules |
| MuseBridge | MuseBridge | /fetch_vms (Bearer, X-API-Version 1.0.0), /device_token/refresh (hatch_refresh:<after last colon>, device_id+sdk_token), wss /v1/noise?vm_id=, /api/gadget/control gadget service, link.register shape, ping 20 s, backoff 2->20 s, 401 refresh / authRejected / forbidden / unpaired, /fs/upload multipart (path, overwrite, create_parent, file; 8 s), image strip + image_omitted=exceeded_256kb_budget |
| Voice turn | MuseBridge.Session.voiceTurn | subscribe first, 404 fresh side chat, headers x-app-id hatch-web etc., ack 20 s, status 10 s, reply 60 s, settle 4 s, poll 200 ms, reset "turn over" |
| CommandGate+queueLimit | MuseBridge.Gate, Commands.queueLimit | FIFO ticket, 1..20 s, longest-run table, health/guide no ticket, expireAll on disconnect |
| registeredCommands/guide | Commands | 12 commands, same params/timeout_ms (15-120 s), Android wording, display pixels |
| Keychain | SecureStore | AndroidKeyStore AES-256-GCM, private prefs ciphertext |
| URLSessionWebSocket | WebSocketClient | RFC6455, masked, fragmentation, ping/pong, text skipped, 4 MiB |

## PairingSession API (for C; also in file javadoc)
`new PairingSession(sdkToken)` (generates gadget-<hex6>, mac 02:ad:70:.., fw 1.0.0) or full ctor;
fields `nodeId/deviceId/mac` + `nodeId()`; `deviceInfo(boolean)`, `handleHello(Map)` (throws Exception
whose message is the wire status), `decrypt(Map)`, `handleClientFinished(Map)`, `isConfirmed()`,
`markProvisioning()`, `encryptJson(String)`, `encryptStatus(String)`, `reset()`, `state()`.
Higher level also available: `handleMessage(byte[]) -> List<byte[]>` (whole messages in/out, C chunks),
`takeProvisionedRecord()`, `finishProvision(authOk, savedOk)`, plus `MuseBridge.verifyPairing(record)`.
C's adapter as of integration check compiles against this (its own routing duplicates handleMessage;
either is fine — coordinator may drop one).

## Deviations / decisions
- **Armed gate stricter than upstream**: upstream has no arm switch; readiness = screen sharing+HID+
  calibration, and camera.capture/phone.screen run before that check, device.health bypasses the gate,
  device.guide answered in bridge. Android per CONTRACT: !armed refuses everything except
  device.health/device.guide, checked after the queue so Stop blocks waiting commands.
- platform="linux" kept (upstream registers an iPhone as linux; gadget family is the Linux SDK's).
  display_name "MuseDive Android", model_id "musedive-android", version "0.2.0" (upstream's),
  User-Agent musedive-android/0.2.0, x-request-id musedive-<uuid>, upload boundary musedive-…
  (upstream: advpilot-ios/advpilot-; server acceptance of these strings unverified).
- Result still >256 KiB after image strip: upstream silently drops (try?); we send ok=false error.
- pairing_encrypted accepted via action (upstream) or type if action absent.
- WebSocket read timeout 90 s (upstream URLSession has no equivalent stated); hostname verification on.
- Command execution timeout: queue deadline enforced exactly; a handler that overruns its own
  timeout_ms is not killed (cannot safely) — B must keep its own budgets, as upstream does.
- X25519 and P-256 are pure-Java BigInteger, **not constant-time**; both scalars are ephemeral
  (per connection / per pairing attempt). Documented in code. Platform X25519 needs API 33.
- Json numbers are Double; integral doubles written without .0; keys sorted.
- No logging at all in core/protocol (no secrets, no statuses).

## Not implemented / unverified
- **Call probe not implemented** (MuseCallProbe + MuseBridge+CallProbe: /voice/realtime admission,
  end-call ack, verdicts). Not in CONTRACT's MuseBridge API; voice notes work without it. Add later
  if the UI wants a "calls available?" check — it actually starts and hangs up a call.
- No live server contact: handshake vs real hatch host, register acceptance, /chat/*, BLE pairing
  with the official app, and WebSocket against the real edge are all **unverified**.
- Staged pairing file import (upstream caches/muse-pairing.json) not ported.
- DEBUG diagnostics (VM list, Proxy-Status, voice event names) not ported.

## Measured
- javac -source 11 (JDK17, android-34.jar): core+protocol OK.
- Whole main tree compile: only error is B's AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER
  (API 30? symbol absent in android-34 stub path used) — A interfaces match B/C as written.
- JUnit 4.13.2 (local gradle lib): **14 tests OK, 1.14 s** — RFC7748 vector, AES-GCM tamper, JSON,
  Noise XX + transport round-trip vs responder (incl. >1 chunk), control framing, BLE chunks,
  record/hosts, VM vectors, voice turn, commands/queue, gate, and the **upstream pairing v5 vector
  exact** (device_pub, transcript_hash, session_id, both session keys, client_finished decrypt,
  pairing_confirmed+sdk_token).
- X25519 additionally cross-checked against JDK X25519 oracle, 5 random DHs equal (harness in /tmp,
  not committed; committed test uses the RFC vector + symmetry).


# B. 접근성/플랜

# notes-B — phone/ (accessibility, controller, plan)

2026-12-21. New code; upstream read as text only, nothing run or copied.

## Files

| File | What |
|---|---|
| `phone/PilotPlan.java` | ADVPILOT 1 parser + renderer + searchQuery. Pure JVM. |
| `phone/ScreenLogic.java` | Item/Snapshot/Deed, folding, matching, change share, banner/row/SEE rules. Pure JVM. |
| `phone/MuseDiveAccessibilityService.java` | Tree reading, settle, tap/click, gestures, scroll, global actions, app launch, typing, keys, screenshot. Plus package-private `Waits` (stop-aware sleep). |
| `phone/PlanExecutor.java` | `new PlanExecutor(ctx).run(String)` / `run(String, limitMs)` / `run(PilotPlan, limitMs)`, `failureText(report)`. Blocking. |
| `phone/PhoneController.java` | `CommandHandler`: camera.capture, phone.*, device.health. Blocking, serialised. |
| `src/test/.../phone/PlanParserTests.java`, `ScreenLogicTests.java` | JUnit4, org.junit only. |

## Upstream correspondence

Read: `docs/AGENT-GUIDE.md`, `Sources/Core/PilotPlan.swift`, `PlanExecutor.swift`,
`PlanExecutor+Apps.swift`, `PhoneCommand.swift`, `CommandGate.swift`, `ActionSettle.swift`,
`ScreenRules.swift`, `PilotIO.swift` (fold / hits / edge symbols), `RunReport+Text.swift`,
`Sources/App/PhoneController.swift` + `+Capture/+Settle/+Tap/+Typing/+Return`,
`PilotSession.swift` (command gate / refusals), `Sources/Device/MuseBridge.swift`
registeredCommands + guide, `Tests/PlanTextTests.swift`, `Tests/PhoneCommandTests.swift`,
`Tests/PlanExecutorTests.swift` (skimmed), `SECURITY.md`.
Not read in full: `PlanExecutor+Click.swift` / `+Setup` (pointer steering and iOS setup,
nothing to port), `PhoneController+PasteCheck` (OCR typing evidence).

| Upstream | Android |
|---|---|
| ScreenCaptureKit + OCR lines, fractions | Accessibility tree, display pixels |
| Luminance grid change fractions | Item-set Jaccard distance (folded text + coarse position + checked/selected/enabled) |
| Pointer steering, calibration, `confirmed_pointer` | `ACTION_CLICK` on node/nearest clickable ancestor, gesture fallback |
| ESP32 HID, keyboard extension, clipboard hop, romaji | `ACTION_SET_TEXT` spliced at cursor, read back; clipboard paste only when nothing was inserted |
| Spotlight search for OPEN, home stroke | Launcher label lookup + launch intent; `GLOBAL_ACTION_HOME`, both checked by foreground package |
| Back swipe from left edge | `GLOBAL_ACTION_BACK` |
| Result banner hiding the top 19% (`top_hidden`) | No banner of ours; the banner SEE rule is kept anyway |
| CommandGate serialisation, health ungated | Bridge (A) plus a lock in PhoneController; health bypasses both |

## Plan grammar — code, not guide

The upstream **code** is wider than AGENT-GUIDE / the registered `phone.run` description,
and I followed the code:

- `TYPE`: any printable Unicode (no control characters), 1–200 characters. Guide says
  ASCII 1–48. Android inserts Unicode directly, so narrowing it back would only break
  plans the iPhone version already accepts. **A's `Commands.java` still says
  "TYPE text (ASCII only)" — coordinator should fix that string.**
- `TAP` label minimum 1 character (guide: 2). "+" is a real button.
- `OPEN` accepts names with no ASCII at all; `searchQuery` kept for comparability but
  Android does not use it (direct label lookup).
- Otherwise exact: 1–16 steps, ≤4 alternatives, labels 1–40 graphemes, `WAIT` plain
  decimal 0.2–5, `;`/newline/CR separators, code fences and list numbers dropped,
  ASCII-only keywords (`ſee` is not a verb), quotes stripped, full-width `｜；` are label
  text, first broken line reported, line 0 for whole-plan faults, reason names unchanged.
- Safety policy unchanged: forbidden lists are empty upstream, so nothing but an empty
  plan is refused. Sending/paying/deleting stay the user's and their agent's decision,
  as SECURITY.md states. The guide's avoid-list belongs in the device guide, not in code.
- Grapheme counting: `BreakIterator` plus a merge for half-width voicing marks and
  combining marks Java leaves separate. Emoji ZWJ sequences may still count differently
  from Swift; only matters at the 40/200 boundary.

## SEE / verification adaptation

Same rules, tree evidence:

- Label must be spelled out (folded equal, or equal after edge decoration marks). No OCR
  tolerances (stray icon letter, ellipsised stem): the tree gives the real string, and a
  tolerance would let a plan click a row it did not name. Content descriptions count, so
  icon buttons with a description ARE tappable by plan — an Android gain over upstream.
- After a deed, the label must be in a new place, or the page replaced
  (share > 0.45), or the clicked row itself changed (words or checked/selected/enabled/
  focused — a switch confirms itself), or, after a key, any real change (> 0.02).
  After a stroke, same-place never confirms.
- Banner: new text in the top 19% over an unchanged page does not count.
- Thresholds are **not** upstream cell fractions and are **not measured**: nothing 0.05,
  key 0.02, stroke-moved 0.10, page-turned 0.45. One changed row of eight is ~0.22 of an
  item set. These need a real-device tuning pass; they are constants in `ScreenLogic`.
- Different foreground package = share 1.0 (the picture version could only infer it).
- Back with the keyboard up only closes the keyboard, which the tree does not show, so
  IME-window disappearance counts as an effect (else `BACK` would report `noEffect`).
- Search order kept: current (2.5 s load wait) → 1 page down → up to 3 backs in Settings
  only → 4 up → 4 down. Ambiguous label stops the run (`labelAmbiguous`); a row and the
  text inside it are one sighting, clickable one kept.
- `HOME`/`OPEN` leave no deed and do not set unchecked (they verify themselves), `WAIT`
  does not clear unchecked, ending unchecked = `not_verified/nothingChecked`.
- Reason codes upstream-camelCase: ok, policy, cancelled, deadline, captureLost,
  inputFailed, homeNotReached, appNotFound, appNotOpened, labelNotFound, labelAmbiguous,
  notSeen, noEffect, nothingChecked. `searchNotOpened`, `pointerNotConfirmed`,
  `targetMoved` cannot happen here. Parse failure: `blocked/invalid_plan` + error + line
  (upstream `phone.run` just failed the command; PhoneController still answers ok=false
  with the same "invalid plan: …" error, plus the report as payload).
- Budgets: load 2.5 s, SEE 6 s, launch 6 s, plan cap 110 s (120 s timeout − 10 s).

## Payloads

Coordinates: **display pixels**, origin top-left, everywhere. `coordinate_unit:
"display_pixels"` is in screen/health/image payloads. Screenshots: longest side 768
(upstream), quality 0.65 camera / 0.62 screen (both overridable, clamped 0.3–0.85),
`scale` = image px per display px, plus `image_width/height` beside `width/height`.

- `texts[]`: `text,x,y,w,h` always (centre + size); `clickable, editable, focused,
  selected, scrollable, description` only when true, `enabled:false` only when disabled,
  `checked` when checkable, `id` (short view id) when present. Empty editable fields are
  included with `text:""` (hint/description used when there is one). Password field
  content never collected — not even dots; hint/description only.
- Action result: fields + `texts, settled, foreground_package, keyboard_visible,
  width, height`, and `screen_changed` only when settled and a before-screen exists.
- `phone.screen`: `width,height,texts,settled,foreground_package,keyboard_visible`,
  `format/data_base64` if asked, `vm_image_path` when the upload worked
  (**`gadget-data/android-screen.jpg`** — A's Commands.java already names this path),
  `image_error` instead of failing the whole command when the screen is secure.
- `camera.capture`: `format, data_base64` + image fields.
- `phone.tap`: `tapped_x, tapped_y, tapped_how` (click|long_click|gesture), size.
  No `confirmed_pointer` — there is no pointer. Label search exact-then-partial, `index`,
  `double`, `long_press_ms` (100–2000), `wait_s` (0.1–5) as upstream.
- `phone.type`: `method` (set_text|paste), `committed` (read back, not sent), `cleared`,
  `length`, `tapped_x/y` when it tapped first, `pasteboard_changed`, `verify`, `stage` on
  failure, `enter_sent`. `method` values hid/keyboard_ext/clipboard_hop/romaji/paste are
  accepted, answered with `method_requested` and done the Android way; `convert/commit/
  refocus` ignored. Enter is skipped when insertion is unconfirmed (password field
  excepted: unreadable by design, `verify:"password_field_unreadable"`, committed=false).
- `phone.key`: `key` + action result. No key injection exists for accessibility services,
  so names map to tree actions: enter (ACTION_IME_ENTER, else newline in a multiline
  field, else a named refusal), backspace, delete, space, tab/shift+tab, esc, home, back,
  recents, notifications, quick_settings, ctrl/cmd+a/c/x/v, left/right/up/down,
  page_up/page_down, one character. `ctrl+space`/`cmd+space` refused with the reason.
  Unknown keys refused by name with the supported list. No power/lock key.
- `phone.swipe`: direction geometry upstream (0.68↔0.32, 0.8↔0.2), `speed` 1–40 →
  duration 3600/speed clamped 100–800 ms. Plan `SCROLL` prefers the largest scrollable
  node's scroll action, drag as fallback.
- `phone.open`: `opened` (real label), `package`. Exact → prefix → shortest containing;
  a tie is refused with candidates. Waits for that package in front, else ok=false
  appNotOpened with texts.
- `phone.home`: `outcome, reason` + action result; ok=false with the plan failure text if
  home was not reached. `phone.back`: + `keyboard_closed` when that is what it did.
- `phone.run`: `outcome, reason, failed_step, steps[], total` + final texts/settled;
  ok=false with upstream-style failure text when not verified.
- `device.health`: `ready` (service && armed), `armed, accessibility_connected,
  muse_connected, platform:"android", android_sdk, model, screen_width/height,
  coordinate_unit`, `foreground_package` only while armed. No hid/screen_sharing/
  calibrated/keyboard-bridge fields — they would be lies here.

## Safety

- Not armed → every command except `device.health` refused in PhoneController too (bridge
  refuses first; this covers relay/in-app callers). PlanExecutor likewise `blocked`.
- Stop: `Waits.sleep` polls armed every 50 ms, and armed is re-checked before every
  gesture, click, global action, launch, typing, paste and plan step. A gesture already
  dispatched (≤2 s long press) finishes; nothing new starts.
- No logging at all in phone/. Exceptions report the class name only, because a message
  from deep in the tree could carry screen text. Plan reports carry step numbers and
  reason codes only.
- Password text never read; typing into a password field replaces the value (the old one
  cannot be read to keep it) and cannot be verified. Clipboard paste fallback does leave
  the typed text on the clipboard — only used when SET_TEXT inserted nothing, and
  `pasteboard_changed:true` says so. Old clipboard is not restored (background reads are
  blocked on modern Android).
- Active window only: the keyboard's keys are not read, background windows are not read.

## Integration issues for the coordinator

1. **C's in-app plan test and click test will be refused when not armed.**
   `MainActivity` says "armed or not, because you pressed it" and calls
   `controller.handle("phone.run"/"phone.tap", …)`. B refuses unarmed on purpose and has
   no backdoor. Fix on C's side: require armed in the UI, or arm for the duration of the
   user-pressed test and restore after (with the notification state kept honest).
2. A's `phone.run` description says TYPE ASCII only — wrong for both upstream code and this.
3. Accessibility XML (C) already has canRetrieveWindowContent / canPerformGestures /
   canTakeScreenshot / flagRetrieveInteractiveWindows / flagReportViewIds, and the
   manifest has QUERY_ALL_PACKAGES — both required, both present. Event types do not
   matter to B (polling, not event-driven).
4. `phone.run` accepts an optional `timeout_ms`; default assumes the registered 120 s.
5. Commands block for seconds (plan up to ~110 s). Bridge/relay/UI must call off the main
   thread — C's tests already use a thread.

## Verified

- `javac -source 11 -target 11` (JDK 17, android-34 jar) over core/ + protocol/ +
  phone/ **as they actually are** (no stubs needed — A had landed), and then over the
  whole `app/src/main/java` including C's app/voice/ble: clean both times, one deprecation
  note (`Display.getRealMetrics`).
- 23/23 unit tests pass on the JVM via a /tmp JUnit stub + runner (no junit jar on this VM;
  test sources use only org.junit.Test/Assert, so CI's real JUnit4 should run them as-is).
  Parser: guide example, every verb, separators/fences/numbers, header/END, step count,
  ASCII verbs, alternatives/lengths, WAIT decimals, Unicode TYPE, round trips. Screen
  logic: folding, exact vs partial, sighting dedupe, change share, SEE with no deed /
  no-op click / new page / switch row / stroke / key / banner, tap region, fingerprints.

## Not verified / not implemented

- **Nothing has run on a device.** Unverified in particular: tree shape and bounds on
  Samsung One UI (settings rows, dialogs, WebView), whether `getRootInActiveWindow`
  returns permission/system dialogs, `getRealMetrics` vs node bounds with gesture
  navigation and display cutout, `ACTION_SET_TEXT` in WebView/Compose/custom editors,
  clipboard write from an accessibility service on Android 14+, `ACTION_IME_ENTER`
  coverage, scroll-action page size, screenshot rate limit and secure-screen error code,
  gesture reliability, settle timings, and every ScreenLogic threshold.
- Split screen / multi-window: active window only. Foldable/secondary display: default
  display only. Rotation mid-command: bounds and size are re-read per snapshot, but a
  plan baseline from before the rotation will read as a changed page.
- Canvas/game screens have no tree text: screenshot + coordinate tap is the route, and a
  plan will honestly report labelNotFound.
- `phone.type` into a field that is neither focused nor the only editable: refused, by
  design (tap it first). Text longer than the field's own limit: whatever the app does,
  read-back decides committed.
- No overlay, no stealth, no key-event injection, no power/lock, no notification-shade
  reading beyond opening it.


# C. UI/음성/BLE/빌드

# notes-C (UI/서비스/음성/BLE/빌드/문서)

읽은 원본: docs/DESIGN.md, docs/API-REFERENCE.md, RelayBridge.swift, VoiceIO/MuseVoice
(VoiceEndDetector), MuseBLEPeripheral.swift, MusePairing.swift(상수·프레이밍·호스트),
TalkController.swift, PilotSession.swift(릴레이 폴링·battery), SetupView(체크리스트),
ClickTestView, SECURITY.md, README.md, NOTICE. 텍스트만 읽음, 복사 없음, 아이콘 신규 벡터.

## 대응표 (상수·동작 일치)
- BLE: UUID 3개는 A의 PairingRecord.BleConstants 사용, 프레이밍 0xFE/3/160/8192는
  A의 BleFraming, 라우팅·상태 문자열·provision은 A의 PairingSession.handleMessage.
  C는 전송만: RX write+noResponse, TX read+notify+CCCD, 첫 central만, 끊기면 세션
  reset, TX 청크 50ms 간격, 평문 상태는 청킹 없이 raw(원본), auth_ok 후 1.2초 뒤 중지,
  자격증명 확인은 MuseBridge.verifyPairing, 토큰 mgst_·12자 이상 검사.
- 음성: 16kHz 모노 PCM16, 0.1초 블록, 평균절대값 700, 조용 1.2초, 최대 20초, 레벨 /6000.
- 릴레이: POST JSON, 리다이렉트 금지, 200·12,000바이트 미만, 연결 6초/읽기 9초,
  /phone/pair(48hex 코드, 64hex 토큰, 게이트웨이 키 20~2048 무공백), /phone/next
  1초 폴링+정지 시 armed=false 1회, /phone/result verified/not_verified/blocked,
  잔여 10초 이하 blocked, 플랜+고정 배터리 문장만, 화면 데이터 미전송.
- 디자인: DESIGN.md 색·반경(본체 #E4E4E1/#121212, 표시면 검정, 주황 #FF5B14,
  정지 #F03A2E, 램프 #31C66B, 키10/모듈14/표시면22, 외곽24·내부16, mono 소문자 라벨,
  체크리스트 번호+램프). 클릭 테스트 빨강 #B51F24/초록 #03AD40 근사 유지.

## 어댑터 상태: 없음 (해소)
처음엔 PairingSessionAdapter를 뒀으나 A 실물이 도착해 삭제하고 실API에 직접 연결:
new PairingSession(token), handleMessage(byte[])->List<byte[]>, takeProvisionedRecord(),
MuseBridge.verifyPairing(record), finishProvision(authOk,savedOk), reset(), nodeId 필드.
A+B+C 전수 컴파일 통과.

## 이탈·결정
- BLE 광고 이름 MG-and(6바이트). Android AdvertiseData는 커스텀 로컬 이름 불가 →
  페어링 동안 어댑터 이름 임시 변경 후 복원, 거부되면 UUID만 광고. UI·문서에 명시.
- FGS 타입 dataSync|microphone 선언(camera 없음, D절에서 확정), 런타임 권한 있는 것만
  동적 청구 (권한 없는 mic FGS는 Android가 거부). specialUse 기각 사유 코드 주석.
  Android 15 dataSync 하루 6시간 제한 문서 명시. START_NOT_STICKY(조용한 재개 없음),
  partial wake lock, 정지 시 AppState 먼저 해제.
- 릴레이: https만(localhost 예외 없음, 과제 결정), origin/헤더명은 빌드 설정 대신
  앱 설정 필드, 키는 AndroidKeyStore AES-GCM. 배터리 고정 문장은 Android 설정 플랜으로
  매핑(설정/배터리/배터리 사용량|절전 모드) — B 플랜 파서 라벨 규칙과 실기기 확인 필요.
- 플랜/클릭 시험은 PilotService.executeCommand 경유(D절; 처음엔 handle 직접 호출)라
  armed 무관 실행(사용자가 누른 시험, 화면에 명시). 릴레이는 armed일 때만 폴링·실행.
  relay outcome 추출: payload.outcome → 없으면 ok?not_verified:blocked.
- 음성 onReply: 조각/누적 둘 다 수용하는 병합 후 턴 종료 시 TTS(스트리밍 낭독 아님).
  A가 조각만이면 동작은 같고 시작만 늦음.
- 말하기는 대기 중이 아니면 서비스부터 시작(원본 "먼저 준비"). TalkController 취소 시
  voiceTurn 블록은 인터럽트 안 될 수 있어 cancelled 플래그로 낭독 차단.
- 한국어 기본 + 영어 기기 영어(Ui.s(ko,en) 인라인). 서비스/알림/타일/음성 상태 문구는
  한국어만(문자열 분리 안 함). 접근성 설명은 strings ko/en.
- R 참조 0. 알림/타일/바로가기 아이콘은 코드로 그림.
- QUERY_ALL_PACKAGES 포함(phone.open 이름 검색). B가 불필요하면 빼도 됨 — 코디네이터 확인.
- Gradle: AGP 8.5.2 + CI Gradle 8.7 고정(AGP 8.5 요구 8.7+), JDK17, wrapper jar 없음,
  릴리즈 디버그 서명. CI 경로 필터 android/** + android-v* 태그(태그 푸시에 paths가
  평가되는지는 GitHub 문서상 미평가로 알지만 실측 안 함 — 첫 태그에서 확인).
- build-local.sh: 매니페스트에 package=가 없어(AGP namespace) 사본에 주입해 링크.
  버전 1/0.1.0이 build.gradle과 스크립트 양쪽.

## 실측
- 스텁 C 단독 컴파일 OK → 이후 A+B+C 실물 전수 javac(Java11, android-34) exit 0, 98 classes.
- build-local.sh 실실행: 소스 29개, d8/aapt2 compile·link/zipalign/apksigner 통과,
  v3 서명 검증, 패키지 io.github.papilion.musedive 1/0.1.0, min30/target34, APK 129K.
  (첫 실행 exit 141은 head SIGPIPE — sed로 고침, 재실행은 안 함.)
- Gradle/CI는 미실행(이 VM에 Gradle 없음). YAML 파싱 OK, bash -n OK.

## 생략·미검증
생략(문서 명시): ESP32 AdvLink, 위젯/라이브 액티비티, 스크린샷 갤러리·기록 화면.
(QR 스캔·오버레이 버블·픽셀 아바타는 D절에서 구현돼 이 목록에서 빠졌다. 햅틱은 버블
길게 누르기만.)
미검증(실기기 필요): 공식 Muse 앱이 MG-and 광고/어댑터 개명 수용 여부, BLE MTU·notify
실거동, 음성 임계값 700의 Android 마이크 게인, 백그라운드 mic FGS, QS 타일에서
FGS 시작, 제조사 접근성·배터리 최적화, TTS ko-KR 데이터, SAF 가져오기, 릴레이 실서버.

---

# D. 실시간 통화 / QR / 버블 / 아바타, 그리고 통합

## 새 파일

- `protocol/RealtimeProtocol.java` (순수 JVM) + `voice/RealtimeCall.java`.
  와이어 형태·상수는 Muse Gadget SDK(meta/muse-gadget-sdk, Apache-2.0:
  linux voice_call.py, protocols/DEVICE.md, linux/README.md "Realtime voice",
  esp32 muse_voice_call_core.h)와 업스트림 admission probe 대조, 코드 신규.
  통화는 **별도 음성 전용 Noise 연결**이다: 제어 스트림을 열지 않고
  `link.register`를 보내지 않으므로 같은 기기 신원의 정상 가젯 연결을 대체할 수
  없다. Noise 업그레이드 쿼리에 `app_id=hatch-web`. 그 연결 위에
  `POST /voice/realtime?call_id=...` NDJSON 양방향(admission + capability offer,
  그다음 `input_audio_buffer.append`), 끊기는 같은 연결의 `POST /voice/end-call`.
  오디오 양방향 PCM16LE 모노 24kHz, 마이크 프레임 최대 960샘플(40ms), 수동 commit
  없음(턴 경계는 제공자). 반이중: 답 음성 재생 중·정착 꼬리(200ms)·서버 입력 홀드
  중 캡처는 재생하지 않고 버린다. 45초 유휴, 준비/정리 기한은 SDK 값, 전체 상한은
  CLI의 300초 대신 30분 안전 상한. 자막은 muse 누적, user는 서버가 보낼 때만.
  오디오·자막·토큰·서버 메시지 로그/저장 없음.
- **서버 admission 의존, 우회 불가.** 페어링된 기기가 실시간 음성 경로에 입장
  허가를 받아야 하고, 클라이언트가 넘을 수 없다. 404 등 거절은 재시도·다른 경로
  없이 상태 코드와 이유 코드, 그리고 음성 노트가 그대로 된다는 문구로 ERROR
  종료한다 (meta/muse-gadget-sdk#310). 기기 클래스/kind를 보내지 않는 이유,
  `screen` 필드를 보내지 않는 이유는 RealtimeProtocol 주석에 있다.
- `app/QrScanActivity.java`: Camera2 직접(TextureView 미리보기 + YUV ImageReader)
  + ZXing core 3.5.3. 계약은 RESULT_OK + `EXTRA_QR_TEXT`뿐이고 페어링 판정은
  호출자 몫이라 페어링 규칙 사본이 생기지 않는다. 카메라 권한은 이 화면에서만,
  일시정지 즉시 카메라 닫음, 프레임은 디코딩 중이면 버림, 저장·로그 없음,
  4프레임마다 반전도 시도. 세로 고정.
- `app/OverlayBubble.java`: 56dp, 글자·패널 없음, 탭/길게가 인터페이스 전부.
  끌면 놓은 자리 그대로(스냅 없음, 화면 안 클램프만) + 자리 기억, 설정 변경
  콜백으로 회전 시 재클램프(저장값은 안 덮음), 비포커스, `setTouchThrough`는
  표시 전용+흐리게. 권한 없으면 show()가 false (예외 없음).
- `phone/TouchIndicator.java`: 원격 탭/더블탭/길게/스와이프/스크롤 표시.
  접근성 서비스 단일 지점(tapPoint·tapEntry 성공·swipe·scroll)에서 메인
  스레드로 게시만 하고 명령 스레드는 안 기다린다. NOT_TOUCHABLE+NOT_FOCUSABLE,
  창 alpha 0.79(Android 12 비신뢰 터치 상한 아래), 접근성 트리 제외, 창 1개
  교체, 수명=제스처+300ms(최소 400·최대 2600), 스크린샷 전 clearNow가 큐에
  있는 표시까지 세대로 취소하고 떠 있으면 동기 제거+2프레임. 토글 기본 켜짐
  (체크리스트 06), 오버레이 권한 없으면 생략.
- `app/PixelAvatar.java` + `app/AvatarSprites.java`: 64×64 캐릭터 4종(버블 다이버·
  젤리·고래 잠수함·로보 다이버, 기본 로보 다이버, 설정 07에서 미리보기 선택·저장,
  메인+버블 즉시 반영, 런처 아이콘은 로보 다이버 벡터 고정), **오리지널**. 대기·듣기·
  말하기·작업은 스프라이트, 생각 중(생각 구름+점)·오류(X눈+물결 입+배지)는 캐릭터별
  얼굴 좌표 변형. 공식 Jollybot 자산은
  Apache-2.0 대상 외다 — 업스트림도 저장소에 두지 않고 빌드 때 SDK에서
  `esp32/avatar/muse_pixel.c`를 받아 오며, THIRD_PARTY_NOTICES.md가 그 파일을
  SDK README 조건으로 분류한다. 같은 팔레트·표시 규칙(보간 없음, 화면에 있을 때만
  25fps, 동작 줄이기면 정지 프레임), 원본 그림 코드는 읽지 않음. 무드+시간의
  순수 함수라 프레임 선택이 단위 테스트된다.

## 통합 결정 (PilotService / MainActivity)

- **서비스가 음성과 버블을 소유한다.** RealtimeCall·TalkController(활동에서
  이관)·OverlayBubble이 PilotService 정적 객체이고, 활동은 스냅샷(통화 상세·
  자막, 노트 상태·들은 말·답)을 그리는 "뭔가 바뀌었다" Runnable 하나만 등록한다.
  이유: 통화는 활동이 사라져도 살아야 하고, 버블은 활동 없이 통화를 시작해야 하며,
  정지(알림/타일/버블 길게/앱)는 한곳에서 통화 종료+노트 취소+버블 내리기를 해야
  한다. 이관 전에는 알림 정지가 녹음 중인 노트를 못 멈췄다.
- **명령 단일 관문 `PilotService.executeCommand`.** Muse 연결
  (bridge.setCommandHandler), 릴레이 플랜, 앱 내 플랜/클릭 시험이 전부 여기를
  지난다. 실행 중 카운터>0이면 아바타 WORKING + 버블 터치 통과, finally에서
  반드시 복원 (터치 통과 버블은 탭으로 되돌릴 수 없으므로 finally가 보장이다).
  `device.health`는 예외: 아무것도 안 건드리고 비무장에도 답하는데 상태 질문에
  WORKING을 번쩍이면 거짓이다. 한계: 터치 통과는 메인 스레드 게시라 명령 시작
  직후 짧은 틈이 있을 수 있다 (명령 스레드를 메인에 묶으면 교착 위험이 더 크다).
- 무드 중재: WORKING > 라이브 통화(CONNECTING=THINKING, IN_CALL=LISTENING,
  SPEAKING) > 음성 노트 Phase > 통화 ERROR > IDLE. 거절된 통화의 ERROR가 그 뒤
  시작한 노트를 오류로 칠하지 않게 노트보다 뒤에 뒀다.
- 마이크 하나: 통화와 노트는 동시 실행을 서로 이유를 말하고 거부한다. 거절
  문구는 서비스 스냅샷에 넣어 모든 표면이 같은 말을 한다.
- **FGS 마이크 재청구.** RECORD_AUDIO 전에 시작된 서비스는 dataSync만 청구한
  상태라, 다른 앱이 앞일 때 마이크를 열면 침묵을 받을 수 있다. 통화/노트 시작 시
  현재 권한 마스크로 startForeground를 다시 부르고, 거부되면 삼킨다 — 그때는
  통화/노트가 마이크에서 자기 문구로 정직하게 실패한다. 실기기에서 백그라운드
  재청구가 받아들여지는지는 미검증.
- 버블 설정: SharedPreferences, 기본 켬. 권한 없으면 show()가 false라 기본 켬의
  비용이 없고, 대기 중에만 표시된다. 탭=통화 토글, 길게=정지. 마이크 권한이
  없거나 미페어링이면 서비스가 권한을 물을 수 없으므로 EXTRA_CALL로 앱을 열어
  기존 권한/페어링 흐름을 탄다.
- 통화/노트 시작은 대기 중이 아니면 먼저 준비한다(원본 거동 유지) — 즉 통화를
  시작하면 폰이 무장된다. ANDROID.md에 명시했다.
- 정지는 call.end()를 기다리지 않는다. end-call은 통화 스레드가 시도하고,
  무장 해제가 네트워크 왕복을 기다리면 안 된다. 브리지 disconnect는 음성 전용
  연결을 끝내지 못하므로 end()가 따로 필요하다.
- QR 결과는 importPairingJson으로만 가고, 실패 문구는 이유를 붙이되 QR 내용을
  되비추지 않는다(토큰). 파일 가져오기 오류도 같은 pairingNote로 모았다
  (전에는 BLE 라벨에 썼다).
- 시스템 설정(접근성/오버레이)을 열고 돌아오면 홈을 한 번 다시 그린다
  (refreshOnResume). 체크리스트가 "묻은 것"이 아니라 "허용된 것"을 보여 주게.
  스크롤 위치는 잃는다.
- 낡은 문구 정리: Ui 아바타 미이식, TalkController 버블 드롭, MainActivity
  QR/무의존성, PilotService·README·노트의 camera FGS, README의 ChaCha20-Poly1305
  (실제 Noise는 AESGCM — Crypto.java 대조로 정정). Ui.display()는 아바타+상태
  표시면으로 대체돼 삭제.

## 실측 / 미검증

- 위 "실측" 절이 통합 후 숫자다 (소스 34, APK 417K, 진짜 JUnit 58/58).
  Gradle/CI는 여전히 미실행 — ZXing 의존성이 생긴 뒤 CI 첫 실행이 그 확인이다.
- 실기기·실서버 미검증 목록도 위 절에 있다. 특히 통화는 서버 입장 여부부터
  모른다. 404가 나면 그건 버그 보고가 아니라 현재 서버 상태의 정직한 표시다.
