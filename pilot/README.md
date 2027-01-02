# MuseDive 시범 라인 (pilot line)

발주 → 제작 → 검수 → 빌드 → 게시 → 실측 → 보고 한 바퀴를, 사람이 파일을
옮기지 않고 돌리는 이음매. 정확도 최우선: 검증 증거(테스트·Actions·해시·
dumpsys·실측) 없이 완료로 치지 않는다.

## 단계 상태기계

```
ORDERED → BUILDING → REVIEW → CI_BUILD → RELEASE_GATE → RELEASED
        → INSTALLING → MEASURING → REPORTED → DONE
어느 단계에서든 → BLOCKED (사유·다음 조치 필수 기록)
```

| 단계 | 담당 | 완료 증거 (장부에 링크/값 기록) |
|---|---|---|
| ORDERED | 발주자(파피/사용자) | 발주 ID, 목표, 금지선 |
| BUILDING | 파피5 | 변경 파일 목록, 로컬 테스트 수/결과 |
| REVIEW | 파피8 보조 검수, 파피10 외부 채점 | 검수 결과 링크 (자기평가 금지) |
| CI_BUILD | GitHub Actions (android.yml) | Actions run URL, APK SHA256, 서명 지문 |
| RELEASE_GATE | **사용자 승인** | 승인 기록. 승인 전 푸시·PR·릴리스 금지 |
| RELEASED | 파피5 | Release 태그/URL, 자산 SHA256, 릴리스 노트 발주 ID |
| INSTALLING | 집PC 스크립트 | dumpsys 버전 전/후, 서명 지문 일치, 보안폴더 잔여 확인 |
| MEASURING | 실측자 | measurements/*.jsonl 기록 (성공률·수치) |
| REPORTED | 파피5 | 보고 링크. 미검증 항목 분리 표기 |

## 승인 게이트 (승인 전 금지)

- 공개·돈·권한·삭제·발신, 푸시·PR·릴리스, Play 계정/게시
- 서명 키 교체·노출·커밋, 앱 삭제 재설치, 재페어링
- 생체인증이 필요하면 그 자리에서 멈추고 보고

## 멈춤 감지 메커니즘 (실제 동작)

`ledger/ledger.py check`가 단계 진입 시각(같은 단계 연속 이벤트의 첫 ts)부터
단계별 제한을 재고, 초과하면 깨울 대상과 회차를 출력한다. 깨움은
`ledger.py wake <발주> <actor>`로 기록해야 계수되며, 상한을 넘기면
`ESCALATE` 이벤트를 남기고 멈춘다. 누가 누구를 깨우는지는 표가 정본이다.

| 단계 | 제한 | 깨움 대상 | 재깨움 상한 | 상한 후 |
|---|---|---|---|---|
| ORDERED/CI_BUILD/RELEASED/INSTALLING/BLOCKED | 24h | 담당(파피5/집PC 실행자/next 담당) | 3 | 메인 파피 (BLOCKED는 사용자까지) |
| BUILDING/MEASURING | 72h | 파피5/실측자 | 3 | 메인 파피 |
| REVIEW/REPORTED | 48h | 파피8·파피10/파피 | 3 | 메인 파피/사용자 |
| RELEASE_GATE | 72h | 사용자(메인 경유) | **2** | 대기 고정, 재촉 중단 |

점검 주체: 메인 파피가 세션 시작·발주 상태 질의 시 `check`를 실행한다.
자동 스케줄러는 아직 없다(미구현). BLOCKED인데 next가 비면 즉시 드러난다.

## 승인 게이트 결합

승인은 발주 ID + 커밋 해시 + APK SHA256 세 값에 결합해 기록한다:
`ledger.py approve <발주> <actor> --commit <SHA> --apk-sha256 <SHA>`.
푸시·릴리스 직전 `verify-approval`로 대조하고, 커밋이나 APK가 바뀌었으면
승인은 자동 만료(`approval_expired` 기록)되어 재승인 없이는 진행 금지다.
커밋 전 단계에서는 승인 자체를 기록할 수 없다(대상 미확정).

## 수동 개입 계수와 회수 중단

집PC adb가 단일 경로다. 절전·네트워크·무선디버깅 페어링 실패로
connect 3회 재시도가 모두 실패하거나 상태가 `device`가 아니면 설치
스크립트가 `install_abort`를 기록하고 종료 코드 2로 멈춘다. 우회
(앱 삭제·재페어링·임의 경로 설치)는 금지이고, 원인 해소 후 같은 명령을
재실행한다. 생체인증 프롬프트 구간은 자동화가 멈추고 사용자가 인증하는
인계 구간으로, 수동 개입 1회로 센다. 모든 수동 개입은
`ledger.py manual <발주> <type> <분> "<메모>"`로 기록한다
(type: adb-failure/pc-sleep/network/pairing/biometric-handoff/file-transfer/other).

## 시범 성공 기준 (숫자, `ledger.py score <발주>`)

총 소요 ≤7일, 수동 개입 ≤3회·합계 ≤30분, 재깨움 ≤6회, 실측 통과율
100%(오판 1회 = 실패), 설치 전 SHA256·서명 대조 기록 존재, 롤백 APK
보관 기록 존재. 데이터가 없으면 UNKNOWN이며 통과로 치지 않는다.

## 배지·뒤집기·증거 묶음

- 상태 배지: `ledger.py badge <발주> <단계> <결과> <근거커밋> "<증거>"`
  — 마지막 검증일과 근거 커밋이 함께 남는다.
- 검수 반려 뒤집기: `ledger.py override <발주> <actor> "<사유>"` — 사유 없이는 거부.
- 증거 묶음: `ledger.py evidence <발주> <라벨> <링크>`가 발주별
  해시체인 파일(`ledger/evidence/<발주>.jsonl`)에 누적되고,
  `evidence-verify`가 변조를 드러낸다. 테스트 red→green 로그, blob SHA,
  실화면 링크를 여기에 묶는다.

## 서명 원칙 (중요)

- 폰에 설치된 앱 서명 인증서 SHA-256:
  `9c2201a4d05f571c839aaed18ab36aa9ef08dd93eceffe61720be992461e49ff`
  (공개 인증서 지문. 비밀 아님. 키스토어 자체는 커밋·출력 금지)
- GitHub Actions 러너는 기본 debug 키를 새로 만들므로, 그대로 빌드하면
  서명이 달라 덮어 설치가 거부된다. 그래서 android.yml은
  1. PR 빌드: 지문을 출력하고 불일치를 경고 (검증용 빌드)
  2. 릴리스 빌드: 지문 불일치 시 **실패로 멈춤**
  3. 선택: 저장소 Secret `ANDROID_DEBUG_KEYSTORE_B64`가 있으면 그 키로 서명
     (Secret 등록은 사용자만 가능. 키를 채팅으로 주고받지 않는다)
- Secret이 없는 동안 설치용 APK는 로컬 고정 키 빌드가 정본이고,
  Actions는 테스트·버전 일치·해시 검증 공장 역할만 한다.

## 파일

- `ledger/orders.jsonl` — 기계 판독 장부 (이벤트 1줄 = 1건)
- `ledger/orders/<발주ID>.md` — 사람이 읽는 발주서/진행 기록
- `ledger/ledger.py` — `status` / `check` / `event` 명령
- `scripts/install-to-phone.ps1` — 집PC에서 Release APK 다운로드→해시·지문
  확인→adb 무선 덮어 설치→dumpsys 기록 한 명령
- `scripts/measure-checklist.md` — 실측 항목과 판정 기준
- `scripts/record-measurement.py` — 실측 결과를 measurements/에 JSONL로 기록
- `commit-prep.md` — 커밋 준비 인벤토리와 PR 초안 (승인 후 실행)
