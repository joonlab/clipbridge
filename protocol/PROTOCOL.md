# ClipBridge 프로토콜

맥과 폰이 주고받는 HTTP 요청과 응답의 형식입니다. 이 문서와 `fixtures/` 의 표본 파일이 기준입니다.
맥 쪽(`server/clipd.py`)과 폰 쪽(`android/.../wire/`)의 테스트가 같은 표본 파일을 읽어 각자의 코드로 맞춥니다.

## 1. 두 서버

| 서버 | 어디서 | 포트 | 여는 주소 | 코드 |
|---|---|---|---|---|
| 맥 `clipd` | 맥(launchd) | 8787 | 맥의 Tailscale 주소(100.64.0.0/10) | `server/clipd.py` |
| 폰 수신 서버 | 폰 앱의 포그라운드 서비스 | 8788 | 폰의 Tailscale 주소(100.64.0.0/10) | 소켓은 `ClipServerService.kt`, 요청 처리는 `core/PhoneHttpCore.kt`, 응답은 `wire/PhoneApi.kt` |

- 둘 다 평문 HTTP/1.1 입니다. 통신은 tailnet(WireGuard) 안에서만 오갑니다.
- Tailscale 주소가 없으면 두 서버 모두 열지 않고 기다립니다. 모든 인터페이스(0.0.0.0)로 여는 일은 없습니다.
- 폰 앱이 맥으로 보내는 요청은 `wire/MacApi.kt` 가 만들고 `wire/MacClient.kt` 가 보냅니다.
- 맥이 폰으로 보내는 요청은 `clipd.py` 의 `push_to_phone` 과 `cli/` 의 스크립트(curl)가 보냅니다.

## 2. 인증

- 토큰은 `X-ClipBridge-Token` 헤더로만 보냅니다. 두 서버 모두 상수 시간 비교를 씁니다(`hmac.compare_digest`, `MessageDigest.isEqual`).
- URL 쿼리에 `token=` 이 붙은 요청은 맥이 이유를 담아 거절합니다.
  `403 {"ok":false,"error":"token must be sent in X-ClipBridge-Token header, not in the URL"}`
- 토큰이 없거나 틀리면 `403 {"ok":false,"error":"forbidden"}` 입니다.
- 토큰 없이 부를 수 있는 것은 `GET /health`(두 서버)와 `POST /pair`(맥) 뿐입니다. 토큰 없는 `/health` 는 `{"ok":true}` 만 돌려줍니다.
- 맥이 받는 토큰은 두 가지입니다.
  - `CLIPBRIDGE_TOKEN`: 맥 설정 파일의 값. 맥 CLI 와 APK 받기 페이지가 씁니다.
  - 기기 토큰: 페어링 때 기기마다 만든 값(`devices.json`). 폰 앱이 씁니다.
- 폰이 받는 토큰은 페어링 때 받은 그 폰의 기기 토큰 하나입니다. 맥은 가장 최근에 페어링한 기기의 토큰으로 폰에 보냅니다.
- APK 받기 페이지(`GET /`, `GET /apk/<이름>`)만 예외로 Basic 인증도 받습니다(비밀번호 칸 = 토큰). 폰 브라우저가 헤더를 직접 못 붙여서입니다. HTML 이라 표본을 두지 않고 `server/tests/test_clipd.py` 가 확인합니다.

## 3. 페어링

### 3-1. QR 에 담는 URI

```
clipbridge://pair?v=1&host=<맥 주소>&port=<포트>&code=<코드>
```

QR 에는 맥 주소·포트·일회용 코드만 담습니다. 기기 토큰은 QR 에 넣지 않습니다. 맥 화면을 찍은 사진이나 터미널 스크롤 기록에 토큰이 남지 않게 하려는 것입니다. 토큰은 3-2 의 응답으로만 폰에 갑니다.

- `host`: 100.64.0.0/10 IPv4 이거나 MagicDNS 이름. 다른 주소는 두 쪽 모두 거절합니다.
- `code`: 8자. 글자는 `23456789ABCDEFGHJKLMNPQRSTUVWXYZ`(0·O·1·I 제외). 입력할 때 공백·하이픈·소문자는 맞춰 줍니다.
- `token` 이 들어 있는 URI(예전 형식)는 두 쪽 모두 거절합니다.
- 값은 URL 인코딩합니다. 맥(`pairing.build_uri`)과 폰(`PairUri.encode`)이 글자 그대로 같은 결과를 내야 합니다. 표본: `fixtures/pairing-uri.json`.

### 3-2. 확정 `POST /pair`

맥에서 `clipbridge-pair` 를 실행하면 대기 기록이 생깁니다(120초, 5번 틀리면 닫힘). 대기 기록에는 코드의 SHA-256 과 미리 만든 기기 토큰이 들어 있습니다. 폰은 `POST /pair` 를 한 번 보냅니다. QR 로 읽었든 코드를 직접 입력했든 요청은 같습니다.

| 헤더 | 본문 | 성공 응답 |
|---|---|---|
| `Content-Type: application/json; charset=utf-8` (토큰 헤더 없음) | `{"code":"…","name":"<기기 이름>"}` | `200 {"ok":true,"device_id":"…","token":"<기기 토큰>"}` |

- `token`: `[A-Za-z0-9_-]` 32~128자. 맥은 `secrets.token_urlsafe(32)`(43자)로 만듭니다. 폰은 이 값을 Keystore 로 암호화해 저장합니다.
- 맥은 `/pair` 요청의 `X-ClipBridge-Token` 헤더를 보지 않습니다. 판단은 코드로만 합니다.
- 실패하면 `403 {"ok":false,"error":"<상태>"}` 이고 상태는 `no_pending`·`expired`·`bad_code`·`locked` 중 하나입니다. 실패 응답에는 토큰이 없습니다.
본문이 4KB 를 넘으면 413, JSON 이 아니면 400 입니다.

## 4. 맥 `clipd` 엔드포인트

모든 응답은 `Content-Type: application/json; charset=utf-8` 이고 `ok` 키가 있습니다(APK 페이지 제외).

