# MuseDive Windows v0.1.14

이 Windows PC를 Muse 가젯으로 만들어, Muse가 화면을 읽고 마우스·키보드로
조작할 수 있게 하는 앱입니다. Android판 MuseDive와 같은 명령 12개
(`phone.screen`, `phone.tap`, `phone.type`, `phone.key`, `phone.swipe`,
`phone.open`, `phone.home`, `phone.back`, `phone.run`, `camera.capture`,
`device.health`, `device.guide`)와 같은 ADVPILOT 플랜 문법을 씁니다.

**아직 실기기(실제 Windows PC)에서 끝까지 확인된 적이 없습니다.** 코어
테스트 28개(프로토콜 벡터·플랜 파서·정책·실행기)와 win-x64 단일 exe
크로스 빌드까지가 현재 상태입니다. 아래 "미검증"을 먼저 읽으세요.

## 원칙 (스텔스 없음)

- 실행하면 **트레이 아이콘이 항상** 보입니다. 회색=정지, 초록=동작 중.
- **기본은 정지 상태**입니다. 매 실행마다 사용자가 "시작"을 눌러야 Muse
  명령을 받습니다. 정지하면 진행 중 플랜도 취소됩니다.
- 원격 클릭마다 화면에 **주황색 링**이 잠깐 표시됩니다.
- MuseDive 자기 창은 원격 조작이 **항상 차단**됩니다(토글을 원격으로
  건드릴 수 없습니다).
- **금융/인증 창 차단이 기본 켜짐**입니다. 은행·카드·증권·결제·인증
  제목/프로세스의 창은 화면 읽기도 클릭·타이핑도 거부합니다
  (`app_policy_blocked`). 앱에서 끌 수 있고, 추가 차단 키워드도 넣을 수
  있습니다. 키워드 방식이라 완전하지 않습니다.
- **OCR 폴백**: UIA 텍스트가 비거나 부족한 자체 그리기 창(Notepad++
  Scintilla 등)은 Windows.Media.Ocr(ko-KR)로 본문을 읽어 `source:"ocr"`
  행으로 병합합니다. UIA가 풍부한 창에서는 실행되지 않고, 금융/인증
  차단 창에는 OCR도 적용되지 않습니다. ko-KR OCR 언어팩이 없으면
  `ocr_status`에 이유를 남기고 UIA 읽기로 degrade합니다.
- 플랜의 TAP이 결제/삭제/전송 라벨이면 `confirmRequired`로 멈춥니다.
  사용자 확인 후 단일 `phone.tap`으로만 실행됩니다.

## 설치

1. `musedive-windows-v0.1.0.exe`를 받고 옆의 `.sha256`과 대조합니다.
   **서명되지 않았습니다** — SmartScreen이 경고합니다. 해시가 맞을 때만
   "추가 정보 → 실행"을 누르세요.
2. .NET 설치는 필요 없습니다(self-contained 단일 파일, 약 78MB).
   Windows 10 2004(19041) 이상, x64.
3. 관리자 권한은 필요 없습니다. 단, 관리자 권한으로 실행 중인 창은
   Windows 정책상 조작할 수 없습니다(UIPI).

## 페어링 (둘 중 하나)

### A. 페어링 JSON 가져오기

이미 페어링된 기기에서 내보낸 JSON이 있으면 앱의
**"페어링 JSON 파일 가져오기"** 또는 붙여넣기로 가져옵니다.
가져온 뒤에는 **원본 JSON 사본을 전부 지우세요.** 저장본은
`%LOCALAPPDATA%\MuseDiveWindows\pairing.dpapi`에 DPAPI(현재 사용자)로
암호화돼 들어갑니다.

### B. 블루투스 페어링 (이 PC가 광고)

1. 앱에서 **"블루투스 페어링"**을 누르고 SDK 토큰(`mgst_…`,
   gadgets.muse.ai/settings/sdk-tokens)을 붙여넣습니다. 토큰은 저장하지
   않습니다.
2. 폰의 Muse 앱에서 커뮤니티 기기를 허용하고, 목록에서 **이 PC 이름**을
   골라 "Use current connection"을 누릅니다.
3. 자격증명을 받아 서버(`/fetch_vms`)에서 검증한 뒤 DPAPI로 저장합니다.
   검증 실패 시 저장하지 않고 이유 코드까지 보여 줍니다.

Windows는 BLE 광고 이름을 바꿀 수 없어 PC의 친숙한 이름이 광고됩니다.
목록에 안 뜨면 양쪽 블루투스 껐다 켜기, 폰 설정에서 이 PC의 옛 등록
지우기를 먼저 해 보세요. 어댑터가 주변기기 역할을 못 하면
(`IsPeripheralRoleSupported = false`) 이유와 함께 멈춥니다.

## 사용

1. 페어링이 끝나면 Muse에 자동 연결됩니다(연결 ≠ 조작 허용).
2. **"시작"**을 누르면 그때부터 Muse 명령을 받습니다. 트레이 메뉴에서도
   전환할 수 있습니다.
3. 창을 닫으면 트레이로 숨습니다(아이콘은 계속 보입니다). 완전히 끄려면
   트레이 메뉴의 "종료".

