# MuseDive Linux v0.1.4

KDE Plasma (X11)용 MuseDive. Windows/Android와 같은 명령 12개,
ADVPILOT 플랜, Core 재사용. 트레이 아이콘 상시 표시(초록=동작, 회색=정지),
금융/인증 창 차단 기본 켜짐, 클릭 링 표시, 로그인 자동 실행(트레이).

## 설치 (pve 기준)
- `~/Apps/MuseDiveLinux/musedive-linux` (self-contained 단일 파일)
- `~/Apps/MuseDiveLinux/musedive-tray.py` (StatusNotifierItem 트레이 헬퍼)
- 자동 실행: `~/.config/autostart/musedive-linux.desktop` (앱이 자가 복원)

## 페어링
BLE 페어링은 아직 없습니다. 이미 페어링된 기기에서 내보낸 JSON을 가져옵니다.
```
musedive-linux --import <pairing.json>
```
가져온 뒤 원본 JSON 사본은 지우세요. 저장본은
`~/.config/musedive-linux/pairing.json` (600 권한).

## 제어
```
musedive-linux --ctl status|toggle|arm|disarm|finance on/off|autostart on/off|forget|quit
```

## 한계 (v0.1)
- 화면 텍스트는 창 목록(제목)만 읽습니다(AT-SPI 미연동). 라벨 TAP은 창 제목
  매칭, 그 외는 좌표 탭/스크린샷으로 조작합니다.
- Wayland 세션에서는 X11 입력이 동작하지 않습니다(X11 세션 전용).