| 메서드·경로 | 보내는 쪽 | 요청 | 응답(200) | 표본 |
|---|---|---|---|---|
| `GET /health` | 폰 앱, CLI | 토큰 없어도 됨 | 토큰 없음 `{"ok":true}`, 토큰 맞음 `{"ok":true,"host":"…"}` | `mac.health.*` |
| `GET /watch` | 폰 앱, CLI | | `{"ok","watch","phone":"<주소>:8788","phone_reachable":true/false/null}` | `mac.watch.get` |
| `POST /watch` | CLI | 본문 `on` 또는 `off` | `{"ok":true,"watch":<참/거짓>}` | `mac.watch.post` |
| `POST /clip` | 폰 앱 | `Content-Type: text/plain; charset=utf-8`, 본문 = 글(UTF-8). `application/json` 이면 `{"text":"…"}` | `{"ok":true,"chars":<글자 수>}` | `mac.clip.post.*` |
| `GET /clip` | 폰 앱(E2E), CLI | | `{"ok":true,"text":"<맥 클립보드>"}` | `mac.clip.get` |
| `POST /file` | 폰 앱 | `Content-Type: application/octet-stream`, `X-Filename: <URL 인코딩 이름>`, 본문 = 파일 바이트 | `{"ok":true,"saved":"<저장한 이름>","bytes":<바이트>}` | `mac.file.post` |
| `POST /notify` | 폰 앱 | JSON `{"pkg","app","title","text","category","when","key","actions":[{"index","title"}],"reply"}` | `{"ok":true,"shown":<맥 알림을 띄웠나>}` | `mac.notify.post*` |
| `POST /notify-removed` | 폰 앱 | JSON `{"key"}`. 맥으로 보낸 알림이 폰에서 지워졌을 때 | `{"ok":true,"closed":<맥에 떠 있던 알림을 치웠나>}`, key 가 없으면 400 | `mac.notify-removed.post` |
| `GET /notify-filter` | CLI | | `{"ok":true,"filter":{"enabled","mode","apps"}}` | `mac.notify-filter.get` |
| `POST /notify-filter` | CLI | JSON `{"action":"deny"\|"allow"\|"on"\|"off"\|"mode","pkg","mode"}` | `{"ok":true,"filter":{…}}` | `mac.notify-filter.post` |
| `GET /notify-stats` | CLI | | `{"ok":true,"stats":{…}}` | `mac.notify-stats.get` |
| `POST /push` | CLI | 본문 = 보낼 글(없으면 맥 클립보드) | `{"ok":true,"chars":…,"error":null}`, 폰에 못 보내면 502 | `mac.push.post` |
| `POST /pair` | 폰 앱 | 3-2 절 | 3-2 절 | `mac.pair.*` |
| `HEAD /files/<id>` | 폰 앱 | 10절. 이어 보내기 전에 맥이 가진 바이트 수를 묻는다 | 본문 없음. `Upload-Offset: <바이트>`, 이미 다 받았으면 `X-Saved: <URL 인코딩 이름>` 도. 받은 적 없으면 404 | `mac.files.head*` |
| `PUT /files/<id>` | 폰 앱 | 10절. `Content-Range: bytes <시작>-<끝>/<전체>`, `X-Filename`, 본문 = 그 구간 바이트 | `{"ok":true,"done":<다 받았나>,"offset":<지금 바이트>,"saved":"<이름 또는 빈 값>","sha256":"<id 또는 빈 값>"}` | `mac.files.put.*` |
| `GET /files/<id>` | 폰 앱 | 10절. `Range: bytes=<시작>-` 이면 이어 받기 | 본문 = 파일 바이트(200, Range 면 206 과 `Content-Range`), `X-File-Sha256` | `mac.files.get.*` |
| `POST /clip-image` | 폰 앱(타일) | `Content-Type: image/png`, 본문 = PNG(10MB 까지) | `{"ok":true,"bytes":<바이트>}` | `mac.clip-image.*` |
| `POST /open` | 폰 앱(공유 시트 **맥에서 열기**) | `Content-Type: text/plain; charset=utf-8`, 본문 = URL | `{"ok":true,"opened":true}` | `mac.open.*` |
| `POST /battery` | 폰 앱(BatteryWatch) | JSON `{"level":0~100,"charging","plugged","temp_c":<숫자 또는 null>}`. 11절 | `{"ok":true,"low":<이번 값으로 "배터리 부족" 맥 알림을 띄웠나>}`, 형식이 틀리면 400 `bad battery` | `mac.battery.post*` |
| `GET /battery` | CLI(`phone-battery`) | | `{"ok":true,"battery":{"level","charging","plugged","temp_c","received_at":<epoch 초>} 또는 null,"age_s":<받은 뒤 지난 초 또는 null>}` | `mac.battery.get*` |
| `POST /call` | 폰 앱(CallWatch) | JSON `{"key","pkg","state":"ringing"\|"active"\|"ended","name":<문자열 또는 null>,"number":<문자열 또는 null>,"actions":["answer"\|"decline"\|"hang_up"…]}`. 12절 | `{"ok":true,"shown":<맥 알림을 띄웠나>}`, 형식이 틀리면 400 `bad call` | `mac.call.post.*` |

- `/notify` 의 `actions` 는 답장 칸이 없는 버튼 최대 3개이고, `index` 는 폰 `Notification.actions` 배열에서의 위치입니다. 맥은 이 값을 그대로 돌려줍니다. `reply` 는 자유 입력 답장 칸이 있는 알림인지입니다. 예전 폰 앱은 두 키를 보내지 않고, 그때 맥은 버튼 없는 알림으로 띄웁니다.
- 같은 이름의 파일이 이미 있으면 `이름 (2).확장자` 처럼 번호를 붙여 저장하고, 그 이름을 `saved` 로 돌려줍니다.
- 본문이 `Content-Length` 보다 짧게 오면 `500 {"ok":false,"error":"incomplete <받은>/<전체>"}` 입니다.
- `POST /clip-image` 는 PNG 서명(`89 50 4E 47 0D 0A 1A 0A`)으로 시작하지 않으면 `415 {"ok":false,"error":"not png"}`, 길이가 0 이거나 10MB(10485760바이트)를 넘으면 본문을 읽기 전에 `413 {"ok":false,"error":"bad length"}` 입니다. 맥은 받은 이미지의 SHA-256 을 기억해 두었다가 clipwatch 가 같은 이미지를 알려 와도 폰으로 되돌려 보내지 않습니다.
- `POST /open` 은 공백·제어 문자가 없는 4096자 이하 URL 만 엽니다(`check_open_url`). 스킴 규칙은 이렇습니다.
  - `http`·`https`: 늘 엽니다. 호스트가 있어야 합니다.
  - 맥 설정 `CLIPBRIDGE_OPEN_SCHEMES`(쉼표 목록, 예시 값 `zoommtg,zoomus,slack,notion,figma,linear,mailto`)에 넣은 앱 스킴: 스킴 뒤에 내용이 있으면 `open` 으로 엽니다. 설정이 비어 있으면 `http`·`https` 만 엽니다.
  - `file`·`javascript`·`vscode`·`ssh`·`smb`·`shortcuts`·`x-apple…`·`ms-…` 등 맥에서 파일을 열거나 코드를 돌리거나 디스크를 붙이거나 시스템 설정을 여는 스킴(`OPEN_BLOCKED`·`OPEN_BLOCKED_PREFIXES`): 설정에 넣어도 열지 않습니다. clipd 는 시작할 때 설정에서 이런 스킴을 빼고 stderr 에 알립니다. 폰 앱 `UrlPick.BLOCKED` 도 같은 목록이고 `server/tests/test_transfer.py` 가 두 목록을 맞춰 봅니다.

  거절하면 `400 {"ok":false,"error":"<이유>"}` 이고 이유는 `blocked scheme`·`scheme not allowed`·`no scheme`·`no host`·`bad characters`·`too long`·`empty` 중 하나입니다(예전 `only http/https` 는 `blocked scheme`·`scheme not allowed` 로 나뉘었습니다). 로그에는 주소 대신 호스트(앱 스킴이면 스킴 이름)만 남깁니다.
- 폰 앱(`UrlPick`)은 공유 글에서 첫 `http`·`https` 주소를 고르고, 없으면 첫 앱 주소(`스킴://…` 또는 `mailto:…`)를 고릅니다. 막는 목록의 스킴은 고르지 않습니다. 앱 스킴을 열지는 맥 설정이 정하므로 폰은 목록을 모릅니다.
- 없는 경로는 `404 {"ok":false,"error":"not found"}` 입니다.

## 5. 폰 수신 서버 엔드포인트