Muse 쪽에서는 폰 가젯과 똑같이 씁니다. 알려진 단계가 2개 이상이면
`phone.run` 플랜 하나로 보내는 것이 규칙이고, 결과에는 최종 화면
brief와 단계별 ms가 함께 돌아옵니다.

```
ADVPILOT 1; OPEN 메모장 | Notepad; TAP 파일 | File; SEE 저장 | Save; END
```

Windows 의미: `HOME`=바탕화면 보기(Win+D), `BACK`=Alt+Left,
`OPEN`=실행 중 창 활성화 또는 시작 메뉴 앱 실행, `TAP`=정확한 라벨 클릭
(아래쪽에 있으면 스크롤해서 찾음), `SCROLL UNTIL`=라벨이 보일 때까지
휠 스크롤, `HOVER`=라벨 위로 커서를 활공시켜 머무름(클릭 없음, 호버
메뉴가 열린 채 유지), `SLIDE 0..1 [NEAR 라벨]`=이미지에서 슬라이더
트랙·핸들을 찾아 그 비율 지점(1=오른쪽 끝, 예: 재생 속도 1.5배속)으로
핸들을 드래그하고 핸들 위치를 재탐지해 검증. 단일 명령으로는
`phone.tap hover=true`, `phone.swipe slider=true fraction=1 near_label=재생 속도
expect_label=1.5x` 형태입니다. 슬라이더를 못 찾거나 비슷한 후보가 둘이면
아무것도 누르지 않고 멈춥니다(영상 화면을 추정 클릭하면 일시정지되므로).
누르기 직전 새 프레임으로 핸들 위치를 다시 확인하고, 드래그 후 핸들
재탐지 또는 기대 라벨로 검증합니다.

## 속도 설계

- **동작 묶음 1회 호출**: 플랜 전체가 PC에서 실행되고 한 번만 반환됩니다.
  단일 명령도 결과에 화면 brief·창 목록·`elapsed_ms`·단계별
  `timings`(settle/capture/action ms)를 동봉해 재확인 왕복을 없앴습니다.
- **UIA 캐시 읽기**: `CacheRequest`로 속성·패턴을 한 번에 가져옵니다
  (요소마다 크로스프로세스 호출 없음).
- **이벤트 기반 대기**: 고정 지연/폴링 대신 WinEvent(전경 전환·포커스·
  이름/값 변경) 조용 구간을 기다립니다. 로딩 화면을 과하게 기다리지
  않도록 상한이 있습니다.

## 구조

| 경로 | 맡은 일 |
|---|---|
| `src/MuseDive.Core/Pairing/` | BLE 페어링 v5 코어 (기존 muse-pair-windows 코어 재사용) |
| `src/MuseDive.Core/Noise/` | Noise XX(AES-GCM) + protobuf 프레임 + 제어 프레이밍 |
| `src/MuseDive.Core/Bridge/` | 명령 12개·가이드, Muse VM 연결(link.register/invoke) |
| `src/MuseDive.Core/Desktop/` | 플랜 파서·실행기, 창 정책, brief 필터, 명령 디스패치 |
| `src/MuseDive.Windows/` | 트레이 앱, UIA/SendInput, DPAPI 저장, BLE GATT 서버, 클릭 오버레이 |
| `tests/MuseDive.Core.Tests/` | 코어 콘솔 테스트 28개 (NuGet 0개) |

NuGet 패키지는 0개입니다. WinRT 프로젝션은
`net8.0-windows10.0.19041.0` 대상 프레임워크가 가져옵니다.

## 직접 빌드

.NET 8 SDK가 있는 Windows에서:

```
powershell -ExecutionPolicy Bypass -File .\build.ps1
```

또는 수동으로:

```
dotnet run --project tests/MuseDive.Core.Tests -c Release
dotnet publish src/MuseDive.Windows -c Release -r win-x64 --self-contained true -p:PublishSingleFile=true -p:IncludeNativeLibrariesForSelfExtract=true -p:EnableCompressionInSingleFile=true -o publish
```

CI(`.github/workflows/windows-dive.yml`)가 같은 테스트+publish를
`windows-latest`에서 돌립니다. Linux에서도 `EnableWindowsTargeting`으로
크로스 빌드/게시됩니다(v0.1.0 exe는 그렇게 만들었습니다).

## 미검증 (실기기에서 확인할 것)

- 실제 Windows에서 실행·트레이·시작/정지, SmartScreen 동작.
- UIA 텍스트 품질: 앱마다 다릅니다. Chrome/Electron은 접근성 트리가
  늦게 열리거나 비어 있을 수 있고, 게임·캔버스 앱은 텍스트가 거의
  없습니다. 그때는 스크린샷+좌표로 갑니다.
- SendInput 클릭/타이핑이 실제 앱들에 닿는지, 한글 유니코드 입력,
  멀티모니터 음수 좌표, DPI 배율별 좌표.
- BLE 광고가 폰 Muse 앱 목록에 뜨는지(이름 제약), 페어링 완주.
- Muse VM 실연결(link.register 수락, 명령 왕복, 스크린샷 업로드).
- 금융/인증 키워드 차단의 오탐/미탐 범위.
- exe 크기(약 78MB, WinForms+WPF 런타임 포함) 축소 여부.
