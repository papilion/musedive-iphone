# Muse 페어링 헬퍼 (Windows)

이 PC가 블루투스 LE GATT 서버로 광고하고, 공식 Muse 앱이 있는 폰이 커뮤니티
기기로 골라 주면 자격증명을 받아 **서버에서 검증한 뒤** 페어링 JSON 파일을
씁니다. 그 파일을 MuseDive Android 앱에 가져옵니다. 폰 한 대와 Windows
노트북만으로 되는 길입니다 — 두 번째 폰도, Mac도 필요 없습니다.

**아직 실기기에서 끝까지 확인된 적이 없습니다.** 컴파일과 코어 테스트,
Android판과의 프로토콜 대조까지가 현재 상태입니다. 특히 아래 "이름 제약"이
실제로 목록 표시를 막는지는 실기기가 답해야 합니다.

## 이름 제약 (먼저 읽으세요)

Windows는 앱이 BLE 광고 로컬 이름을 바꾸는 것을 허용하지 않습니다.
`GattServiceProviderAdvertisingParameters`에는 `IsConnectable`과
`IsDiscoverable`뿐이고, 둘 다 켜면 광고에 **서비스 UUID와 PC의 친숙한 이름**이
실립니다. Mac판의 `MG-mac`, Android판의 `MG-and` 같은 이름을 만들 방법이
없습니다.

원본 프로젝트가 확인한 것은 Muse 앱이 **서비스 UUID를 요구한다**는 것까지입니다.
MG- 이름 없이도 목록에 뜨는지는 미검증입니다. 헬퍼는 실행할 때 현재 PC 이름을
화면에 보여 주니, 목록에서 그 이름으로 찾으세요. 안 뜨면 문제 해결 표의 폴백을
보세요.

## 필요한 것