| 메서드·경로 | 보내는 쪽 | 요청 | 응답(200) | 표본 |
|---|---|---|---|---|
| `GET /health` | CLI | 토큰 없어도 됨 | 토큰 없음 `{"ok":true}`, 토큰 맞음 `{"ok","device","bound","canOpenDirectly","canSendSms","canReadSms","canCall"}` | `phone.health.*` |
| `POST /clip` | `clipd`(push_to_phone), `cli/clip2phone` | `Content-Type: text/plain; charset=utf-8`, 본문 = 글 | `{"ok":true,"chars":<글자 수>}` | `phone.clip.post` |
| `POST /open` | `cli/link2phone` | 본문 = URL | `{"ok":true,"opened":<바로 열었나>,"note":"…"}` | `phone.open.post` |
| `POST /file` | `cli/file2phone` | `X-Filename`, `X-Mime`, 본문 = 파일 바이트 | `{"ok":true,"saved":"<저장한 이름>"}` | `phone.file.post` |
| `POST /sms` | `cli/phone-sms send` | JSON `{"to","text"}` | `{"ok":true,"note":"…"}` | `phone.sms.post` |
| `POST /notify/reply` | `clipd`(맥 알림의 답장 칸) | JSON `{"key","text"}` | `{"ok":true}` | `phone.notify-reply.post` |
| `POST /notify/action` | `clipd`(맥 알림의 버튼) | JSON `{"key","index"}`, index 는 `/notify` 로 받은 값 | `{"ok":true}` | `phone.notify-action.*` |
| `POST /notify/dismiss` | `clipd`(맥 알림의 닫기) | JSON `{"key"}`. 폰에 이미 없으면 성공으로 봅니다 | `{"ok":true}` | `phone.notify-dismiss.post` |
| `POST /notify/open` | `clipd`(맥 알림 본문을 누름) | JSON `{"key"}`. 폰이 그 알림의 `contentIntent` 를 보냅니다(폰에서 알림을 누른 것과 같음) | `{"ok":true,"locked":<폰이 잠겨 있나>,"direct":<다른 앱 위에 표시 허용>}` | `phone.notify-open.*` |
| `POST /clip-image` | `clipd`(clipwatch 의 이미지 이벤트) | `Content-Type: image/png`, 본문 = PNG(10MB 까지) | `{"ok":true,"bytes":<바이트>}` | `phone.clip-image.post` |
| `POST /fetch` | `cli/file2phone` | JSON `{"id","name","size","mime"}`. 10절 | 다 받은 뒤 `{"ok":true,"saved":"…","bytes":…,"resumed_from":<이어 받기 시작한 바이트>}` | `phone.fetch.*` |
| `GET /battery` | `cli/phone-battery` | | `{"ok":true,"level","charging","plugged","temp_c"}`. 11절 | `phone.battery.get` |
| `GET /media` | `cli/phone-media` | | `{"ok":true,"access":<알림 접근이 있나>,"sessions":[{"package","app","title","artist","state","can_next","can_previous"}]}` | `phone.media.get` |
| `POST /media` | `cli/phone-media` | JSON `{"action":"play"\|"pause"\|"toggle"\|"next"\|"previous","package":<생략 가능>}` | `{"ok":true,"package":"<보낸 앱>","action":"<실제로 보낸 동작>"}` | `phone.media.*` |
| `GET /ring` | `cli/phone-ring status` | | `{"ok":true,"ringing":<울리는 중>,"seconds":<남은 초>}` | `phone.ring.get` |
| `POST /ring` | `cli/phone-ring` | JSON `{"action":"start","seconds":<생략 가능>}` 또는 `{"action":"stop"}` | `{"ok":true,"ringing":…,"seconds":<남은 초, 끄면 0>}` | `phone.ring.*` |
| `GET /photos/albums[?kind=]` | `cli/phone-photos albums` | `kind` 는 `photo`·`video`·`all`(빼면 all) | `{"ok":true,"access":"full"\|"partial"\|"none","readable":["photo","video"],"albums":[{"id","name","count","cover"}]}`. 12절 | `phone.photos.albums` |
| `GET /photos?album=&kind=&cursor=&limit=` | `cli/phone-photos list` | `album` 은 `all`(기본) 또는 앨범 id, `kind` 는 `photo`·`video`·`all`(빼면 all), `limit` 1~200(기본 50), `cursor` 는 앞 쪽의 `next` | `{"ok":true,"access","readable","items":[{"id","kind","name","mime","taken_ms","size","width","height","duration_ms"}],"next":<커서 또는 null>}` | `phone.photos.list*`, `phone.photos.bad` |
| `GET /photos/<id>/thumb` | `cli/phone-photos thumb` | | 본문 = JPEG(긴 변 256px), `Content-Type: image/jpeg` | `phone.photos.thumb` |
| `GET /photos/<id>` | `cli/phone-photos get` | `Range: bytes=<시작>-` 이면 이어 받기 | 본문 = 원본 바이트(200, Range 면 206 과 `Content-Range`), `X-Filename`(URLEncoder), `Accept-Ranges: bytes` | `phone.photos.original*`, `phone.photos.gone` |
| `GET /call` | `cli/phone-call status` | | `{"ok":true,"access":<알림 접근이 있나>,"calls":[{"key","pkg","state","name","number","actions"}]}` | `phone.call.get` |
| `POST /call/action` | `clipd`(맥 통화 알림의 버튼), `cli/phone-call answer\|decline\|hangup` | JSON `{"key","action":"answer"\|"decline"\|"hang_up"}` | `{"ok":true}` | `phone.call-action.*` |
| `POST /call/dial` | `cli/phone-call <번호>` | JSON `{"number"}` | `{"ok":true,"opened":<화면을 바로 열었나>,"mode":"call"\|"dial","note":"…"}` | `phone.call-dial.*` |
| `GET /sms?limit=&q=&with=` | `cli/phone-sms` | `limit` 1~500(기본 30), `q` 본문 검색, `with` 상대 번호 | `{"ok":true,"canRead":…,"messages":[{"address","body","date","incoming","read"}]}` | `phone.sms.get` |

- `/notify/open` 의 `ok:true` 는 폰이 `contentIntent` 를 보냈다는 뜻이고 화면이 열렸다는 보장은 아닙니다. `locked:true` 면 폰 잠금을 풀어야 보이거나 기기에 따라 열리지 않습니다. `direct:false` 면(**다른 앱 위에 표시** 미허용) Android 가 뒤에서 화면을 띄우는 것을 막을 수 있습니다. 두 경우 `clipd` 는 맥에 안내 알림을 한 줄 띄웁니다. 맥 알림이 시간이 지나 사라진 것(alerter `timeout`)은 폰에 보내지 않습니다.
- 맥 알림 명령(아래 표)이 실패하면 `{"ok":false,"error":"…"}` 입니다. `gone` 404(폰에 그 알림이 없음), `no_listener` 503(알림 접근이 꺼져 있음), `no_reply`·`bad_index`·`empty`·`no_intent` 422(답장 칸이 없음, 누를 수 없는 버튼, 빈 답장, 눌러서 열 화면이 없는 알림), `bad request` 400(본문 형식이 틀림), `failed` 500.
- `/media` 가 실패하면 `no_access` 503(알림 접근이 꺼져 있음), `no_session` 404(재생 앱이 없거나 지정한 앱의 세션이 없음), `unsupported` 422(그 앱이 다음·이전을 지원하지 않음), `bad request` 400(모르는 action, package 가 문자열이 아님). `/ring` 은 seconds 가 정수가 아니거나 action 을 모르면 400 `bad request` 입니다.
- `/photos…` 가 실패하면 `bad request` 400(경로·앨범·종류·커서·limit 형식), `no_access` 503(썸네일·원본을 부를 때 사진·동영상 권한이 없음. 목록은 200 과 `access:"none"`, 빈 배열), `gone` 404(없는 항목이거나 **선택한 사진만**에서 빠진 항목, 동영상 권한이 없을 때의 동영상), `bad range` 416(Range 시작이 파일 크기 이상) 입니다.
- `/call/action` 이 실패하면 `gone` 404(그 통화 알림이 이미 없음), `unsupported` 422(그 알림에 해당 동작이 없음), `no_listener` 503(알림 접근이 꺼져 있음), `bad request` 400 입니다. `/call/dial` 은 번호 규칙(12절)에 맞지 않으면 400 `bad number` 입니다.
- `/clip`·`/open`·`/sms`·`/fetch`·`/media`·`/ring`·`/call/action`·`/call/dial` 본문은 1~256KB, `/clip-image` 는 1바이트~10MB, `/file` 은 1바이트~2GB 입니다. 벗어나면 `413 {"ok":false,"error":"bad length"}`.
- `/clip-image` 가 PNG 가 아니면 415 `not png`. `/fetch` 본문의 id 가 hex 64자가 아니거나 크기·이름이 틀리면 400 `bad request`, 맥이 파일을 내주지 않으면(404·410·해시 불일치) 502, 맥에 연결하지 못하면 504(받은 만큼은 남아 다음 `/fetch` 가 이어 받는다), 페어링 전이면 409 `not paired`.
- 처리에 실패하면 500 과 `{"ok":false,…}` 입니다.

