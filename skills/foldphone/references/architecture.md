# 구조 — 서버·엔드포인트·앱

```
맥                                          폰 (Galaxy Z Fold 8)
┌─────────────────────────────┐            ┌──────────────────────────────┐
│ clipwatch (Swift)           │            │ ClipBridge 앱                │
│  NSPasteboard.changeCount   │            │  ├ 수신 서버 :8788 (FGS)     │
│         ↓ JSON 한 줄        │            │  ├ 퀵설정 타일 「맥으로 복사」│
│ clipd (Python, launchd)     │──Tailscale→│  ├ 공유 시트 「맥으로 보내기」│
│  :8787                      │←───────────│  └ 알림 리스너 → 맥          │
└─────────────────────────────┘            └──────────────────────────────┘
```

| 구성 | 경로 |
|---|---|
| 맥 수신 서버 + 감시자 | `server/clipd.py` (launchd `local.clipbridge.clipd`, `server/install-launchd.sh`) |
| 맥 클립보드 감시 | `server/clipwatch.swift` (빌드된 바이너리 `server/clipwatch`) |
| 폰 앱 | `android/` (Kotlin + Compose) |
| CLI | `cli/` → `~/.local/bin/` 심링크 (`cli/install.sh`) |
| 설정 | `~/.config/clipbridge/clipbridge.env` (`config.example.env`) — CLI·clipd 공통, `cli/clipbridge-env.sh` 가 읽는다 |
| 기기 연결 공통 로직 | `cli/lib-device.sh` — **고칠 일이 생기면 여기만** |

## 엔드포인트

**맥 `clipd` (:8787, Tailscale 인터페이스에만 바인딩, `GET /health` 외에는 `X-ClipBridge-Token` 헤더 필요. 토큰은 헤더로만 받는다. 헤더를 못 붙이는 폰 브라우저는 Basic 인증 창의 비밀번호 칸에 토큰을 넣는다. `?token=` 쿼리는 403)**

| | 용도 |
|---|---|
| `POST /clip` | 텍스트 → 맥 클립보드(`pbcopy`) |
| `POST /file` | 파일 → `$CLIPBRIDGE_INBOX` (기본 `~/ClipBridge-inbox`, 청크 스트리밍, 중복은 `(2)`). 예전 폰 앱용 |
| `HEAD·PUT /files/<id>` | 이어받기 업로드. id = 내용의 SHA-256, `.clipbridge-parts/<id>.part` 에 이어 쓰고 해시가 맞으면 옮긴다(`server/transfer.py`) |
| `GET /files/<id>` | `file2phone` 이 `outbox` 에 올린 파일을 폰이 `Range` 로 이어 받는다 |
| `POST /clip-image` | 폰 클립보드 이미지(PNG, 10MB 까지) → 맥 클립보드(`«class PNGf»`) <!-- slop-ok: AppleScript 문법 그대로 --> |
| `POST /open` | 폰 공유 시트 **맥에서 열기** → `open <url>` (http·https 만) |
| `POST /notify` | 폰 알림 수신 → 필터 → `alerter`(답장 칸·버튼, 결과를 폰 `/notify/*` 로 보냄). 없으면 `terminal-notifier` |
| `POST /notify-removed` | 폰에서 지운 알림 → 맥에 떠 있는 같은 알림을 치움 |
| `POST /battery` · `GET /battery` | 폰 배터리 보고 저장(`phone-battery.json`), 충전 중이 아닌데 15% 이하로 내려오면 맥 알림 한 번. GET 은 마지막 보고(`phone-battery` 가 폰에 연결되지 않을 때 씀) |
| `POST /call` | 폰 통화 상태(수신 중·통화 중·끝남) → alerter 로 받기·거절(통화 중이면 끊기) 버튼 알림. 누르면 폰 `/call/action` 으로 보냄, 수신 중에 닫으면 거절을 보내고 통화 중에 닫으면 아무것도 안 보냄. 끝남이면 알림을 치움 |
| `GET·POST /watch` | 맥→폰 자동 동기화 상태/토글 |
| `POST /push` | 지금 맥 클립보드를 폰으로 즉시 |
| `GET /clip` | 맥 클립보드 읽기 |
| `GET·POST /notify-filter`, `GET /notify-stats` | 앱별 알림 필터 |
| `GET /apk/<키>` | **adb 없이 앱 설치** — 폰 브라우저로 받는다(Basic 인증 비밀번호 = 토큰) |
| `GET /health` | 토큰 없이는 `{"ok":true}` 만. 토큰이 맞으면 맥 이름(`host`)도 준다 |

**폰 `ClipBridge` (:8788, Tailscale 주소에만 바인딩, `GET /health` 외에는 `X-ClipBridge-Token` 필요. Tailscale 주소가 없으면 열지 않고 기다린다)**