| 필요한 것 | 왜 |
|---|---|
| Windows 10 1709 이상 (Windows 11 권장) | GATT 서버 API는 1703(15063)부터, 주변기기 역할 광고는 1709부터 하드웨어가 받쳐 줘야 합니다. 빌드 대상은 19041(2004)입니다 |
| BLE 주변기기 역할을 지원하는 어댑터·드라이버 | 헬퍼가 시작할 때 `IsPeripheralRoleSupported`를 확인하고, 안 되면 이유와 함께 멈춥니다. 오래된 드라이버가 흔한 원인입니다 |
| 블루투스 켬, 비행기 모드 끔 | 라디오 상태도 시작할 때 확인합니다 |
| Muse 계정과 [SDK 토큰](https://gadgets.muse.ai/settings/sdk-tokens) (`mgst_…`) | 실행 중에 가려진 입력으로만 받습니다. 파일·로그·명령행에 남기지 않습니다 |
| Muse 앱이 있는 폰 | 커뮤니티 기기를 허용하고 이 PC를 고르는 쪽입니다. MuseDive를 넣을 폰과 같은 폰이어도 됩니다 |
| 인터넷 | 받은 자격증명을 `/fetch_vms`로 검증합니다. 검증이 안 되면 파일을 쓰지 않습니다 |

패키지(MSIX) 없는 일반 콘솔 exe입니다. 블루투스 capability 선언은 패키지
앱용이라 여기서는 해당이 없고, 데스크톱 앱의 WinRT 블루투스 접근으로 동작하는
것이 전제입니다 — 이 전제도 실기기 미검증 항목입니다. 관리자 권한은 필요
없습니다.

## 실행

릴리즈의 `muse-pair.exe`를 받아 SHA256을 확인하고 실행하세요. **서명되지
않았습니다** — 저장소에 코드 서명 인증서가 없어 SmartScreen이 경고합니다.
옆의 `.sha256` 파일이 확인 수단입니다. .NET 설치는 필요 없습니다
(self-contained 단일 파일).

```
muse-pair.exe [--out <경로>] [--timeout-minutes <분>]
```

기본 출력은 실행 폴더의 `muse-pairing.json`, 기본 타임아웃은 10분입니다.
파일이 이미 있으면 광고 전에 덮어쓸지 묻고, 아니라고 하면 날짜가 붙은 새
파일에 씁니다.

단계:

1. SDK 토큰(`mgst_…`)을 붙여넣습니다. 화면에 표시되지 않습니다.
2. 헬퍼가 어댑터·주변기기 역할·라디오를 확인하고 광고를 시작합니다.
   화면에 이 PC 이름이 나옵니다.
3. 폰의 Muse 앱에서 커뮤니티 기기를 허용하고, 목록에서 이 PC를 고른 뒤
   "Use current connection"을 누릅니다.
4. 헬퍼가 자격증명을 받아 `/fetch_vms`로 검증하고(200 + `vm_list`),
   통과하면 JSON을 쓰고 폰에 완료를 알린 뒤 끝납니다.
5. JSON을 폰으로 옮겨 MuseDive → **페어링 열기 → 파일에서 가져오기**
   (또는 JSON 붙여넣기). **그다음 사본을 전부 지우세요.**

QR은 만들지 않습니다. 패키지 0개가 원칙인데 QR 인코더를 자체 구현하는 것은
이 도구가 질 위험이 아닙니다. 파일이나 붙여넣기로 충분합니다.

## 보안

- **페어링 JSON에는 살아 있는 토큰이 그대로 들어 있습니다.** 가진 사람은
  누구나 이 기기로 행세할 수 있습니다. 폰에 가져온 뒤에는 PC의 파일,
  옮기는 데 쓴 메일·메신저·클라우드 사본까지 전부 지우세요.
- SDK 토큰은 가려진 입력으로만 받고 어디에도 저장·기록하지 않습니다.
  명령행 인자로 주지 마세요 (받는 인자 자체가 없습니다).
- 검증에 실패하면 파일을 쓰지 않습니다. 오류는 HTTP 상태만이 아니라
  서버가 준 이유 코드/메시지까지 보여 줍니다. 토큰은 오류에도 적지 않습니다.
- 광고 중에는 근처 누구나 이 PC의 서비스 UUID와 이름을 볼 수 있고, 첫 번째로
  붙은 폰 하나만 받습니다. 사람이 많은 곳보다는 집에서, 끝나면 바로
  종료되는 상태로 쓰세요. 타임아웃이 지나면 스스로 멈춥니다.
- 프로토콜 자체(암호 핸드셰이크, 호스트 허용 목록, 평문 거부)는
  `src/MusePair.Core`에 있고 Android판과 같은 계약입니다.

## 직접 빌드

.NET 8 SDK가 있는 Windows에서:

```
dotnet run --project tests/MusePair.Core.Tests -c Release
dotnet publish src/MusePair/MusePair.csproj -c Release -r win-x64 ^
  --self-contained true -p:PublishSingleFile=true ^
  -p:IncludeNativeLibrariesForSelfExtract=true -o publish
```

NuGet 패키지는 0개입니다. WinRT 프로젝션은
`net8.0-windows10.0.19041.0` 대상 프레임워크가 가져옵니다. CI
(`.github/workflows/windows-pair.yml`)가 코어 테스트와 같은 publish를
`windows-latest`에서 돌립니다.

## 구조

| 경로 | 맡은 일 |
|---|---|
| `src/MusePair.Core/` | 프로토콜: 상수, 프레이밍, 페어링 상태기계, 레코드, 호스트 허용 목록. 플랫폼 무관 |
| `src/MusePair/Program.cs` | 콘솔 UI, 가려진 토큰 입력, 어댑터 확인 |
| `src/MusePair/BleServer.cs` | WinRT GATT 서버 전송 (RX write/writeWithoutResponse, TX read/notify, 50ms 청크 간격) |
| `src/MusePair/PairingVerifier.cs` | `/fetch_vms` 검증, 이유 코드까지 |
| `tests/MusePair.Core.Tests/` | 코어 콘솔 테스트 러너 |

## 문제 해결

| 어디서 막히나 | 확인할 것 |
|---|---|
| `IsPeripheralRoleSupported = false` | 어댑터/드라이버가 주변기기 역할을 못 합니다. 블루투스 드라이버를 최신으로, 그래도 안 되면 두 번째 폰 길(ANDROID.md 길 3)이나 Mac 헬퍼로 |
| `Radio.State`가 On이 아님 | 설정 → Bluetooth 및 장치에서 켜기, 비행기 모드 끄기 |
| 광고 중단 (`Aborted`) | 블루투스가 꺼졌거나 다른 앱이 같은 서비스를 광고 중입니다. 헬퍼를 두 개 띄우지 않았는지 확인 |
| **Muse 앱 목록에 이 PC가 안 뜸** | 먼저: 커뮤니티 기기 허용 확인, 양쪽 블루투스 껐다 켜기, 폰 설정 → 블루투스에서 이 PC의 옛 등록 지우기, PC를 폰 가까이. 그래도 안 되면 이름 문제일 수 있습니다 — 아래 폴백 |
| 폴백 1: PC 이름 임시 변경 | 설정 → 시스템 → 정보 → 이 PC 이름 바꾸기에서 `MG-win`으로 바꾸고 **재시작**(이름 변경은 재시작이 필요할 수 있습니다)한 뒤 다시 시도. 페어링이 끝나면 원래 이름으로 되돌리세요. 회사 도메인/관리 PC라면 이름 변경이 막혀 있거나 정책에 걸릴 수 있으니 그 PC에서는 하지 마세요 |
| 폴백 2: 두 번째 폰 | Muse 앱이 있는 다른 폰으로 Android 앱 자체의 블루투스 페어링(ANDROID.md 길 3). 이쪽은 `MG-and` 이름을 광고합니다 |
| 폴백 3: Mac 헬퍼 | 원본 `Scripts/muse-pair.swift`가 `MG-mac`으로 광고합니다 |
| 붙자마자 끊김 | 폰 설정에서 이 PC의 옛 블루투스 등록을 지우고 양쪽 블루투스를 껐다 켠 뒤 다시. 헬퍼는 끊기면 세션을 리셋하고 계속 광고합니다 |
| 검증 실패 (HTTP 상태+이유 표시) | 화면의 이유 코드가 근거입니다. 401류면 토큰/계정 문제, 요청 자체 실패면 PC 인터넷·프록시·방화벽을 보세요. 광고는 계속되니 폰에서 다시 시도할 수 있습니다 |
| SmartScreen 경고 | 서명 없는 exe라서 그렇습니다. `.sha256`과 대조한 뒤에만 실행하세요 |
| 타임아웃 | 기본 10분입니다. `--timeout-minutes`로 늘리거나 다시 실행하세요 |