## 6. 두 쪽이 다르게 세는 것

- **글자 수(`chars`)**: 맥은 유니코드 코드포인트 수(Python `len`), 폰은 UTF-16 단위 수(Kotlin `String.length`)입니다. 이모지처럼 BMP 밖의 글자는 폰 쪽이 2로 셉니다. 표시용 값이라 맞추지 않았고, 표본은 각자의 규칙으로 적었습니다.
- **파일 이름 인코딩**: 폰 앱은 Java `URLEncoder`(공백 → `+`), 맥 CLI 는 Python `quote_plus` 로 보냅니다. 받는 쪽은 각각 `unquote_plus`, `URLDecoder` 로 풉니다. 영숫자와 `-._` 밖의 글자는 두 쪽 모두 `%XX` 로 바꾸므로 결과가 같습니다. 다만 `~` 와 `*` 는 두 인코더가 다르게 다룹니다(받는 쪽은 둘 다 풀 수 있습니다). 표본 이름에는 이 두 글자를 쓰지 않습니다.

## 7. 표본(fixture) 파일

`fixtures/<id>.json` 하나가 요청 하나와 그 응답입니다. 모두 지어낸 값이고 실제 주소·토큰·대화·알림 내용은 넣지 않습니다.

표본 파일은 `protocol/gen_fixtures.py` 가 만듭니다. 원본은 이 스크립트이고 JSON 파일은 그 결과입니다.

```bash
python3 protocol/gen_fixtures.py          # 표본 파일을 모두 다시 쓴다
python3 protocol/gen_fixtures.py --check  # 쓰지 않고 비교만 한다(다르면 파일 이름을 찍고 종료 코드 1)
```

- 표본 하나는 스크립트의 `add("<id>", about=…, server=…, client=…, request=req(…), response=…, setup=…, effect=…)` 한 덩어리입니다.
- 이어받기 파일의 SHA-256·바이트 수·`Content-Range`, 사진의 `Content-Length` 처럼 다른 값에서 나오는 값은 스크립트가 계산합니다(`UPLOAD_TEXT`·`OFFER_TEXT`·`PHOTO_TEXT` 등).
- 파일은 `json.dumps(ensure_ascii=False, indent=2)` 와 끝 줄바꿈 하나로 쓰고, 최상위 키 순서는 `id`·`about`·`server`·`client`·`setup`·`request`·`response`·`effect` 입니다.
- `server/tests/test_protocol_fixtures.py` 의 `GenFixturesTest` 가 `--check` 를 돌려, 스크립트와 커밋된 파일이 어긋나면(손으로 고친 파일, 스크립트에 없는 파일 포함) 실패합니다.

```json
{
  "id": "mac.clip.post.text",
  "about": "한 줄 설명",
  "server": "mac",
  "client": "phone-app",
  "setup": { "mac_clipboard": "..." },
  "request": {
    "method": "POST",
    "path": "/clip",
    "headers": { "Content-Type": "text/plain; charset=utf-8", "X-ClipBridge-Token": "{{TOKEN}}" },
    "body": { "text": "..." }
  },
  "response": { "status": 200, "json": { "ok": true, "chars": 21 } },
  "effect": { "mac_clipboard": "..." }
}
```

- `id`: 파일 이름과 같습니다. `server` 이름(`mac.` 또는 `phone.`)으로 시작합니다.
- `server`: 요청을 받는 쪽. `mac`(clipd) 또는 `phone`(폰 수신 서버).
- `client`: 요청을 보내는 쪽. `phone-app`, `mac-cli`, `clipd` 중 하나.
- `request.headers`: 보내는 쪽이 붙이는 헤더 전부입니다(Content-Length·Host 처럼 HTTP 라이브러리가 붙이는 것은 빼고). `{{TOKEN}}` 은 테스트가 쓰는 토큰으로 바뀝니다.
- `request.method`: `GET`·`POST`·`HEAD`·`PUT`.
- `request.body`: `null`(본문 없음), `{"text": "…"}`(UTF-8 글 그대로), `{"json": {…}}`(JSON, 키 순서는 보지 않음), `{"base64": "…"}`(바이너리, PNG 등) 중 하나.
- `response` 의 본문: `json`(JSON 응답), `text`(파일 바이트를 UTF-8 글로 적은 것, `GET /files`·`GET /photos/<id>`), `base64`(바이너리, 썸네일 JPEG) 중 하나. `HEAD` 는 본문이 없으므로 `"json": null` 입니다. `response.headers` 가 있으면 그 헤더가 그 값으로 와야 합니다(이름은 대소문자를 가리지 않음, 적지 않은 헤더는 보지 않음).
- `response.json` 의 자리표시: `"<string>"` `"<bool>"` `"<int>"` `"<bool|null>"` `"<object>"` `"<list>"` 는 값 대신 형식만 봅니다. 그 밖의 값은 그대로 같아야 하고, 키 목록도 같아야 합니다.
- `setup`(맥 테스트가 요청 전에 준비): `mac_clipboard`(가짜 클립보드 내용), `watch`(`on`/`off`), `phone: "fake"`(가짜 폰을 띄움), `pairing: {"code","token"}`(이 코드·토큰으로 대기 기록을 만듦), `upload_part: {"id","text"}`(폰이 보내다 끊긴 .part), `offer: {"name","text"}`(cli/file2phone 이 내보낼 목록에 올린 파일), `alerter_output`(가짜 alerter 가 낼 JSON. `phone.notify-*` 에서 맥 알림을 `mac.notify.post.actions` 로 띄운 뒤 이 결과를 내게 한다), `battery`(폰이 앞서 보고한 배터리. 받은 시각은 지금으로 적는다), `call_alerter_output`(가짜 alerter 가 낼 JSON. `phone.call-action.post` 에서 맥 통화 알림을 `mac.call.post.ringing` 으로 띄운 뒤 이 결과를 내게 한다), `photo_part: {"name","text"}`(맥 CLI 가 받다 끊긴 `.part`, `server/tests/test_phone_photos_calls.py` 가 쓴다), `open_schemes`(이 값을 `CLIPBRIDGE_OPEN_SCHEMES` 로 둔 것과 같게 한다).
- `effect`(요청 뒤 확인): 맥 쪽은 `mac_clipboard`(`null` 이면 바뀌지 않음), `watch`, `inbox_file: {"name","text"}`, `mac_notification: {"title","body","actions","reply"}`(통화 알림은 `reply` 대신 `"call":"<상태>"`), `phone_clip`, `device_token`, `upload_offset: {"id","offset"}`(`.part` 크기, `null` 이면 없음), `mac_clipboard_image`(base64, `null` 이면 쓰지 않음), `mac_opened`(연 URL, `null` 이면 열지 않음), `mac_battery`(저장한 배터리, `received_at` 은 빼고 비교) 를 테스트가 확인합니다. 폰 쪽은 `phone_file_name`, `sms`, `sms_query`, `phone_fetch`, `battery`(폰이 읽은 값), `sessions`(그때의 미디어 세션 목록, `null` 이면 알림 접근 없음)와 `sent`(보낼 앱·동작), `ring`(`start`, 맞춘 `seconds`), `added_sec`(사진 쪽마다 각 사진의 DATE_ADDED 초. 다음 쪽 커서를 만든다), `photo_file: {"name","text"}`(받은 원본의 이름과 내용) 를 Kotlin 테스트가 PhoneApi·extras 규칙으로 만든 값과 맞춥니다.

