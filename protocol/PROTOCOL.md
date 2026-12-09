# ClipBridge 프로토콜

맥과 폰이 주고받는 HTTP 요청과 응답의 형식입니다. 이 문서와 `fixtures/` 의 표본 파일이 기준입니다.
맥 쪽(`server/clipd.py`)과 폰 쪽(`android/.../wire/`)의 테스트가 같은 표본 파일을 읽어 각자의 코드로 맞춥니다.

## 1. 두 서버

| 서버 | 어디서 | 포트 | 여는 주소 | 코드 |
|---|---|---|---|---|
| 맥 `clipd` | 맥(launchd) | 8787 | 맥의 Tailscale 주소(100.64.0.0/10) | `server/clipd.py` |
| 폰 수신 서버 | 폰 앱의 포그라운드 서비스 | 8788 | 폰의 Tailscale 주소(100.64.0.0/10) | `ClipServerService.kt`, 응답은 `wire/PhoneApi.kt` |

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
clipbridge://pair?v=1&host=<맥 주소>&port=<포트>&code=<코드>&token=<기기 토큰>
```

- `host`: 100.64.0.0/10 IPv4 이거나 MagicDNS 이름. 다른 주소는 두 쪽 모두 거절합니다.
- `code`: 8자. 글자는 `23456789ABCDEFGHJKLMNPQRSTUVWXYZ`(0·O·1·I 제외). 입력할 때 공백·하이픈·소문자는 맞춰 줍니다.
- `token`: `[A-Za-z0-9_-]` 32~128자. 맥은 `secrets.token_urlsafe(32)`(43자)로 만듭니다. 코드만 입력하는 경우에는 없습니다.
- 값은 URL 인코딩합니다. 맥(`pairing.build_uri`)과 폰(`PairUri.encode`)이 글자 그대로 같은 결과를 내야 합니다. 표본: `fixtures/pairing-uri.json`.

### 3-2. 확정 `POST /pair`

맥에서 `clipbridge-pair` 를 실행하면 대기 기록이 생깁니다(120초, 5번 틀리면 닫힘). 폰은 `POST /pair` 를 한 번 보냅니다.

| 방식 | 헤더 | 본문 | 성공 응답 |
|---|---|---|---|
| QR | `X-ClipBridge-Token: <QR 의 토큰>` | `{"code":"…","name":"<기기 이름>"}` | `200 {"ok":true,"device_id":"…"}` |
| 코드 직접 입력 | 없음 | 같음 | `200 {"ok":true,"device_id":"…","token":"…"}` |

실패하면 `403 {"ok":false,"error":"<상태>"}` 이고 상태는 `no_pending`·`expired`·`bad_code`·`bad_token`·`locked` 중 하나입니다.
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
| `POST /open` | 폰 앱(공유 시트 «맥에서 열기») | `Content-Type: text/plain; charset=utf-8`, 본문 = URL | `{"ok":true,"opened":true}` | `mac.open.*` |

- `/notify` 의 `actions` 는 답장 칸이 없는 버튼 최대 3개이고, `index` 는 폰 `Notification.actions` 배열에서의 위치입니다. 맥은 이 값을 그대로 돌려줍니다. `reply` 는 자유 입력 답장 칸이 있는 알림인지입니다. 예전 폰 앱은 두 키를 보내지 않고, 그때 맥은 버튼 없는 알림으로 띄웁니다.
- 같은 이름의 파일이 이미 있으면 `이름 (2).확장자` 처럼 번호를 붙여 저장하고, 그 이름을 `saved` 로 돌려줍니다.
- 본문이 `Content-Length` 보다 짧게 오면 `500 {"ok":false,"error":"incomplete <받은>/<전체>"}` 입니다.
- `POST /clip-image` 는 PNG 서명(`89 50 4E 47 0D 0A 1A 0A`)으로 시작하지 않으면 `415 {"ok":false,"error":"not png"}`, 길이가 0 이거나 10MB(10485760바이트)를 넘으면 본문을 읽기 전에 `413 {"ok":false,"error":"bad length"}` 입니다. 맥은 받은 이미지의 SHA-256 을 기억해 두었다가 clipwatch 가 같은 이미지를 알려 와도 폰으로 되돌려 보내지 않습니다.
- `POST /open` 은 `http`·`https` 이고 호스트가 있으며 공백·제어 문자가 없는 4096자 이하 URL 만 엽니다(`check_open_url`). 아니면 `400 {"ok":false,"error":"<이유>"}` 이고 이유는 `only http/https`·`no host`·`bad characters`·`too long`·`empty` 중 하나입니다. 로그에는 주소 대신 호스트만 남깁니다.
- 없는 경로는 `404 {"ok":false,"error":"not found"}` 입니다.

## 5. 폰 수신 서버 엔드포인트

| 메서드·경로 | 보내는 쪽 | 요청 | 응답(200) | 표본 |
|---|---|---|---|---|
| `GET /health` | CLI | 토큰 없어도 됨 | 토큰 없음 `{"ok":true}`, 토큰 맞음 `{"ok","device","bound","canOpenDirectly","canSendSms","canReadSms"}` | `phone.health.*` |
| `POST /clip` | `clipd`(push_to_phone), `cli/clip2phone` | `Content-Type: text/plain; charset=utf-8`, 본문 = 글 | `{"ok":true,"chars":<글자 수>}` | `phone.clip.post` |
| `POST /open` | `cli/link2phone` | 본문 = URL | `{"ok":true,"opened":<바로 열었나>,"note":"…"}` | `phone.open.post` |
| `POST /file` | `cli/file2phone` | `X-Filename`, `X-Mime`, 본문 = 파일 바이트 | `{"ok":true,"saved":"<저장한 이름>"}` | `phone.file.post` |
| `POST /sms` | `cli/phone-sms send` | JSON `{"to","text"}` | `{"ok":true,"note":"…"}` | `phone.sms.post` |
| `POST /notify/reply` | `clipd`(맥 알림의 답장 칸) | JSON `{"key","text"}` | `{"ok":true}` | `phone.notify-reply.post` |
| `POST /notify/action` | `clipd`(맥 알림의 버튼) | JSON `{"key","index"}`, index 는 `/notify` 로 받은 값 | `{"ok":true}` | `phone.notify-action.*` |
| `POST /notify/dismiss` | `clipd`(맥 알림의 닫기) | JSON `{"key"}`. 폰에 이미 없으면 성공으로 봅니다 | `{"ok":true}` | `phone.notify-dismiss.post` |
| `POST /clip-image` | `clipd`(clipwatch 의 이미지 이벤트) | `Content-Type: image/png`, 본문 = PNG(10MB 까지) | `{"ok":true,"bytes":<바이트>}` | `phone.clip-image.post` |
| `POST /fetch` | `cli/file2phone` | JSON `{"id","name","size","mime"}`. 10절 | 다 받은 뒤 `{"ok":true,"saved":"…","bytes":…,"resumed_from":<이어 받기 시작한 바이트>}` | `phone.fetch.*` |
| `GET /sms?limit=&q=&with=` | `cli/phone-sms` | `limit` 1~500(기본 30), `q` 본문 검색, `with` 상대 번호 | `{"ok":true,"canRead":…,"messages":[{"address","body","date","incoming","read"}]}` | `phone.sms.get` |

- 맥 알림 명령(아래 표)이 실패하면 `{"ok":false,"error":"…"}` 입니다. `gone` 404(폰에 그 알림이 없음), `no_listener` 503(알림 접근이 꺼져 있음), `no_reply`·`bad_index`·`empty` 422(답장 칸이 없음, 누를 수 없는 버튼, 빈 답장), `bad request` 400(본문 형식이 틀림), `failed` 500.
- `/clip`·`/open`·`/sms`·`/fetch` 본문은 1~256KB, `/clip-image` 는 1바이트~10MB, `/file` 은 1바이트~2GB 입니다. 벗어나면 `413 {"ok":false,"error":"bad length"}`.
- `/clip-image` 가 PNG 가 아니면 415 `not png`. `/fetch` 본문의 id 가 hex 64자가 아니거나 크기·이름이 틀리면 400 `bad request`, 맥이 파일을 내주지 않으면(404·410·해시 불일치) 502, 맥에 연결하지 못하면 504(받은 만큼은 남아 다음 `/fetch` 가 이어 받는다), 페어링 전이면 409 `not paired`.
- 처리에 실패하면 500 과 `{"ok":false,…}` 입니다.

## 6. 두 쪽이 다르게 세는 것

- **글자 수(`chars`)**: 맥은 유니코드 코드포인트 수(Python `len`), 폰은 UTF-16 단위 수(Kotlin `String.length`)입니다. 이모지처럼 BMP 밖의 글자는 폰 쪽이 2로 셉니다. 표시용 값이라 맞추지 않았고, 표본은 각자의 규칙으로 적었습니다.
- **파일 이름 인코딩**: 폰 앱은 Java `URLEncoder`(공백 → `+`), 맥 CLI 는 Python `quote_plus` 로 보냅니다. 받는 쪽은 각각 `unquote_plus`, `URLDecoder` 로 풉니다. 영숫자와 `-._` 밖의 글자는 두 쪽 모두 `%XX` 로 바꾸므로 결과가 같습니다. 다만 `~` 와 `*` 는 두 인코더가 다르게 다룹니다(받는 쪽은 둘 다 풀 수 있습니다). 표본 이름에는 이 두 글자를 쓰지 않습니다.

## 7. 표본(fixture) 파일

`fixtures/<id>.json` 하나가 요청 하나와 그 응답입니다. 모두 지어낸 값이고 실제 주소·토큰·대화·알림 내용은 넣지 않습니다.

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
- `response` 의 본문: `json`(JSON 응답) 또는 `text`(파일 바이트를 UTF-8 글로 적은 것, `GET /files`) 중 하나. `HEAD` 는 본문이 없으므로 `"json": null` 입니다. `response.headers` 가 있으면 그 헤더가 그 값으로 와야 합니다(이름은 대소문자를 가리지 않음, 적지 않은 헤더는 보지 않음).
- `response.json` 의 자리표시: `"<string>"` `"<bool>"` `"<int>"` `"<bool|null>"` `"<object>"` `"<list>"` 는 값 대신 형식만 봅니다. 그 밖의 값은 그대로 같아야 하고, 키 목록도 같아야 합니다.
- `setup`(맥 테스트가 요청 전에 준비): `mac_clipboard`(가짜 클립보드 내용), `watch`(`on`/`off`), `phone: "fake"`(가짜 폰을 띄움), `pairing: {"code","token"}`(이 코드·토큰으로 대기 기록을 만듦), `upload_part: {"id","text"}`(폰이 보내다 끊긴 .part), `offer: {"name","text"}`(cli/file2phone 이 내보낼 목록에 올린 파일), `alerter_output`(가짜 alerter 가 낼 JSON. `phone.notify-*` 에서 맥 알림을 `mac.notify.post.actions` 로 띄운 뒤 이 결과를 내게 한다).
- `effect`(요청 뒤 확인): 맥 쪽은 `mac_clipboard`(`null` 이면 바뀌지 않음), `watch`, `inbox_file: {"name","text"}`, `mac_notification: {"title","body","actions","reply"}`, `phone_clip`, `device_token`, `upload_offset: {"id","offset"}`(`.part` 크기, `null` 이면 없음), `mac_clipboard_image`(base64, `null` 이면 쓰지 않음), `mac_opened`(연 URL, `null` 이면 열지 않음) 를 테스트가 확인합니다. 폰 쪽은 `phone_file_name`, `sms`, `sms_query`, `phone_fetch` 를 Kotlin 테스트가 PhoneApi 로 읽은 값과 맞춥니다.

### 누가 무엇을 검사하나

| 표본 | 맥 테스트 `server/tests/test_protocol_fixtures.py` | 폰 테스트 `ProtocolFixtureTest.kt` |
|---|---|---|
| `server=mac` | 요청을 clipd 에 그대로 보내 응답·효과를 맞춘다 | `client=phone-app` 이면 MacApi 가 만든 요청이 같은지, 응답을 MacApi 가 읽는지 |
| `server=phone`, `client=clipd` | `push_to_phone`, 그리고 가짜 alerter 결과를 읽은 clipd 가 보내는 요청이 같은지(가짜 폰으로 받음) | PhoneApi 가 요청을 읽고 같은 모양의 응답을 내는지 |
| `server=phone`, `client=mac-cli` | CLI 가 만드는 값(파일 이름 인코딩·문자 JSON·`transfer.py offer` 가 찍는 `/fetch` 본문)이 같은지 | 위와 같음 |
| `pairing-uri.json` | `build_uri`·`parse_uri` | `PairUri.encode`·`parse` |

두 테스트 모두 서버 코드에서 경로를 읽어, 표본이 없는 경로가 있으면 실패합니다.

### 실행

```bash
python3 -B -m unittest discover -s server/tests -v
android/gradlew -p android :app:testDebugUnitTest
```

맥 테스트는 `CLIPBRIDGE_FAKE_MAC=1`(진짜 클립보드·알림센터 대신 파일), 127.0.0.1 임의 포트, 임시 폴더로 clipd 를 띄웁니다. 이 맥에서 실행 중인 clipd(8787)나 폰으로는 요청을 보내지 않습니다.

## 8. 엔드포인트를 바꿀 때 지킬 것

1. 새 엔드포인트를 넣거나 요청·응답 형식을 바꾸면 **같은 커밋에** `fixtures/` 표본을 추가하거나 고칩니다. 성공 응답 하나는 꼭 넣고, 거절·오류 응답이 따로 있으면 그것도 넣습니다.
2. 이 문서의 4절 또는 5절 표에 한 줄을 넣습니다.
3. 폰 앱이 보내거나 받는 것이면 `wire/MacApi.kt` 또는 `wire/PhoneApi.kt` 에 함수를 만들고, `ProtocolFixtureTest.kt` 의 `macCases`/`phoneCases` 에 표본 id 와 처리를 넣습니다. 넣지 않으면 그 테스트가 «처리가 없다»로 실패합니다.
4. 맥이 받는 것이면 `test_protocol_fixtures.py` 가 표본을 자동으로 돌립니다. 새 `setup`·`effect` 키가 필요하면 그 파일과 7절 목록에 같이 넣습니다.
5. 두 테스트와 `scripts/e2e.sh` 를 돌려 통과를 확인합니다.
6. 표본에는 지어낸 값만 넣습니다. 실제 tailnet 주소·기기 이름·토큰·전화번호·대화·알림 내용은 넣지 않습니다.

## 9. 크로스플랫폼 E2E (`scripts/e2e.sh`)

표본 테스트는 각 쪽을 따로 봅니다. E2E 는 실제 clipd 프로세스와 폰 앱의 JVM 코드(`MacApi`·`MacClient`·`PairUri`)가 네트워크로 주고받는지 봅니다.

1. 임시 폴더에 설정·상태·받은 파일 폴더를 만들고, 맥 클립보드 시작값을 가짜 클립보드 파일에 적습니다.
2. clipd 를 `CLIPBRIDGE_FAKE_MAC=1`, `CLIPBRIDGE_TEST_LISTEN=127.0.0.1:0` 으로 띄웁니다. clipd 는 임의 포트로 열고 `LISTENING <포트>` 를 찍습니다. 이 시험 모드는 가짜 백엔드일 때, 127.0.0.1 에만 열립니다(다른 주소면 시작을 거절).
3. 페어링 대기 기록을 만들고 QR URI 를 JVM 테스트(`CrossPlatformE2ETest`)에 넘깁니다. URI 의 주소는 형식 검사용 예시 값이고, 실제 연결은 127.0.0.1 로 합니다.
4. JVM 테스트가 차례로: `/health`(토큰 없음) → `POST /pair`(QR) → `/health`(기기 토큰) → `GET /clip`(맥 시작값) → `POST /clip` → `GET /clip`(방금 보낸 값) → `POST /file`(3MB 임의 바이트) → 같은 파일을 이어받기로(512KB 조각으로 1MB 만 보내고 멈춤 → `HEAD` 로 1MB 확인 → 이어 보냄 → 한 번 더 보내면 맥이 다시 저장하지 않고 앞 이름을 줌) → 맥이 내보낸 2MB 를 700000 바이트에서 멈췄다가 `Range` 로 이어 받기(틀린 토큰은 403) → `POST /clip-image` → 공유 글에서 주소를 골라 `POST /open`(`file:` 주소는 400) → `POST /notify` → `GET /watch` → 틀린 토큰 403.
5. 스크립트가 맥 쪽 결과를 직접 확인합니다: 가짜 클립보드 내용, 받은 파일과 원본의 바이트 비교(`cmp`, 예전 방식과 이어받기 둘 다), `.part` 가 남지 않았는지, 이미 받은 파일을 두 번 저장하지 않았는지, 폰 쪽 `.part` 와 맥 원본의 `cmp`, 가짜 클립보드 PNG, 연 주소 기록, 가짜 알림 기록, 기기 목록. 끝나면 clipd 를 끄고 임시 폴더를 지웁니다.

맥 → 폰 방향 중 clipd 가 폰 수신 서버로 보내는 것(`/clip`·`/clip-image`·`/fetch` 요청)은 폰 서버가 Android 서비스라 JVM 에서 띄울 수 없어 E2E 에 넣지 않았습니다. 대신 `phone.clip.post`·`phone.clip-image.post`·`phone.fetch.post` 표본으로 두 쪽(clipd·CLI 와 PhoneApi)을 따로 맞춥니다. 폰이 `/fetch` 를 받은 뒤 맥에서 내려받는 부분(`FileTransfer.download`)은 E2E 가 실제 clipd 와 돌립니다.

## 10. 이어받기 파일 (`/files/<id>`)

파일 id 는 **파일 내용의 SHA-256(소문자 hex 64자)** 입니다. 같은 파일을 다시 보내면 같은 id 가 되므로, 보내는 쪽이 기록을 따로 남기지 않아도 받는 쪽이 가진 자리부터 이어 갑니다. 받는 쪽은 다 받은 뒤 내용을 다시 해시해 id 와 같을 때만 파일로 둡니다. 한 파일의 상한은 2GB 입니다. 구조는 Unison(MIT) 의 파일 전송을 참고했습니다(NOTICE).

### 10-1. 폰 → 맥 (업로드, `wire/FileTransfer.upload` → `server/transfer.py`)

1. 폰이 파일을 한 번 읽어 SHA-256 을 냅니다(이것이 id).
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
- 폰 → 맥: 빠른 설정 타일이 클립보드 첫 항목이 이미지면 PNG 로 맞춰(다른 형식은 다시 인코딩, 크면 가로세로를 반씩 줄임) 맥 `POST /clip-image` 로 보냅니다. 맥은 `osascript` 의 `«class PNGf»` 로 맥 클립보드에 넣습니다.
