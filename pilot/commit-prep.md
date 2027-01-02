# 커밋 준비 — MD-2026-001 (승인 후 실행, 아직 커밋/푸시 안 함)

대상: `papilion-ui/musedive-iphone`, 브랜치 `android-port`
(기준 헤드 d1811db, 로컬 트리 `~/workspace/musedive-phone/repo/`는 git 체크아웃이 아님)
papilion 동기화는 메인 판정 후 별도.

## 포함할 파일 (로컬 변경 인벤토리, 2026-12-24 이후 수정 기준)

- `.github/workflows/android.yml` — 시범 라인 게이트 보완 (버전 일치,
  서명 지문 출력/릴리스 게이트, 발주 ID 릴리스 노트, 선택적 Secret 서명)
- `android/app/build.gradle`, `android/build-local.sh` — 0.3.22/322
- `android/app/src/main/java/io/github/papilion/musedive/app/` —
  MainActivity, OverlayBubble, PilotService, TapIndicator, VoiceBadge
- `.../phone/` — MuseDiveAccessibilityService, PhoneController, PilotPlan,
  PlanExecutor, ScreenLogic
- `.../protocol/` — Commands, MuseBridge
- `.../voice/` — RealtimeCall, TalkController, VoiceRecorder
- `android/app/src/main/res/xml/accessibility_service_config.xml`
- 테스트: ProtocolTests, VoiceBadgeTests, PhoneControllerTests,
  PlanExecutorTests, PlanParserTests, ScreenLogicTests, ProtocolVectorTests

주의: 타임스탬프 기준 인벤토리라, 실제 커밋 전에는 android-port 헤드와
파일 단위 diff로 최종 확정해야 한다 (신규 파일 누락 가능).

## 제외 (절대 커밋 금지)

- `android/debug.keystore` (서명 키), `*.apk`, `*.idsig`, `android/build/`,
  `android/.deps/` — .gitignore에 이미 포함됨을 확인함

## 승인 후 실행 순서

1. android-port 헤드와 diff 확정 → 커밋 (메시지에 발주 ID MD-2026-001)
2. 푸시 → PR 생성 → **여기서 멈춤** (머지·릴리스는 별도 승인)
3. PR Actions: 단위 테스트, 버전 일치, APK SHA256, 서명 지문 경고 확인
4. 릴리스 결정: Secret `ANDROID_DEBUG_KEYSTORE_B64` 등록 시 CI 릴리스 가능.
   미등록 시 릴리스 게이트가 실패하는 것이 정상이며, 설치 정본은 로컬
   고정 키 빌드(patch20.apk)를 집PC 스크립트로 설치하는 경로.

## PR 초안

제목: `android: v0.3.22 — WAIT_UNTIL, ancestor click, pilot-line CI gates (MD-2026-001)`

본문 요지: v0.3.2 이후 누적 변경(탭 인디케이터, 속도, SEE 오판 방지,
음성 지연, WAIT_UNTIL/device.wait_for, 조상 ACTION_CLICK 우선·무변화
재시도) + android.yml 게이트(버전 일치, 서명 지문, 발주 ID 릴리스 노트).
단위 테스트 87개. 실기: S23+ 설치·조상 클릭 확인, 나머지 실측 항목은
체크리스트로 분리 표기. 서명 키는 포함하지 않음.