### 누가 무엇을 검사하나

| 표본 | 맥 테스트 `server/tests/test_protocol_fixtures.py` | 폰 테스트 `ProtocolFixtureTest.kt` |
|---|---|---|
| `server=mac` | 요청을 clipd 에 그대로 보내 응답·효과를 맞춘다 | `client=phone-app` 이면 MacApi 가 만든 요청이 같은지, 응답을 MacApi 가 읽는지 |
| `server=phone`, `client=clipd` | `push_to_phone`, 그리고 가짜 alerter 결과를 읽은 clipd 가 보내는 요청이 같은지(가짜 폰으로 받음) | PhoneApi 가 요청을 읽고 같은 모양의 응답을 내는지 |
| `server=phone`, `client=mac-cli` | CLI 가 만드는 값(파일 이름 인코딩·문자 JSON·`transfer.py offer` 가 찍는 `/fetch` 본문)이 같은지. `phone-battery`·`phone-media`·`phone-ring` 은 `server/tests/test_phone_extras.py`, `phone-photos`·`phone-call` 은 `server/tests/test_phone_photos_calls.py` 가 스크립트를 가짜 폰에 대고 돌려 보낸 요청을 맞춘다 | 위와 같음 |
| `pairing-uri.json` | `build_uri`·`parse_uri` | `PairUri.encode`·`parse` |

두 테스트 모두 서버 코드에서 경로를 읽어, 표본이 없는 경로가 있으면 실패합니다.

### 실행

```bash
python3 -B -m unittest discover -s server/tests -v
android/gradlew -p android :app:testDebugUnitTest
```

맥 테스트는 `CLIPBRIDGE_FAKE_MAC=1`(진짜 클립보드·알림센터 대신 파일), 127.0.0.1 임의 포트, 임시 폴더로 clipd 를 띄웁니다. 이 맥에서 실행 중인 clipd(8787)나 폰으로는 요청을 보내지 않습니다.

## 8. 엔드포인트를 바꿀 때 지킬 것

1. 새 엔드포인트를 넣거나 요청·응답 형식을 바꾸면 **같은 커밋에** 표본을 추가하거나 고칩니다. JSON 파일을 손으로 고치지 않고 `protocol/gen_fixtures.py` 의 `add(...)` 를 고친 뒤 `python3 protocol/gen_fixtures.py` 를 돌려 나온 파일을 같이 커밋합니다. 표본을 없앨 때는 `add(...)` 를 지우고 그 JSON 파일도 지웁니다(`--check` 가 남은 파일을 알려 줍니다). 성공 응답 하나는 꼭 넣고, 거절·오류 응답이 따로 있으면 그것도 넣습니다.
2. 이 문서의 4절 또는 5절 표에 한 줄을 넣습니다.
3. 폰 앱이 보내거나 받는 것이면 `wire/MacApi.kt` 또는 `wire/PhoneApi.kt` 에 함수를 만들고, `ProtocolFixtureTest.kt` 의 `macCases`/`phoneCases` 에 표본 id 와 처리를 넣습니다. 넣지 않으면 그 테스트가 "처리가 없다"로 실패합니다.
4. 맥이 받는 것이면 `test_protocol_fixtures.py` 가 표본을 자동으로 돌립니다. 새 `setup`·`effect` 키가 필요하면 그 파일과 7절 목록에 같이 넣습니다.
5. `python3 protocol/gen_fixtures.py --check`, 두 테스트, `scripts/e2e.sh` 를 돌려 통과를 확인합니다.
6. 표본에는 지어낸 값만 넣습니다. 실제 tailnet 주소·기기 이름·토큰·전화번호·대화·알림 내용은 넣지 않습니다.

## 9. 크로스플랫폼 E2E (`scripts/e2e.sh`)

표본 테스트는 각 쪽을 따로 봅니다. E2E 는 실제 clipd 프로세스와 폰 앱의 JVM 코드가 네트워크로 주고받는지 봅니다. 1부(아래 1~5)는 폰 → 맥 방향으로 `MacApi`·`MacClient`·`PairUri` 를, 2부(6~9)는 맥 → 폰 방향으로 폰 수신 서버 코드 `PhoneHttpCore` 를 씁니다.

1. 임시 폴더에 설정·상태·받은 파일 폴더를 만들고, 맥 클립보드 시작값을 가짜 클립보드 파일에 적습니다.
2. clipd 를 `CLIPBRIDGE_FAKE_MAC=1`, `CLIPBRIDGE_TEST_LISTEN=127.0.0.1:0` 으로 띄웁니다. clipd 는 임의 포트로 열고 `LISTENING <포트>` 를 찍습니다. 이 시험 모드는 가짜 백엔드일 때, 127.0.0.1 에만 열립니다(다른 주소면 시작을 거절).
3. 페어링 대기 기록을 만들고 QR URI(토큰 없음)를 JVM 테스트(`CrossPlatformE2ETest`)에 넘깁니다. URI 의 주소는 형식 검사용 예시 값이고, 실제 연결은 127.0.0.1 로 합니다. 기기 토큰은 `POST /pair` 응답에서 받습니다.
4. JVM 테스트가 차례로: `/health`(토큰 없음) → `POST /pair`(QR) → `/health`(기기 토큰) → `GET /clip`(맥 시작값) → `POST /clip` → `GET /clip`(방금 보낸 값) → `POST /file`(3MB 임의 바이트) → 같은 파일을 이어받기로(512KB 조각으로 1MB 만 보내고 멈춤 → `HEAD` 로 1MB 확인 → 이어 보냄 → 한 번 더 보내면 맥이 다시 저장하지 않고 앞 이름을 줌) → 맥이 내보낸 2MB 를 700000 바이트에서 멈췄다가 `Range` 로 이어 받기(틀린 토큰은 403) → `POST /clip-image` → 공유 글에서 주소를 골라 `POST /open`(`file:` 주소는 400) → `POST /notify` → `GET /watch` → `POST /battery` 세 번(40%, 15%, 14%. 15% 에서만 `low:true`) → `POST /call` 세 번(수신 중, 통화 중, 끝남. 끝남만 `shown:false`) → 틀린 토큰 403.
5. 스크립트가 맥 쪽 결과를 직접 확인합니다: 가짜 클립보드 내용, 받은 파일과 원본의 바이트 비교(`cmp`, 예전 방식과 이어받기 둘 다), `.part` 가 남지 않았는지, 이미 받은 파일을 두 번 저장하지 않았는지, 폰 쪽 `.part` 와 맥 원본의 `cmp`, 가짜 클립보드 PNG, 연 주소 기록, 가짜 알림 기록("폰 배터리 15%" 한 번, 받기·거절 알림과 끊기 알림 한 번씩), 상대 이름이 clipd 로그에 없는지, 저장된 배터리(14%), 기기 목록. 끝나면 clipd 를 끄고 임시 폴더를 지웁니다.