| | 용도 |
|---|---|
| `POST /clip` | → 폰 클립보드 (`setPrimaryClip`) |
| `POST /file` | → 폰 「다운로드」 (MediaStore, 권한 불필요) + 알림. 예전 CLI 용 |
| `POST /fetch` | `file2phone` 이 부른다. 폰이 맥 `GET /files/<id>` 로 이어 받아 해시 확인 뒤 「다운로드」에 넣는다 |
| `POST /clip-image` | 맥 클립보드 이미지(PNG) → FileProvider `content://` 로 폰 클립보드 |
| `POST /open` | 링크 열기 (BAL 막히면 고우선 알림으로 폴백) |
| `POST /sms` · `GET /sms?limit=&q=&with=` | 문자 발송 / 읽기 |
| `GET /battery` | 지금 배터리(퍼센트·충전·연결 방식·온도). 앱의 `BatteryWatch` 는 바뀔 때 맥 `POST /battery` 로도 보낸다 |
| `GET·POST /media` | 활성 미디어 세션(알림 접근 필요) / 재생·일시정지·toggle·다음·이전(`MediaRemote`) |
| `GET·POST /ring` | 폰 찾기 상태 / 시작·끄기. 알람 볼륨 최대·손전등 깜빡임, 5~120초, 끄면 볼륨 복원(`Ringer`) |
| `GET /photos/albums` · `GET /photos?album=&kind=&cursor=&limit=` · `GET /photos/<id>/thumb` · `GET /photos/<id>` | 사진·동영상 앨범·쪽(최근 것부터, 커서, `kind=photo\|video\|all`)·썸네일(256px JPEG)·원본(Range 이어 받기). 읽기 권한 READ_MEDIA_IMAGES·READ_MEDIA_VIDEO(14+ 는 **선택한 사진만** 가능) |
| `GET /call` · `POST /call/action` · `POST /call/dial` | 지금 통화 / 통화 알림의 받기·거절·끊기 PendingIntent 발사(`CallWatch`, 알림 접근 필요) / 다이얼러에 번호 채우기(ACTION_DIAL, 전화 권한 없음) |
| `POST /notify/reply` · `/notify/action` · `/notify/dismiss` · `/notify/open` | 맥 알림에서 한 답장·버튼·닫기·본문 누르기 → 폰 알림(RemoteInput·PendingIntent·cancelNotification·contentIntent) |
| `GET /health` | 토큰 없이는 `{"ok":true}` 만. 토큰이 맞으면 기기명 · 바인딩 · **권한 3종 상태** |

토큰: 폰은 페어링(`clipbridge-pair` → 앱 **맥과 페어링**)으로 받은 기기 토큰을 Keystore 로 암호화해 쓴다. 맥은 `~/.config/clipbridge/devices.json`(600)에 기기별 토큰을 두고, `clipd` 는 기기 토큰과 설정 파일의 `CLIPBRIDGE_TOKEN`(맥 CLI·APK 받기용)을 둘 다 받는다. 폰(8788)으로 보내는 CLI 는 `PHONE_TOKEN`(가장 최근 기기 토큰, 없으면 `CLIPBRIDGE_TOKEN`)을 쓴다.

## 앱을 고쳤을 때

```bash
clipbridge-deploy      # 빌드 → 설치 → 앱 실행 → 수신서버·권한 확인까지
```
⚠️ **설치 직후 앱을 한 번 열어야 한다.** Android 12+ 는 백그라운드 FGS 시작을 막는데
`MY_PACKAGE_REPLACED` 는 면제가 아니라서, 폰이 Doze 중이면 서버가 조용히 안 뜬다.
`clipbridge-deploy` 가 이 구멍을 메운다.

빌드에는 JDK 21 이 필요하다. `clipbridge-deploy` 는 `JAVA_HOME` 이 비어 있으면 Homebrew `openjdk@21` 을 잡는다
(gradlew 가 `org.gradle.java.home` 을 읽기 **전에** java 를 찾는다)

## 왜 이렇게 만들었나 (설계 이유)

- **Tailscale 바인딩**: tailnet 밖에서는 포트 자체가 안 보인다. AP 클라이언트 격리도 우회된다
- **폰 쪽은 포그라운드 서비스 + WifiLock**: adb 는 절전에 끊기지만 이건 **화면 끈 Doze 15분 내내 5/5 성공**(실측)
- **clipwatch 를 `pbpaste` 가 아니라 `NSPasteboard` 직접**: 타입 목록을 봐야
  `org.nspasteboard.ConcealedType`(1Password 등)을 걸러낼 수 있다. `pbpaste` 로는 이 구분이 불가능하다