6. 폰 수신 서버의 HTTP 처리(`core/PhoneHttpCore.kt`)는 Android 의존이 없습니다. 클립보드·MediaStore·알림·통화 같은 동작은 `core/PhoneBackend` 로 받습니다. JVM 테스트 `PhoneCoreE2ETest` 가 이것을 127.0.0.1 임의 포트로 띄우고, 가짜 `PhoneBackend` 가 받은 것을 임시 폴더에 파일로 남깁니다. 스크립트와 이 테스트는 그 폴더의 파일(`port`, `mac.json`, `ready`, `stop`)로 순서를 맞춥니다.
7. 두 번째 clipd 를 `CLIPBRIDGE_PHONE_HOST=127.0.0.1`, `CLIPBRIDGE_TEST_PHONE_PORT=<폰 서버 포트>`, `CLIPBRIDGE_ALERTER=<가짜 alerter>` 로 띄웁니다. `CLIPBRIDGE_TEST_PHONE_PORT` 는 `CLIPBRIDGE_TEST_LISTEN` 시험 모드이고 폰 주소가 127.0.0.1 일 때만 받습니다(아니면 시작을 거절). 가짜 alerter 는 답장 칸이 있으면 답장, 버튼이 있으면 첫 버튼, 둘 다 없으면 닫기 결과를 바로 냅니다.
8. 폰 서버가 QR 페어링으로 기기 토큰을 받고, clipd 에 `POST /notify` 세 건과 `POST /call` 세 건(수신 중·통화 중·끝남)을 보냅니다. clipd 는 가짜 alerter 결과를 `POST /notify/reply`·`/notify/action`(폰 쪽 번호 2)·`/notify/dismiss` 와 `POST /call/action`(answer, hang_up)으로 폰에 보냅니다. 이어서 스크립트가 clipd `POST /push`(본문 없음, 가짜 맥 클립보드 → 폰 `POST /clip`), `clip2phone` → `POST /clip`, 폰 `POST /clip-image`, `file2phone` → `POST /fetch` 를 돌립니다. 폰은 첫 `/fetch` 를 700000 바이트에서 끊고 504 를 돌려주고, `file2phone` 이 다시 부르면 `.part` 에서 `Range` 로 이어 받아 `resumed_from: 700000` 으로 답합니다. 끝으로 틀린 토큰 `POST /clip` 이 403 인지 봅니다.
9. 스크립트가 폰 쪽 결과를 확인합니다: 클립보드 글과 PNG, 받은 파일과 원본의 `cmp`, `.part` 가 남지 않았는지, 알림·통화 명령의 순서와 값, `/fetch` 가 두 번(끊긴 것, 이어 받은 것)이었는지, 답장 글·통화 상대 이름이 clipd 로그에 없는지.

## 10. 이어받기 파일 (`/files/<id>`)

파일 id 는 **파일 내용의 SHA-256(소문자 hex 64자)** 입니다. 같은 파일을 다시 보내면 같은 id 가 되므로, 보내는 쪽이 기록을 따로 남기지 않아도 받는 쪽이 가진 자리부터 이어 갑니다. 받는 쪽은 다 받은 뒤 내용을 다시 해시해 id 와 같을 때만 파일로 둡니다. 한 파일의 상한은 2GB 입니다. 구조는 Unison(MIT) 의 파일 전송을 참고했습니다(NOTICE).

### 10-1. 폰 → 맥 (업로드, `wire/FileTransfer.upload` → `server/transfer.py`)

1. 폰이 파일을 한 번 읽어 SHA-256 을 냅니다(이것이 id). 보낼 때는 원본을 다시 엽니다. 다시 열기가 실패하거나, 다시 연 파일의 길이가 처음 읽은 길이와 다르거나, 보내는 중에 원본이 짧아지거나 맥이 해시 불일치(422)를 주면, 폰은 원본을 앱 캐시 폴더로 복사하면서 해시를 다시 내고 그 복사본으로 처음부터 다시 보냅니다(새 id). 복사본은 보낸 뒤 지웁니다(`wire/UploadSource`).
2. `HEAD /files/<id>` 로 맥이 가진 바이트 수를 묻습니다. 404 면 0, 200 이면 `Upload-Offset`. `X-Saved` 가 있으면 이미 다 받아 둔 파일이라 더 보내지 않습니다. 501 이면 이어받기가 없는 예전 clipd 라서 `POST /file` 로 보냅니다.
3. 그 자리부터 `PUT /files/<id>` 를 8MB 조각마다 보냅니다. `Content-Range: bytes <시작>-<끝>/<전체>`, `Content-Length` 는 끝-시작+1 이어야 합니다(아니면 400). 응답의 `offset` 이 다음 시작입니다.
4. 맥은 받는 바이트를 받은 파일 폴더 안 `.clipbridge-parts/<id>.part` 에 이어 씁니다. 시작이 `.part` 크기보다 크면 `409 {"ok":false,"error":"offset mismatch","offset":<지금>}`(`Upload-Offset` 헤더도). 작으면 그 자리에서 잘라 다시 씁니다(내용이 id 로 정해져 있어 같은 바이트입니다).
5. 다 차면 해시를 확인합니다. 다르면 `.part` 를 지우고 `422 {"ok":false,"error":"sha256 mismatch"}`, 같으면 받은 파일 폴더로 옮기고(같은 이름이 있으면 번호) `done:true` 와 저장한 이름을 돌려줍니다. 받은 기록(`received.json`, 최근 200개)은 사용자가 그 파일을 지우지 않는 한 같은 파일을 다시 저장하지 않게 합니다.
6. 망이 끊기면 폰은 `HEAD` 로 다시 물어 이어 갑니다(세 번까지). 같은 id 를 다른 요청이 받는 중이면 `409 busy`. 하루 넘게 손대지 않은 `.part` 는 지웁니다.

### 10-2. 맥 → 폰 (다운로드, `cli/file2phone` → 폰 `POST /fetch` → `GET /files/<id>`)

1. `file2phone` 이 `python3 server/transfer.py offer <파일> <이름> <MIME>` 으로 내보낼 목록(상태 폴더의 `outbox/<id>.json`, 권한 600)에 올립니다. 기록에는 원래 경로·크기·mtime·해시가 들어갑니다. 출력한 JSON 한 줄(`{"id","name","size","mime"}`)이 곧 `/fetch` 본문입니다.
2. 폰 수신 서버 `POST /fetch` 를 부릅니다. 폰은 맥 clipd 의 `GET /files/<id>` 를 앱 캐시의 `transfer-parts/<id>.part` 에 이어 쓰고(`Range: bytes=<가진 만큼>-`, 응답 206), 다 받으면 해시를 확인한 뒤 「다운로드」(MediaStore)에 넣고 응답합니다.
3. clipd 는 outbox 에 기록이 있고 원본의 크기·mtime 이 그대로인 파일만 내줍니다. 원본이 바뀌었거나 사라졌으면 410, 기록이 없으면 404, 시작이 크기 이상이면 416, `Range` 형식이 `bytes=N-` 가 아니면 400 입니다. 기록은 하루 뒤 지우고, `file2phone` 은 끝나면 바로 지웁니다.
4. 망이 끊겨 `/fetch` 가 실패하면(504 또는 연결 끊김) `file2phone` 이 세 번까지 다시 부르고, 폰은 `.part` 에 받은 자리부터 이어 받습니다. 예전 폰 앱(`/fetch` 가 404)이면 `POST /file` 로 보냅니다.

### 10-3. 클립보드 이미지

- 맥 → 폰: `clipwatch --image-dir <상태 폴더>/clip-images` 가 글이 없고 이미지만 있는 클립보드를 PNG(TIFF 는 PNG 로 변환)로 쓰고 `{"n","concealed","image":"<경로>","image_bytes"}` 를 흘립니다. 10MB 를 넘으면 `{"image_too_big":<바이트>}` 만 흘립니다. clipd 는 그 폴더 안 파일만 읽고 지운 뒤 폰 `POST /clip-image` 로 보냅니다. 폰은 앱 안 `files/clip-images/`(마지막 3장)에 두고 FileProvider 의 `content://` 주소를 클립보드에 넣습니다.
- 폰 → 맥: 빠른 설정 타일이 클립보드 첫 항목이 이미지면 PNG 로 맞춰(다른 형식은 다시 인코딩, 크면 가로세로를 반씩 줄임) 맥 `POST /clip-image` 로 보냅니다. 맥은 `osascript` 의 `«class PNGf»` 로 맥 클립보드에 넣습니다. <!-- slop-ok: AppleScript 문법 그대로 -->

## 11. 폰 배터리·미디어·벨

### 11-1. 배터리

- 폰 앱의 `BatteryWatch` 가 `ACTION_BATTERY_CHANGED` 를 받아 맥 `POST /battery` 로 보냅니다. 수신 서버(포그라운드 서비스)가 떠 있는 동안만 받습니다.
- 보내는 때(`extras/Battery.kt` 의 `shouldSend`): 처음, 퍼센트·충전 여부·연결 방식(`plugged`)이 바뀔 때, 같은 값이어도 30분마다. 온도만 바뀐 방송은 보내지 않습니다. 맥에 연결하지 못하면 60초 동안 다시 보내지 않습니다. 맥이 응답하면(예전 clipd 의 404 포함) 보낸 것으로 봅니다.
- `plugged` 는 `ac`·`usb`·`wireless`·`dock`·`none`, `charging` 은 `BatteryManager` 상태가 충전 중이거나 가득 참이면 참, `temp_c` 는 0.1℃ 단위 값을 ℃ 로 바꾼 것이고 모르면 `null` 입니다.
- 맥 clipd 는 마지막 값을 상태 폴더의 `phone-battery.json` 에 둡니다. 충전 중이 아닌데 `CLIPBRIDGE_BATTERY_LOW`(기본 15, 0 이면 끔) 이하로 **내려왔을 때** 맥 알림 "폰 배터리 N%" 를 한 번 띄웁니다. 이미 낮던 값에서 더 내려가면 다시 띄우지 않고, 충전했다가 뽑았는데 여전히 낮으면 다시 띄웁니다.
- 맥 CLI `phone-battery` 는 폰 `GET /battery` 에 먼저 묻고, 3초 안에 응답이 없으면 맥 `GET /battery` 의 마지막 보고를 "N분 전 보고한 값" 으로 보여 줍니다.

### 11-2. 미디어

- 폰 `GET /media` 는 `MediaSessionManager.getActiveSessions` 의 세션을 최근에 쓴 앱 순서로 줍니다. 이 호출은 ClipBridge 알림 리스너가 허용돼 있어야 결과를 주므로, 허용이 없으면 `access:false` 와 빈 목록입니다.
- `state` 는 `playing`(재생·버퍼링), `paused`, `stopped`, `other` 입니다.
- `POST /media` 의 대상은 `package` 를 주면 그 앱, 없으면 재생 중인 첫 세션, 그것도 없으면 첫 세션입니다. `toggle` 은 대상이 재생 중이면 `pause`, 아니면 `play` 로 바꾸어 보내고 응답 `action` 에 바꾼 값을 적습니다. `previous` 는 곡을 3초 넘게 들었고 그 앱이 위치 이동을 지원하면 처음으로 되감은 뒤 이전 곡으로 넘깁니다(많은 앱이 **이전**을 "처음부터"로 받기 때문). 규칙은 `extras/Media.kt` 입니다.

### 11-3. 벨(폰 찾기)

- 폰 `POST /ring {"action":"start"}` 는 알람 스트림 볼륨을 최대로 올리고 기본 알람음을 반복 재생하며, 뒤쪽 손전등을 250ms 간격으로 켜고 끕니다. 알림("맥에서 폰을 찾는 중")에 **끄기** 버튼이 붙습니다.
- `seconds` 는 5~120 으로 맞춥니다(없으면 30). 울리는 중에 다시 시작하면 소리는 그대로 두고 끝날 시각만 늦춥니다. 짧은 요청이 끝날 시각을 당기지는 않습니다.
- 끝나는 경우: 맥의 `{"action":"stop"}`, 알림의 **끄기**나 알림 지우기, 볼륨 버튼, 최대 시간, 수신 서버 종료. 끝나면 알람 볼륨을 원래 값으로 되돌리고 손전등을 끕니다. 원래 볼륨은 올리기 전에 앱의 SharedPreferences 에 남기고(동기 쓰기) 되돌린 뒤 지웁니다. 울리는 도중 앱이 죽어 값이 남아 있으면 앱이나 수신 서비스가 다시 뜰 때 그 값으로 되돌립니다. 방해 금지 모드 등으로 볼륨을 바꾸지 못하면 지금 볼륨으로 울리고, 그때는 되돌릴 값도 없습니다.
- 카메라를 다른 앱이 쓰고 있으면 손전등 없이 소리만 냅니다.

## 12. 사진·통화

### 12-1. 사진·동영상

- 폰 앱은 MediaStore 의 이미지(`Images`)와 동영상(`Video`)을 읽습니다(`PhotoLibrary`). 두 모음을 같은 조건(앨범·커서·`limit`)으로 따로 조회해 `Photos.merge` 로 합칩니다. 두 모음의 `_id` 는 MediaStore 파일 표 하나에서 나와 겹치지 않으므로 id·커서는 사진과 동영상에 같이 씁니다.
- 종류: 요청의 `kind` 가 `photo` 면 사진만, `video` 면 동영상만, `all` 이거나 빠지면 둘 다입니다. 항목의 `kind` 는 `photo`·`video`, `duration_ms` 는 동영상 길이(ms, 사진이거나 모르면 `null`)입니다. 맥 CLI 는 `--kind all` 일 때 `kind` 를 쿼리에 넣지 않습니다(이 기능 전의 앱은 모르는 쿼리 키를 400 으로 거절하므로).
- 권한: Android 13+ 는 `READ_MEDIA_IMAGES`(사진)와 `READ_MEDIA_VIDEO`(동영상)를 함께 묻습니다. Android 14+ 에서 사용자가 **선택한 사진만**을 고르면 `READ_MEDIA_VISUAL_USER_SELECTED` 만 허용되고 MediaStore 가 고른 사진·동영상만 돌려줍니다. Android 12 이하는 `READ_EXTERNAL_STORAGE`(매니페스트에서 `maxSdkVersion=32`)로 둘 다 읽습니다. 응답의 `access` 는 각각 `full`·`partial`·`none`(`extras/Photos.kt` 의 `access`), `readable` 은 지금 권한으로 읽을 수 있는 종류입니다(`Photos.readable`). 사진 권한만 있고 동영상 권한이 없으면 `readable` 은 `["photo"]` 이고 동영상은 목록에 나오지 않습니다.
- 앨범: 맨 앞은 `{"id":"all"}` 이고 이름은 고른 종류에 따라 **모든 사진·동영상**·**모든 사진**·**모든 동영상**입니다. 그다음은 항목이 최근에 들어온 앨범 순입니다. 같은 폴더의 사진과 동영상은 `BUCKET_ID` 가 같아 한 앨범으로 셉니다. `id` 는 MediaStore `BUCKET_ID`(음수일 수 있음), `cover` 는 그 앨범의 가장 최근 항목 id 입니다.
- 쪽 나누기: 정렬은 `date_added DESC, _id DESC` 입니다. `limit` 개를 꽉 채운 쪽에는 `next` 가 오고, 값은 그 쪽 마지막 사진의 "DATE_ADDED 초.id" 입니다. 다음 쪽은 `(date_added < 초) OR (date_added = 초 AND _id < id)` 로 고르므로 같은 초에 들어온 사진을 건너뛰지 않습니다. 덜 찬 쪽이 마지막이고 `next` 는 `null` 입니다.
- `taken_ms` 는 찍은 시각(DATE_TAKEN, ms)이고 없으면 추가된 시각입니다.
- 썸네일은 동영상이면 대표 장면입니다(`ContentResolver.loadThumbnail`). 원본은 사진과 동영상이 같은 경로(`GET /photos/<id>`)이고 MediaStore 에서 바로 흘려 보냅니다. `Range: bytes=<시작>-` 만 받고, 다른 꼴(끝을 정한 범위 등)이면 처음부터 통째로 줍니다. 맥 CLI 는 받는 동안 `.phone-photo-<id>.part` 에 쓰고, 끊긴 뒤 다시 실행하면 그 크기를 Range 로 보내 이어 받습니다. 다 받으면 `X-Filename` 을 풀어 받은 폴더에 같은 이름이 있으면 번호를 붙여 둡니다. 416 이면 `.part` 를 지우고 처음부터 한 번 다시 받습니다.
- 구조는 Unison(MIT) 의 PhotoLibrary·PhotosBridge 를 참고했습니다(NOTICE). Unison 은 맥에 변화 알림(`photos.changed`)을 밀어 보내지만, ClipBridge 는 맥이 물을 때만 읽습니다.

### 12-2. 통화

- 폰 앱의 알림 리스너(`NotifyMirror`)가 알림을 받으면 먼저 `CallWatch` 가 통화 알림인지 봅니다. 통화 알림은 일반 알림 미러링(`/notify`)으로 보내지 않습니다.
- 통화 알림 판정: `Notification.CallStyle`(API 31+) 이면 `EXTRA_CALL_TYPE` 으로(수신·스크리닝 → `ringing`, 진행 → `active`), 아니면 `CATEGORY_CALL` 알림의 버튼 이름으로 정합니다. 받기 버튼이 있으면 `ringing`, 상주 알림이고 끊기 버튼이 있으면 `active` 입니다(`Calls.legacyState`).
- 버튼 이름 규칙(`Calls.labelKind`): 공백·문장부호를 지우고 소문자로 바꾼 뒤 통째로 비교합니다. 받기 **받기·전화 받기·응답·수락·Answer·Accept·Pick up**, 거절 **거절·거부·전화 거절·Decline·Reject**, 끊기 **종료·통화 종료·끊기·전화 끊기·Hang up·End call·End**. **메시지로 거절**처럼 다른 동작이 붙은 이름은 고르지 않습니다. 삼성 다이얼러의 실제 이름은 실기에서 확인하지 않았습니다.
- `name` 은 `EXTRA_CALL_PERSON` 의 이름, 없으면 알림 제목입니다. `number` 는 그 Person 의 `tel:` 주소에서 읽고 없으면 `null` 입니다. `actions` 는 상태에 맞는 것(수신 중 `answer`·`decline`, 통화 중 `hang_up`) 중 알림에 실제로 있는 것만 담습니다.
- 보내는 때(`Calls.Tracker`): 상태·이름·번호·동작이 바뀔 때만 보냅니다. 같은 값으로 다시 게시된 알림(통화 시간 표시 갱신 등)은 보내지 않습니다. 알고 있던 통화 알림이 사라지면 `ended` 를 한 번 보냅니다. 알림 리스너가 다시 붙으면 떠 있는 통화를 다시 읽고, 그 사이 사라진 통화는 `ended` 로 보냅니다.
- 맥 clipd 는 `ringing` 이면 제목(이름 또는 번호)과 "전화가 왔어요", 버튼 **받기**·**거절**, `active` 면 "통화 중"과 **끊기** 를 alerter 로 띄웁니다. 같은 `key` 는 갈아끼우고, `ended` 는 떠 있던 알림을 치웁니다. 버튼을 누르면 `POST /call/action` 을 보냅니다. 수신 중(`ringing`)인 통화의 맥 알림을 닫으면(alerter `closed`) `decline` 을 보냅니다. 단 폰 알림에 거절 동작이 있을 때만입니다(표본 `phone.call-action.close`). 통화 중(`active`)이거나 이미 `ended` 를 받은 통화의 알림을 닫는 것, 본문 누르기, 시간이 지나 사라진 것은 아무것도 보내지 않습니다(닫기가 끊기가 되면 안 되므로). 갈아끼우거나 치운 알림의 종료는 결과로 치지 않습니다. alerter 가 없으면 `ringing` 만 버튼 없는 알림으로 띄웁니다. 이름·번호는 clipd 로그에 남기지 않습니다.
- 폰은 `/call/action` 을 받으면 통화 알림 자신의 PendingIntent 를 보냅니다. CallStyle 알림은 `EXTRA_ANSWER_INTENT`·`EXTRA_DECLINE_INTENT`·`EXTRA_HANG_UP_INTENT`, 아니면 이름 규칙으로 고른 버튼입니다. 그래서 받기·거절·끊기에는 `ANSWER_PHONE_CALLS` 권한을 받지 않습니다.
- 걸기 `POST /call/dial`: 폰 앱에 **전화 걸기**(`CALL_PHONE`) 권한이 있으면 `ACTION_CALL` 로 바로 걸고 `mode:"call"` 입니다. 권한이 없으면 `ACTION_DIAL` 로 다이얼러에 번호만 채우고 `mode:"dial"` 입니다(오류가 아니라 200). 권한 여부는 토큰을 붙인 `GET /health` 의 `canCall` 로도 볼 수 있습니다. 백그라운드에서 화면을 열 수 없으면(**다른 앱 위에 표시**가 꺼져 있음) 탭하면 걸리는(또는 다이얼러가 열리는) 알림을 띄우고 `opened:false` 입니다. `mode` 가 없는 응답은 이 기능 전의 앱이며 항상 다이얼러입니다.
- 번호 규칙(`Calls.dialNumber`, 맥 CLI 는 `_phone_extras.dial_number` 로 같은 규칙): 공백·하이픈·괄호·점을 지우고, 숫자와 `*` `#` `,` `;`, 맨 앞 `+` 만 남아야 하며, 숫자는 2~20개입니다.
- 구조는 Unison(MIT) 의 CallReader·CallBridge 를 참고했습니다(NOTICE). Unison 처럼 `CALL_PHONE` 이 있으면 바로 걸고, 없으면 다이얼러로 내려갑니다.
