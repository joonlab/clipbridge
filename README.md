# ClipBridge

맥과 갤럭시 폴드8 사이에서 클립보드·파일·링크·알림·문자를 주고받는 폰 앱 + 맥 서버 + CLI 모음입니다.

> **English** — ClipBridge is a small Android app, a macOS server (`clipd`) and a set of shell tools that recreate iPhone-style Mac continuity for a Galaxy Z Fold8 over Tailscale.
> Mac → phone clipboard sync (text and images) is fully automatic; phone → Mac takes two taps (Android blocks background clipboard reads, not writes). The phone pairs with the Mac by scanning a QR code, which creates a per-device token.
> Also included: resumable file transfer with SHA-256 check, "open on Mac" from the share sheet, notification mirroring with reply/actions/dismiss sync, phone battery, media control, find-my-phone ring, photo browsing, answering/declining calls, and read-only SMS search.
> It also ships wrappers for scrcpy mirroring, using the phone as a second display or webcam, a One UI home-screen folder tool, and a Claude Code skill (`skills/foldphone`).

동작 확인: Galaxy Z Fold8 (Android 17) · macOS 26. 2026년 12월에 넣은 기능(페어링, 알림 답장, 이어받기, 이미지, 맥에서 열기, 배터리, 미디어, 벨, 사진·동영상, 통화)은 빌드와 자동 테스트까지만 확인했습니다. 폰에서 확인할 항목은 [docs/VERIFY.md](docs/VERIFY.md) 에 있습니다.

## 왜 만들었나

저는 10년 가까이 아이폰을 쓰다가 갤럭시 Z 폴드8로 바꿨습니다. 폰 자체는 만족스러웠는데, 맥북과 함께 쓸 때 아이폰에서 당연하던 것들이 없었습니다. 맥에서 복사한 걸 폰에 붙여넣기(Universal Clipboard), 파일 넘기기(AirDrop), 폰 문자·알림을 맥에서 보기 같은 것들입니다.

기성 앱을 찾아보기 전에, 안드로이드는 앱을 직접 만들어 바로 깔 수 있다는 점을 시험해 보고 싶었습니다. 그래서 Claude Code 와 함께 필요한 것만 하나씩 만들었고, 그 결과가 이 저장소입니다. 제 폰과 제 맥 한 쌍에서 매일 쓰는 개인 도구이고, 범용 제품은 아닙니다.

## 실제로 이렇게 씁니다

![맥 메모에서 복사한 장보기 목록이 폴드8 메시지 입력칸에 붙여넣어진 모습](docs/images/scenes/1-copy-to-phone.jpg)
맥 메모에서 ⌘C 로 복사하면 → 1~2초 뒤 폰 메시지 입력칸에 바로 붙여넣을 수 있습니다.

![폴드8 커버 화면의 메신저 알림이 맥 알림센터에도 같이 뜬 모습](docs/images/scenes/2-notify-on-mac.jpg)
접어 둔 폰에 메신저 알림이 오면 → 맥 알림센터에도 같은 알림이 떠서 폰을 집지 않고 확인합니다.

![폰 화면은 꺼 두고 맥의 미러링 창에서 폰 메시지에 답장하는 모습](docs/images/scenes/3-mirror-screen-off.jpg)
`phone off` 로 폰 화면은 끈 채 → 맥의 미러링 창에서 키보드로 폰 메시지에 답장합니다.

책상 사진은 AI로 만든 배경이고, 화면은 설명용 목업을 합성했습니다.

## 스크린샷

![폴드8 펼친 화면·커버 화면과 맥 터미널](docs/images/hero.png)
화면은 설명용 목업입니다.

![클립보드: 맥에서 폰은 자동, 폰에서 맥은 두 번 누르기](docs/images/clipboard.png)
화면은 설명용 목업입니다.

![폰 알림이 맥 알림센터에 뜨고, 터미널에서 문자를 검색하는 모습](docs/images/notify-sms.png)
화면은 설명용 목업입니다.

![미러링·웹캠·보조 모니터·홈 화면 정리 CLI](docs/images/screen-kit.png)
화면은 설명용 목업입니다.

## 기능

| 하고 싶은 것 | 방법 | 비고 |
|---|---|---|
| 맥과 폰 연결 | 맥에서 `clipbridge-pair` → 폰 앱 **맥과 페어링**에서 QR 읽기(또는 맥 주소와 8자리 코드 입력) | 이 폰만 쓰는 토큰이 생깁니다. 아래 "설치와 설정" 5번 |
| 맥 → 폰 텍스트 | **자동.** 맥에서 복사하면 1~2초 안에 폰 클립보드에 들어갑니다. 수동은 `clip2phone [텍스트]` | 비밀번호 관리자가 붙이는 concealed 표시가 있으면 보내지 않습니다 |
| 폰 → 맥 텍스트 | 복사 → 빠른 설정 쓸어내리기 → 「맥으로 복사」 타일. 또는 공유 시트 「맥으로 보내기」 | 두 번 누르기가 필요합니다(아래 「알려진 한계」) |
| 폰 → 맥 파일 | 공유 시트 「맥으로 보내기」(사진·동영상·문서, 여러 개 한 번에) | 맥의 `CLIPBRIDGE_INBOX` 폴더로 들어갑니다. 끊기면 다시 공유할 때 받은 자리부터 이어 보내고, SHA-256 이 맞을 때만 파일로 둡니다 |
| 맥 → 폰 파일 | `file2phone <파일…>` | 폰 「다운로드」에 저장되고 알림을 누르면 열립니다. 끊기면 세 번까지 다시 부르고 폰이 받은 자리부터 이어 받습니다. 맥 `clipd` 가 떠 있어야 합니다 |
| 맥 ↔ 폰 클립보드 이미지 | 맥에서 이미지를 복사하면 자동으로 폰 클립보드에 들어갑니다. 폰은 이미지를 복사한 뒤 「맥으로 복사」 타일 | PNG 로 주고받고 한 장 10MB 까지입니다. 비밀번호 관리자 표시가 있는 항목은 보내지 않습니다 |
| 폰 링크를 맥에서 열기 | 공유 시트 「맥에서 열기」 | 공유한 글에서 첫 http·https 주소를 골라 맥 기본 브라우저로 엽니다. 웹 주소가 없으면 앱 주소(`zoommtg://`·`slack://`·`mailto:` 등)를 보내고, 맥 설정 `CLIPBRIDGE_OPEN_SCHEMES` 에 든 스킴이면 맥에서 그 앱으로 엽니다. `file:`·`javascript:`·`vscode:` 처럼 맥에서 파일·코드를 여는 스킴은 설정과 무관하게 열지 않습니다 |
| 맥 → 폰 링크 | `link2phone [url]` | 「다른 앱 위에 표시」를 허용하면 바로 열리고, 아니면 알림으로 옵니다 |
| 폰 알림 → 맥 | 폰에서 알림 접근을 허용하면 맥 알림센터에 뜹니다. `phone-notify apps / deny / allow / only` 로 앱별로 거릅니다 | 알림 본문은 맥 로그에 남기지 않습니다 |
| 맥에서 폰 알림에 답장 | [alerter](https://github.com/vjeantet/alerter) 가 있으면 맥 알림에 답장 칸이나 버튼(최대 3개)이 붙습니다. 답장을 보내거나 버튼을 누르면 폰 알림에 같은 일을 하고, 「닫기」를 누르면 폰 알림도 지웁니다. 알림 본문을 누르면 폰에서 그 알림을 엽니다(폰이 잠겨 있으면 잠금을 풀어야 보이고, 맥에 그 안내가 뜹니다). 폰에서 알림을 지우면 맥 알림도 사라집니다 | 답장 칸이 있는 알림은 답장 칸만 보입니다(alerter 가 둘을 같이 보여 주지 못합니다). 답장 글은 로그에 남기지 않습니다 |
| 폰 배터리 보기 | `phone-battery` · `phone-battery --short`. 메뉴바에 두려면 아래 "메뉴바에 폰 배터리(SwiftBar)" | 폰 앱이 퍼센트·충전 상태가 바뀔 때 맥에 알립니다. 폰과 연결되지 않으면 맥이 받은 마지막 값을 "N분 전 보고한 값"으로 보여 줍니다. 충전 중이 아닌데 15% 이하로 내려오면 맥 알림이 한 번 뜹니다 |
| 폰 음악·영상 다루기 | `phone-media`(지금 재생 중인 것) · `phone-media toggle / play / pause / next / prev` · `--app <패키지>` | 폰에서 알림 접근을 허용해야 합니다(알림 미러링과 같은 권한). 재생 중인 앱이 대상이고, 앱을 지정할 수도 있습니다 |
| 폰 찾기 | `phone-ring`(30초) · `phone-ring -s 60` · `phone-ring stop` · `phone-ring status` | 알람 볼륨을 최대로 올려 울리고 손전등을 깜빡입니다. 5~120초로 맞추고, 끄면 알람 볼륨을 원래 값으로 되돌립니다(울리다 앱이 죽어도 다시 뜰 때 되돌립니다). 폰에서는 알림의 **끄기**나 볼륨 버튼으로 끕니다 |
| 폰 사진·동영상 둘러보기·받기 | `phone-photos albums` · `phone-photos list [앨범id] [--kind photo\|video\|all] [--limit N] [--cursor 커서]` · `phone-photos get <id>… [-o 폴더]` · `phone-photos thumb <id>` | 폰 앱에서 **사진·동영상 보기**를 허용해야 합니다. Android 14+ 에서 **선택한 사진만**을 고르면 고른 것만 보입니다. 목록에 종류(사진·동영상)와 동영상 길이가 나옵니다. 원본 받기가 끊기면 다시 실행할 때 받은 자리부터 이어 받습니다(동영상도 같음) |
| 전화 받기·거절·끊기 | 전화가 오면 맥 알림에 **받기**·**거절** 버튼이 뜹니다(통화 중에는 **끊기**). 명령으로는 `phone-call status` · `phone-call answer / decline / hangup` | 폰 통화 알림의 버튼을 대신 누르므로 전화 권한이 필요 없고, 알림 접근만 켜면 됩니다. 전화가 오는 중에 맥 알림을 닫으면 거절합니다. 통화 중에 알림을 닫는 것은 아무 일도 하지 않습니다(끊기는 **끊기** 버튼으로만). 삼성 다이얼러에서는 아직 실기로 확인하지 않았습니다(아래 "알려진 한계") |
| 맥에서 전화 걸기 | `phone-call <번호>` | 폰 앱에서 **전화 걸기**를 허용했으면 폰이 바로 겁니다. 허용하지 않았으면 다이얼러에 번호만 채우고 통화 버튼은 폰에서 누릅니다. 어느 쪽이었는지 명령 결과에 나옵니다 |
| 문자 읽기 | `phone-sms` · `phone-sms read <번호>` · `phone-sms search <키워드>` | 읽기 전용이 기본. `send` 는 매번 확인을 묻고, 실제 발송은 검증하지 않았습니다 |
| 폰 화면 미러링 | `phone` · `phone off`(폰 화면은 끈 채) · `phone light` · `phone stop` · `make-mirror-app` | scrcpy 래퍼. APK 를 창에 끌어다 놓으면 설치됩니다. `make-mirror-app` 을 한 번 실행하면 「폴드8 화면」「폴드8 화면 (폰 끄고)」 런처 앱이 생겨 Dock·Spotlight·Raycast 에서 클릭 한 번으로 무선 미러링을 엽니다 |
| 폰을 맥 보조 모니터로 | `screen2 [해상도]` · `screen2 stop` | DeskPad(가상 디스플레이) + Deskreen CE(브라우저 스트리밍). 보기 전용 |
| 폰 카메라를 맥 웹캠으로 | `phone-cam` · `phone-cam vcam`(OBS 가상 카메라까지) · `stop / off / status` | 끊기면 스스로 다시 붙습니다 |
| 홈 화면 폴더 정리 | `phone-home ls --folders` · `folder` · `add` · `rename` · `pull` · `move` · `drop-empty-pages` | 루트 없이 사람 손동작을 adb 로 흉내 냅니다. 위험 버튼 옆은 OCR 로 확인한 뒤에만 누릅니다 |
| 앱 빌드·설치 | `clipbridge-deploy` | 빌드 → 설치 → 앱 실행 → 수신 서버·권한 확인 |
| Claude Code 에게 맡기기 | `skills/foldphone/` 를 `~/.claude/skills/` 에 복사 | 「이거 폰으로 보내줘」 같은 말을 위 명령으로 연결합니다 |

## 구조

```mermaid
flowchart LR
  subgraph Mac["맥"]
    CW["clipwatch (Swift)<br/>NSPasteboard.changeCount"] -->|JSON 한 줄| CD["clipd (Python)<br/>:8787 · launchd"]
    CLI["CLI<br/>clip2phone · file2phone · link2phone<br/>phone-notify · phone-sms<br/>phone-battery · phone-media · phone-ring<br/>phone-photos · phone-call"]
    KIT["phone · phone-cam · screen2 · phone-home<br/>(scrcpy · OBS · DeskPad · adb)"]
    CD --> NC["맥 알림센터 / pbcopy / 받은 파일 폴더"]
  end
  subgraph Phone["폴드8 · ClipBridge 앱"]
    SRV["수신 서버 :8788<br/>포그라운드 서비스"]
    TILE["빠른 설정 타일 · 공유 시트"]
    NL["알림 리스너"]
  end
  CD -- "맥→폰 클립보드 (토큰)" --> SRV
  CLI -- "파일 · 링크 · 문자 · 배터리 · 미디어 · 벨 · 사진 · 통화 (토큰)" --> SRV
  TILE -- "텍스트 · 파일 (토큰)" --> CD
  NL -- "알림 · 배터리 · 통화 상태 (토큰)" --> CD
  KIT -. "adb (무선)" .- Phone
```

- `clipd`(맥 8787)와 폰 수신 서버(8788)는 둘 다 Tailscale 대역(100.64.0.0/10)의 IPv4 주소 하나에만 바인딩합니다. 그런 주소가 없으면 `clipd` 는 시작하지 않고(launchd 가 10초 뒤 다시 띄움), 폰 서버는 주소가 생길 때까지 열지 않고 기다립니다. 0.0.0.0 으로 여는 폴백은 없습니다. 시험용 `CLIPBRIDGE_TEST_LISTEN` 은 가짜 백엔드(`CLIPBRIDGE_FAKE_MAC=1`)와 127.0.0.1 에서만 받습니다. 맥 → 폰 E2E 에서 폰 포트를 바꾸는 `CLIPBRIDGE_TEST_PHONE_PORT` 도 이 시험 모드에서, 폰 주소가 127.0.0.1 일 때만 받습니다.
- 이 두 서버 말고 Tailscale 밖에도 열리는 것이 있습니다. 무선 adb(`lib-device.sh` 가 여는 tcpip 5555)와 `screen2` 의 Deskreen(3131)입니다. 아래 "보안 모델"의 알려진 한계에 적었습니다.
- 폰은 **페어링**으로 맥과 연결합니다. 맥에서 `clipbridge-pair` 가 띄운 QR 을 폰 앱으로 읽으면(또는 맥 주소와 8자리 코드를 입력하면) 이 폰만 쓰는 토큰이 생깁니다. APK 에는 주소도 토큰도 들어 있지 않습니다.
- 두 서버 모두 `X-ClipBridge-Token` 헤더를 확인합니다. 토큰 없이 부를 수 있는 것은 `GET /health`(이때는 `{"ok":true}` 만)와 맥의 `POST /pair`(일회용 코드로 확정)뿐입니다. 맥의 APK 받기 페이지(`/`, `/apk/*`)는 브라우저가 헤더를 못 붙이므로 Basic 인증 창으로 토큰을 받습니다.
- 폰 쪽을 adb 가 아니라 앱(포그라운드 서비스 + WifiLock)으로 둔 이유: adb 는 폰이 절전에 들어가면 자주 끊깁니다. 앱 방식은 화면이 꺼진 Doze 상태에서 15분 연속 전송에 성공했습니다.

```
android/      폰 앱 (Kotlin + Jetpack Compose, minSdk 30 · compileSdk 36)
server/       clipd.py(맥 서버) · pairing.py(페어링·기기 토큰) · transfer.py(이어받기 파일) · macnotify.py(alerter 알림)
              clipwatch.swift(맥 클립보드 감시) · install-launchd.sh · tests/(파이썬 테스트)
cli/          명령들 + clipbridge-env.sh(공통 설정) · lib-device.sh(무선 adb 연결) · install.sh
extras/       swiftbar — 메뉴바 플러그인(폰 배터리·벨·미디어). 자동으로 설치하지 않는다
protocol/     PROTOCOL.md(엔드포인트·헤더·JSON 형식) · fixtures/(요청·응답 표본, 맥·폰 테스트가 같이 읽음) · gen_fixtures.py(표본을 만드는 스크립트)
scripts/      e2e.sh — 시험용 clipd 와 폰 앱 코드(JVM)로 주고받는 E2E(폰 → 맥, 맥 → 폰)
skills/       foldphone — Claude Code 스킬
docs/         VERIFY.md(실기 확인 목록) · 목업 HTML(docs/mockups) · 이미지(docs/images)
```

## 준비물

- macOS 26 맥, Galaxy Z Fold8(다른 안드로이드 11+ 폰도 앱 자체는 돌 것으로 보지만 확인하지 않았습니다)
- 맥과 폰에 같은 계정의 [Tailscale](https://tailscale.com)
- JDK 21 · Android SDK(platform-tools, build-tools) — Android Studio 없이 Gradle 명령줄로 빌드합니다
- Python 3 · Xcode Command Line Tools(`swiftc`)
- 선택: [alerter](https://github.com/vjeantet/alerter)(`brew install vjeantet/tap/alerter`. 맥 알림에서 폰 알림에 답장·버튼·닫기), 없으면 [terminal-notifier](https://github.com/julienXX/terminal-notifier)(답장 없이 앱별로 묶어 보여 줍니다), [scrcpy](https://github.com/Genymobile/scrcpy) 4.x(`phone`·`phone-cam`), OBS(`phone-cam vcam`), DeskPad·Deskreen CE·displayplacer(`screen2`)

## 설치와 설정

**1. 설정 파일**

```bash
cli/install.sh       # 설정 파일이 없으면 만들고, 비어 있는 토큰을 48자 무작위 값으로 채운다(권한 600)
# 그다음 ~/.config/clipbridge/clipbridge.env 를 확인한다
# CLIPBRIDGE_MAC_HOST   맥의 Tailscale 주소 (비우면 clipbridge-pair 가 tailscale ip -4 로 찾는다)
# CLIPBRIDGE_PHONE_HOST 폰의 Tailscale 주소 (비우면 페어링할 때 본 주소를 쓴다)
# CLIPBRIDGE_TOKEN      install.sh 가 채운다. 맥 CLI 와 APK 받기 페이지가 쓴다. 이미 있으면 바꾸지 않는다
# CLIPBRIDGE_OPEN_SCHEMES 공유 시트 "맥에서 열기"가 웹 주소 말고도 열 앱 스킴(쉼표 목록). 예시 파일 값은
#                       zoommtg,zoomus,slack,notion,figma,linear,mailto. 비우면 http·https 만 연다
```

맥의 `clipd` 와 `cli/` 의 모든 명령이 이 파일을 봅니다. 폰 앱 빌드는 이 파일을 읽지 않습니다. 폰은 아래 5번 페어링으로 주소와 토큰을 받습니다.

**2. 맥 서버**

```bash
swiftc -O -o server/clipwatch server/clipwatch.swift   # 맥 → 폰 자동 동기화용 감시자(텍스트·이미지)
server/install-launchd.sh                              # 로그인할 때 clipd 가 뜨도록 등록
cli/install.sh                                         # 명령들을 ~/.local/bin 에 링크
brew install vjeantet/tap/alerter                      # 선택: 맥 알림에서 폰 알림 답장·버튼·통화 받기
```

로그·알림 통계·필터 상태·배터리 마지막 값·내보낼 파일 목록(outbox)은 `~/.local/state/clipbridge/` 에 쌓입니다. 페어링한 기기 목록은 `~/.config/clipbridge/devices.json`(권한 600)입니다. 저장소 안에는 아무것도 쓰지 않습니다.

예전에 빌드한 `server/clipwatch` 는 이미지 인자를 모르고 넘어갑니다. 글 동기화는 그대로 되지만 맥 → 폰 이미지는 가지 않으므로, 업데이트한 뒤에는 `swiftc` 줄을 다시 실행하고 `clipd` 를 다시 띄웁니다.

**3. 폰 앱**

폰에서 무선 디버깅으로 adb 를 한 번 연결한 뒤:

```bash
clipbridge-deploy
```

빌드·설치·앱 실행까지 하고, 페어링한 폰이 있으면 수신 서버 확인까지 합니다. adb 가 안 될 때는 폰 브라우저로 `http://<맥 주소>:8787/` 을 열어 APK 를 받을 수도 있습니다. 인증 창이 뜨면 사용자 이름은 아무거나, 비밀번호에 토큰을 넣습니다. 토큰을 URL(`?token=`)에 싣는 예전 방식은 브라우저 기록과 로그에 토큰이 남아서 막았습니다.

**4. 권한**(폰 앱 화면에서 하나씩 허용하거나 adb 로)

```bash
adb shell appops set kr.joonlab.clipbridge SYSTEM_ALERT_WINDOW allow   # 링크 바로 열기
adb shell cmd notification allow_listener kr.joonlab.clipbridge/kr.joonlab.clipbridge.NotifyMirror
adb shell pm grant kr.joonlab.clipbridge android.permission.READ_SMS   # 문자 읽기
adb shell pm grant kr.joonlab.clipbridge android.permission.CALL_PHONE # 맥에서 누른 번호로 바로 걸기
```

알림 접근과 문자 권한은 민감합니다. 필요한 것만 켜세요.

**전화 걸기**(`CALL_PHONE`)를 받는 이유: 맥에서 `phone-call <번호>` 를 쳤을 때 폰이 다이얼러를 거치지 않고 바로 걸게 하려는 것입니다. 이 권한으로는 전화를 거는 것만 할 수 있고, 통화 기록·통화 상태·전화번호는 읽지 못합니다(`READ_CALL_LOG`·`READ_PHONE_STATE` 는 받지 않습니다). 허용하지 않아도 걸기는 다이얼러에 번호를 채우는 방식으로 계속 됩니다.

**5. 맥과 페어링**

맥에서 `clipd` 가 떠 있는 상태로:

```bash
clipbridge-pair            # QR 과 8자리 코드를 보여 주고, 폰에서 확정할 때까지 기다린다(120초)
```

폰 앱의 **맥과 페어링**에서 **QR 스캔**으로 읽습니다. 카메라를 쓰기 싫으면 **코드 직접 입력**에 맥 주소와 코드를 넣습니다. QR 은 `qrencode`(`brew install qrencode`)가 있으면 그것으로, 없으면 파이썬 `qrcode` 모듈로 그립니다. 둘 다 없으면 주소와 코드만 보여 주므로 직접 입력을 씁니다.

- 코드는 120초 동안 한 번만 쓸 수 있고, 5번 틀리면 그 페어링은 닫힙니다.
- QR 과 `clipbridge-pair` 출력에는 맥 주소·포트·코드만 있고 토큰은 없습니다. 맥 화면을 찍은 사진이나 터미널 스크롤 기록에서 토큰을 얻을 수 없습니다.
- 폰은 맥에 `POST /pair` 로 코드를 한 번 보내 확정하고, 그 응답으로 이 폰의 토큰을 받습니다.
- 폰은 토큰을 Android Keystore 키(AES-256-GCM)로 암호화해 저장합니다. 맥은 `~/.config/clipbridge/devices.json`(권한 600)에 기기별로 저장합니다.
- 페어링한 기기 보기·지우기: `clipbridge-pair list`, `clipbridge-pair remove <id>`. 지우면 그 기기 토큰은 바로 막힙니다. 폰 쪽은 앱의 **페어링 지우기**.
- 맥 → 폰 전송(`clipd` 자동 동기화, `clip2phone` 등)은 가장 최근에 페어링한 기기의 토큰을 씁니다.

**예전 빌드에서 옮기기**

토큰을 빌드 때 APK 에 넣던 예전 앱(`android/clipbridge.properties` 또는 환경변수 `CLIPBRIDGE_TOKEN` 으로 빌드한 것)을 쓰고 있었다면:

1. 저장소를 받아 맥 쪽을 먼저 바꿉니다: `cli/install.sh` 를 다시 실행하고(새 명령 `clipbridge-pair` 링크), `clipd` 를 다시 띄웁니다(`server/install-launchd.sh` 를 다시 실행하거나 `launchctl kickstart -k gui/$(id -u)/local.clipbridge.clipd`). 설정 파일의 `CLIPBRIDGE_TOKEN` 은 그대로 둡니다. 맥 CLI 가 계속 씁니다.
2. 새 앱을 설치합니다(`clipbridge-deploy` 또는 APK 받기 페이지). 새 앱은 페어링 전까지 맥과 주고받지 않고, 첫 화면에 "맥과 먼저 페어링해 주세요"가 뜹니다.
3. `clipbridge-pair` 를 실행하고 폰에서 QR 을 읽습니다. 이제 폰은 새 기기 토큰을 씁니다.
4. 남은 것을 정리합니다. `android/clipbridge.properties` 는 더 이상 읽지 않으므로 지워도 됩니다. 예전 APK 에 들어 있던 값이 `CLIPBRIDGE_TOKEN` 과 같았으므로, 예전 APK 파일을 다른 곳에 복사해 둔 적이 있다면 `CLIPBRIDGE_TOKEN` 을 바꾸는 편이 안전합니다(설정 파일에서 그 줄을 비우고 `cli/install.sh` 를 다시 실행하면 새 값이 들어갑니다).

새 `clipd` 는 예전 앱의 요청도 받습니다(예전 앱의 토큰 = `CLIPBRIDGE_TOKEN`). 그래서 1과 3 사이에도 폰 → 맥 보내기는 계속 됩니다. 맥 → 폰은 페어링 전까지 예전처럼 `CLIPBRIDGE_TOKEN` 으로 보냅니다.

폰 브라우저 즐겨찾기에 `http://<맥 주소>:8787/?token=…` 이 있으면 이제 403 이 납니다. 주소에서 `?token=` 을 빼고 열어 인증 창에 토큰을 넣습니다.

**앱과 `clipd` 를 따로 올릴 때**

맥 쪽(`clipd`·CLI)을 먼저 새로 깔면 예전 앱의 기존 기능은 이어집니다. 앱을 먼저 바꾸면 페어링을 할 수 없어 아무것도 되지 않습니다. 새 기능은 양쪽을 다 새로 깔아야 됩니다.

| 조합 | 되는 것 | 안 되는 것 |
|---|---|---|
| 예전 앱 + 새 `clipd` | 클립보드·파일(`POST /file` 로 보냄)·알림(버튼 없는 알림으로 뜸) | 맥 이름 표시(맥 `/health` 를 토큰 없이 부르므로), 새 기능 전부 |
| 새 앱 + 예전 `clipd` | 없음 | 전부. 예전 `clipd` 에는 `POST /pair` 가 없어 페어링을 할 수 없고, 새 앱은 페어링 전에는 맥과 주고받지 않습니다. 예전 `clipd` 는 `CLIPBRIDGE_TOKEN` 만 받으므로 기기 토큰도 거절합니다. 맥 쪽을 먼저 올립니다 |
| 새 CLI + 예전 앱 | `clip2phone`·`link2phone`, `file2phone`(`/fetch` 404 → `POST /file`) | `phone-battery`("보고 없음"), `phone-media`·`phone-ring`·`phone-photos`·`phone-call`("not found") |

## 명령 모음

`cli/install.sh` 가 아래 명령을 `~/.local/bin` 에 링크합니다. 모두 `~/.config/clipbridge/clipbridge.env` 와 페어링 기록(`devices.json`)을 읽습니다. 각 파일 맨 위 주석에 전체 사용법이 있습니다.

| 명령 | 자주 쓰는 형태 |
|---|---|
| `clipbridge-pair` | `clipbridge-pair`(QR·코드 띄우고 기다림) · `list` · `remove <id>` · `cancel` · `--no-wait` · `--show-uri` |
| `clip2phone` | `clip2phone` · `clip2phone "텍스트"` · `echo x \| clip2phone -` · `on` / `off` · `status` |
| `file2phone` | `file2phone 자료.pdf` · `file2phone *.jpg` · `file2phone - --name 이름` |
| `link2phone` | `link2phone https://…` · `link2phone`(클립보드의 주소) |
| `phone-notify` | `status` · `apps` · `deny <패키지>` · `allow <패키지>` · `on` / `off` · `only` · `setup` |
| `phone-sms` | `phone-sms` · `list 50` · `read <번호>` · `search <키워드>` · `send <번호> <내용>`(매번 확인) |
| `phone-battery` | `phone-battery` · `--short` · `--json` |
| `phone-media` | `phone-media` · `toggle` · `play` / `pause` · `next` / `prev` · `--app <패키지>` · `--json` |
| `phone-ring` | `phone-ring` · `-s 60` · `stop` · `status` |
| `phone-photos` | `albums` · `list [앨범id] [--limit N] [--cursor 커서]` · `get <id>… [-o 폴더]` · `thumb <id> [-o 파일]` · `--kind photo\|video\|all`(기본 all) · `--json` |
| `phone-call` | `phone-call <번호>`(권한이 있으면 바로 걸고, 없으면 다이얼러에 번호만 채움) · `status` · `answer` / `decline` / `hangup` · `--key <key>` · `--json` |
| `clipbridge-deploy` | 빌드 → adb 설치 → 앱 실행 → 수신 서버 확인 |
| `phone` · `phone-cam` · `screen2` · `phone-home` · `make-mirror-app` | 미러링·웹캠·보조 모니터·홈 화면 정리(위 "기능" 표) |

## 메뉴바에 폰 배터리(SwiftBar)

[SwiftBar](https://github.com/swiftbar/SwiftBar) 플러그인을 `extras/swiftbar/clipbridge.2m.sh` 에 두었습니다. 메뉴바에 `📱 57%` 처럼 보이고(충전 중이면 ⚡, 맥이 받은 값이 1시간보다 오래됐으면 ? 가 붙습니다), 메뉴에서 배터리 상세, 지금 재생 중인 곡, 재생/일시정지·다음·이전, 폰 찾기 벨 울리기·끄기를 고를 수 있습니다. 2분마다 새로 읽습니다.

설치 스크립트는 이 플러그인을 건드리지 않습니다. 쓰려면 직접 넣습니다.

1. `brew install --cask swiftbar` 로 SwiftBar 를 설치하고 한 번 실행해 플러그인 폴더를 정합니다.
2. 위 "설치와 설정" 2번의 `cli/install.sh` 로 `phone-battery`·`phone-media`·`phone-ring` 이 `~/.local/bin` 에 링크돼 있어야 합니다.
3. 플러그인 폴더에 링크를 만듭니다. 링크로 두면 저장소를 고칠 때 플러그인도 같이 바뀝니다.

```bash
ln -s "$PWD/extras/swiftbar/clipbridge.2m.sh" "<SwiftBar 플러그인 폴더>/clipbridge.2m.sh"
```

4. SwiftBar 메뉴에서 **Refresh All** 을 누릅니다. 명령을 다른 폴더에 링크했다면 SwiftBar 의 플러그인 환경변수에 `CLIPBRIDGE_BIN=<그 폴더>` 를 넣습니다.

새로 읽는 간격은 파일 이름의 `2m` 으로 정합니다(`5m` 으로 바꾸면 5분). 폰이 응답하지 않으면 3초를 기다린 뒤 맥 `clipd` 의 마지막 값을 씁니다.

## 보안 모델

이 도구는 **내 tailnet 안의 내 맥 한 대와 내 폰 한 대**를 전제로 합니다. 무엇을 믿고, 무엇을 코드로 막고, 무엇을 막지 못하는지 적어 둡니다.

### 믿는 것

- **Tailscale(WireGuard)**: 맥과 폰 사이 통신의 암호화와 기기 인증은 Tailscale 에 맡깁니다. ClipBridge 자체는 앱 계층 TLS 를 쓰지 않고 HTTP 로 주고받습니다.
- **tailnet 구성원**: tailnet 에 기기를 추가할 수 있는 사람과 그 기기들은 네트워크 수준에서 두 포트(8787·8788)에 닿을 수 있습니다. 그 사이를 가르는 것은 아래의 토큰입니다.
- **페어링 토큰**: 폰은 페어링 때 받은 기기별 토큰(43자, `secrets.token_urlsafe(32)`)을, 맥 CLI 와 APK 받기 페이지는 설정 파일의 `CLIPBRIDGE_TOKEN`(`cli/install.sh` 가 48자 무작위 값으로 채움)을 씁니다. 맥 `clipd` 는 둘 다 받고, 폰 수신 서버는 페어링 때 받은 기기 토큰 하나만 받습니다.
- **맥과 폰의 OS 계정**: 맥 사용자 본인과 폰 주인은 믿습니다. 맥에서 같은 사용자로 도는 프로그램은 설정 파일과 `devices.json` 을 읽을 수 있습니다.

### 코드로 막는 것

| 막는 것 | 어떻게 | 확인하는 테스트 |
|---|---|---|
| 공용 Wi-Fi 같은 망의 다른 기기가 포트를 보는 것 | `clipd` 와 폰 수신 서버는 100.64.0.0/10 IPv4 주소 하나에만 바인딩합니다. 그런 주소가 없으면 열지 않습니다. 0.0.0.0 폴백은 없습니다 | `SecurityDefaultsTest`, `test_clipd.py` |
| 토큰 없는 요청 | 모든 엔드포인트가 `X-ClipBridge-Token` 헤더를 요구합니다. 예외는 `GET /health`(`{"ok":true}` 만 돌려줌)와 맥 `POST /pair`(일회용 코드로 확정, 본문 4KB 상한)입니다. 비교는 `hmac.compare_digest`·`MessageDigest.isEqual` 입니다 | `test_clipd.py`, `test_pairing.py`, `SecurityDefaultsTest` |
| URL 에 실린 토큰 | `?token=` 이 붙은 요청은 이유를 담은 403 으로 거절합니다. 브라우저 기록과 로그에 토큰이 남기 때문입니다. 브라우저로 여는 APK 받기 페이지만 Basic 인증 창으로 토큰을 받습니다 | `test_clipd.py` |
| 명령 인자에 실린 토큰 | 맥 CLI 는 토큰을 `curl` 인자에 싣지 않습니다. 셸 스크립트는 `curl -H @<(cb_phone_tok)` 처럼 파일 디스크립터로 헤더를 넘기고(`cli/clipbridge-env.sh`), 파이썬 도우미는 프로세스 안에서 헤더를 만듭니다. 그래서 실행 중에 `ps` 로 토큰이 보이지 않습니다 | `test_cli_token_args.py` |
| 페어링 코드 맞히기 | 코드는 8자리(32자 알파벳), 120초 유효, 한 번만 쓰고, 5번 틀리면 대기 기록을 지웁니다. 맥에는 코드의 SHA-256 만 남깁니다. QR 에는 토큰을 넣지 않고, 토큰은 코드가 맞았을 때 `POST /pair` 응답으로만 건넵니다 | `test_pairing.py`, `PairUriTest` |
| 엉뚱한 주소로 페어링 | 폰 앱은 100.64.0.0/10 주소와 MagicDNS 이름만 페어링 주소로 받습니다(`PairUri.validHost`) | `PairUriTest` |
| APK 에 비밀값이 들어가는 것 | 빌드는 주소도 토큰도 읽지 않습니다. 폰은 토큰을 Android Keystore(AES-256-GCM)로 암호화해 저장하고, `allowBackup=false` 입니다 | `PairUriTest`, `SecurityDefaultsTest` |
| 같은 폰의 다른 앱이 내부 컴포넌트를 부르는 것 | 다른 앱에 열린(exported) 컴포넌트는 이유가 있는 것만 남겼습니다. `MainActivity`(실행 아이콘), `ShareActivity`·`OpenOnMac`(공유 시트), `BootReceiver`(서비스를 띄우기만 함), `ClipTileService`·`NotifyMirror`(시스템만 붙을 수 있는 권한으로 보호). `ClipReceiver`(`SET_CLIP` 방송)는 처음에 adb 시험용으로 열려 있어 다른 앱이 폰 클립보드를 덮어쓸 수 있었으므로 `exported="false"` 로 닫았습니다. 클립보드 이미지용 `FileProvider` 도 exported=false 이고 `files/clip-images` 폴더만 내줍니다 | `SecurityDefaultsTest` |
| 맥에서 아무 주소나 열리는 것 | `POST /open` 은 공백·제어 문자가 없는 4096자 이하 주소만 엽니다. `http`·`https` 는 호스트가 있어야 하고, 그 밖의 앱 스킴은 맥 설정 `CLIPBRIDGE_OPEN_SCHEMES` 에 넣은 것만 엽니다(비우면 웹 주소만). `file`·`javascript`·`vscode`·`ssh`·`smb`·`shortcuts`·`x-apple…` 처럼 맥에서 파일을 열거나 코드를 돌리는 스킴은 설정에 넣어도 400(`blocked scheme`)이고, clipd 가 시작할 때 설정에서 빼고 알립니다. 폰 앱도 같은 목록의 스킴은 고르지 않습니다 | `test_transfer.py`(`check_open_url` 경계값, 설정 파싱, 폰·맥 막는 목록이 같은지), `UrlPickTest`, 표본 `mac.open.*` |
| 맥 파일을 아무거나 내주는 것 | `GET /files/<id>` 는 `file2phone` 이 내보낼 목록(outbox)에 올린 파일만, 올린 뒤 바뀌지 않았을 때만 내줍니다(바뀌면 410). 목록은 맥 CLI 로만 만들고 24시간 뒤 지웁니다 | `test_transfer.py` |
| 깨진 파일·이미지 저장 | 받은 파일은 SHA-256 이 id 와 같을 때만 받은 파일 폴더로 옮기고, 다르면 지운 뒤 422 입니다. 클립보드 이미지는 PNG 서명을 확인하고 10MB 를 넘으면 413 입니다 | `test_transfer.py`, `test_protocol_fixtures.py` |
| 로그에 내용이 남는 것 | 맥 로그에는 클립보드·알림의 내용 대신 글자 수만 남깁니다. 알림 답장 글, 통화 상대 이름·번호는 남기지 않고, 열어 준 주소는 호스트만 남깁니다. 비밀번호 관리자가 표시한(concealed) 클립보드 항목은 폰으로 보내지 않습니다 | `test_protocol_fixtures.py`, `scripts/e2e.sh`(통화 상대 이름이 로그에 없는지) |
| 권한 늘리기 | 전화 받기·거절·끊기는 통화 알림의 버튼을 누르는 방식이라 `ANSWER_PHONE_CALLS` 를 받지 않습니다. 전화 권한은 바로 걸기용 `CALL_PHONE` 하나뿐이고, 허용하지 않으면 다이얼러에 번호만 채웁니다. 통화 기록·통화 상태 권한은 받지 않습니다. 사진·동영상은 읽기 권한(`READ_MEDIA_IMAGES`·`READ_MEDIA_VIDEO`)만 받고 소리 파일 권한은 받지 않습니다 | `CallsTest`, `PhotosTest` |
| 폰 찾기 벨이 멈추지 않는 것 | 벨은 5~120초로 맞추고, 끝나면 알람 볼륨과 손전등을 되돌립니다. 폰에서는 알림의 **끄기**나 볼륨 버튼으로 끕니다 | `RingTest`, `ProtocolFixtureTest` |

### 토큰을 가진 쪽이 할 수 있는 일

토큰은 "내 기기"라는 증명이라서, 토큰을 가진 쪽은 아래 일을 할 수 있습니다. 쓰지 않는 기능은 폰 권한을 주지 않으면 같이 막힙니다.

- 맥 `clipd`: 맥 클립보드 읽기·쓰기(`/clip`), 파일·이미지 넣기, 맥 브라우저에서 주소 열기와 `CLIPBRIDGE_OPEN_SCHEMES` 에 넣은 앱 주소 열기(`/open`, 예: 회의 앱 참가 주소), 맥 알림 띄우기(`/notify`, `/call`). 앱 스킴을 넣을수록 토큰을 가진 쪽이 맥에서 열 수 있는 것이 늘어나므로 쓰는 앱만 넣으세요.
- 폰 수신 서버: 폰 클립보드 쓰기, 파일 받게 하기(`/fetch`), 문자 읽기·보내기(`/sms`, `READ_SMS`·`SEND_SMS` 권한이 있을 때), 알림에 답장·버튼·닫기·열기(`/notify/*`, 알림 접근이 있을 때), 미디어 조작·벨 울리기, 사진·동영상 목록·원본 읽기(**사진·동영상 보기** 권한이 있을 때), 전화 받기·거절·끊기(알림 접근이 있을 때), 아무 번호로 전화 걸기(**전화 걸기** 권한이 있을 때, 없으면 다이얼러에 번호만 채움). 전화 걸기는 요금이 나갈 수 있는 동작이라 쓰지 않으면 허용하지 마세요. `phone-sms send` 는 매번 확인을 묻지만, 이 확인은 CLI 에만 있고 `/sms` 를 직접 부르면 묻지 않습니다.

### 알려진 한계

- **앱 계층 TLS 가 없습니다.** 토큰과 내용은 WireGuard 터널 안에서 평문 HTTP 로 갑니다. 폰 앱의 `network_security_config.xml` 은 맥 주소가 페어링 때 정해지므로 평문 HTTP 를 전체로 허용하고, 대신 앱 코드가 페어링 주소를 Tailscale 대역과 MagicDNS 이름으로 제한합니다. 예전 빌드는 맥 주소 하나에만 평문 HTTP 를 허용했고, 지금은 모든 주소에 허용합니다.
- **주소에 바인딩하지, 인터페이스에 바인딩하지는 않습니다.** macOS 와 Android 는 다른 인터페이스로 들어온 패킷이라도 목적지가 자기 주소면 받을 수 있습니다. 같은 LAN 의 기기가 100.x 주소로 가는 경로를 직접 잡아 보내면 포트에 닿을 수 있는지는 확인하지 않았습니다. 이 경우에도 토큰이 필요합니다.
- **Tailscale 밖에 열리는 포트가 둘 있습니다.** `lib-device.sh` 는 핫스팟 대비로 폰의 adb tcpip 5555 를 열어 둡니다. 이 포트는 모든 인터페이스에서 열리고, 막는 것은 adb 의 RSA 키 승인뿐입니다. 쓰지 않으면 폰을 재부팅하거나 `adb usb` 로 닫습니다. `screen2` 의 Deskreen CE 는 3131 포트를 맥의 LAN 주소에도 열고 ClipBridge 토큰을 쓰지 않습니다. 다 쓰면 `screen2 stop` 으로 끕니다.
- **맥의 토큰은 평문 파일입니다.** `clipbridge.env` 와 `devices.json` 은 권한 600 이지만 암호화하지 않습니다. 맥에서 같은 사용자로 도는 프로그램은 읽을 수 있습니다. `clipd` 는 설정 파일을 그룹·다른 사용자가 읽을 수 있거나 토큰이 32자보다 짧으면 경고합니다(시작은 막지 않음).
- **페어링 QR 을 본 사람.** 120초 안에 맥 화면의 QR 을 찍은 사람은 먼저 확정할 수 있습니다. 확정 뒤에는 `clipbridge-pair list` 로 기기 목록을 보고, 모르는 기기는 `clipbridge-pair remove <id>` 로 지웁니다. 지운 기기의 토큰은 바로 막힙니다.
- **토큰 시도 횟수 제한은 페어링 코드에만 있습니다.** 일반 토큰은 틀려도 403 만 돌려주고 막지 않습니다. 토큰 길이(43·48자 무작위)에 기댑니다.
- **`ShareActivity` 는 공유 시트 때문에 열려 있습니다.** 같은 폰의 다른 앱이 내부 동작(`SEND_CLIPBOARD`)으로 이 화면을 띄워 폰 클립보드를 내 맥으로 보내게 할 수 있습니다. 보내는 곳이 페어링한 내 맥뿐이라 그대로 두었습니다.
- **여러 폰.** 맥은 여러 폰과 페어링할 수 있지만 맥 → 폰 전송은 가장 최근에 페어링한 폰으로만 갑니다.
- **tailnet 을 다른 사람과 같이 쓴다면** Tailscale ACL 로 8787·8788 을 내 기기끼리만 열어 두세요.
- 보안 동작 가운데 폰에서만 확인할 수 있는 것(Keystore 저장, 망이 바뀔 때 다시 바인딩, exported 컴포넌트의 실제 동작)은 아직 실기에서 확인하지 않았습니다. [docs/VERIFY.md](docs/VERIFY.md) 에 목록이 있습니다.

보안 문제는 GitHub 저장소의 Security 탭 → Report a vulnerability(비공개 제보)로 알려 주세요.

## 검증

폰, 실행 중인 `clipd`, 진짜 맥 클립보드·알림센터 없이 돌아가는 자동 테스트는 단위 테스트, 프로토콜 표본, E2E 세 종류입니다. 모든 시험 서버는 127.0.0.1 임의 포트와 임시 폴더를 쓰고, `clipd` 는 `CLIPBRIDGE_FAKE_MAC=1`(클립보드·알림 대신 파일)로 띄웁니다.

### 한 번에 돌리기

저장소 맨 위 폴더에서:

```bash
python3 -B -m unittest discover -s server/tests -v          # 맥 쪽(파이썬)
ANDROID_HOME=~/Library/Android/sdk \
  android/gradlew -p android :app:testDebugUnitTest          # 폰 쪽(JVM). E2E 두 클래스는 여기서 건너뜀
scripts/e2e.sh                                               # 시험용 clipd·CLI 와 폰 앱 코드로 주고받는 E2E
android/gradlew -p android --stop                            # 끝나면 Gradle 데몬을 끈다
```

- `android/local.properties` 가 없으면 Gradle 에 `ANDROID_HOME` 이 필요합니다. `e2e.sh` 는 `ANDROID_HOME` 이 비어 있고 `~/Library/Android/sdk` 가 있으면 스스로 채웁니다.
- 파이썬 파일 하나만: `python3 -B -m unittest discover -s server/tests -p test_transfer.py -v`
- JVM 클래스 하나만: `android/gradlew -p android :app:testDebugUnitTest --tests '*.PairUriTest'`
- 네트워크 없이 E2E: `E2E_GRADLE_ARGS=--offline scripts/e2e.sh`

2026-12-16 에 이 저장소에서 돌린 결과: 파이썬 155개 통과, JVM 105개 중 103개 통과·2개 건너뜀(`CrossPlatformE2ETest`·`PhoneCoreE2ETest`, E2E 환경변수가 없을 때), `e2e.sh` 1부·2부 통과.

### 단위 테스트

맥 쪽(`server/tests/`):

- `test_clipd.py`: 쿼리 토큰 거부, 헤더 토큰 통과, Basic 인증, `/health` 응답 범위, 바인딩 주소 고르기(`pick_tailscale_ip`), 소스에 와일드카드 바인딩이 없는지, `cli/*` 가 URL 에 `token=` 을 싣지 않는지, 시험 모드가 루프백·가짜 백엔드에서만 켜지는지, 시험용 폰 포트(`CLIPBRIDGE_TEST_PHONE_PORT`)가 시험 모드·루프백 폰 주소에서만 받아지는지.
- `test_pairing.py`: URI 인코딩/디코딩(폰 앱과 같은 예시 문자열, 토큰이 든 URI 거부), 코드 만료, 잘못된 코드 거부, 5회 잠금, `POST /pair` 응답으로 받은 토큰의 인증, `clipbridge-pair` 출력에 토큰이 없는지.
- `test_cli_token_args.py`: `cli/*` 에 토큰을 헤더 문자열·주소에 끼워 넣는 줄이 없는지 읽어서 확인하고, `clip2phone`·`link2phone`·`phone-sms`·`phone-notify` 를 가짜 폰·가짜 `clipd` 에 대고 돌려 헤더는 도착하고 `curl` 명령 인자에는 토큰이 없는지 봅니다.
- `test_macnotify.py`: alerter 인자 만들기, 결과(JSON·예전 텍스트) 읽기, 본문 누르기는 넘기고 시간 초과는 넘기지 않기, 같은 알림 갈아끼우기, 폰에서 지울 때 폰으로 되보내지 않기, 앱별 3개·전체 20개 상한. 가짜 alerter 셸 스크립트로 돌립니다.
- `test_transfer.py`: 연결이 중간에 끊긴 업로드를 `HEAD` 위치에서 이어 보내기, 이미 받은 파일을 두 번 저장하지 않기, 앞 자리 다시 보내기·뒤로 건너뛰기(409)·해시 불일치, 내려받기 Range·416·원본이 바뀌면 410, 클립보드 이미지 상한·되쏘지 않기, `check_open_url` 경계값.
- `test_phone_extras.py`: `phone-battery`·`phone-media`·`phone-ring` 셸 스크립트를 임시 HOME 에서 실제로 돌립니다. 가짜 폰이 표본 응답을 주고, 스크립트가 보낸 요청(경로·헤더·본문)을 표본과 맞춥니다. 폰과 연결되지 않을 때 시험용 `clipd` 의 마지막 보고로 넘어가는지, 토큰이 출력에 찍히지 않는지, 배터리 형식 검사와 "부족" 알림(내려올 때 한 번)도 봅니다.
- `test_phone_photos_calls.py`: `phone-photos`·`phone-call` 을 가짜 폰에 대고 돌립니다. 원본을 받다 끊긴 `.part` 에서 Range 로 이어 받는지, 받은 이름을 정리하고 같은 이름이면 번호를 붙이는지, 형식이 틀린 번호·커서는 보내지 않는지 봅니다.

폰 쪽(`android/app/src/test/`, JVM):

- `SecurityDefaultsTest`: 소스와 매니페스트를 읽어 0.0.0.0 바인딩 폴백, URL 쿼리 토큰, 권한 보호도 이유도 없는 exported 컴포넌트, 토큰 없는 `/health` 의 상세 응답, `ClipReceiver` exported 가 다시 들어오면 실패합니다. 폰 수신 서버의 HTTP 처리(`core/PhoneHttpCore.kt`·`core/PhoneBackend.kt`)에 `android.*` import 가 생겨도 실패합니다.
- `PhoneHttpCoreTest`: 폰 수신 서버의 HTTP 처리(`PhoneHttpCore`)를 127.0.0.1 임의 포트에 띄우고 가짜 `PhoneBackend` 로 돌립니다. 토큰 없는 `/health`, 틀린 토큰·빈 토큰 403, `/clip`, 길이 상한(413)·PNG 아님(415), 알림·통화 명령, 알림 열기 응답의 `locked`·`no_intent`, `/fetch` 형식 오류(400)·페어링 전(409), 사진·동영상을 섞은 쪽 나누기와 `kind` 거르기, 동영상 권한이 없을 때, 사진·동영상 원본 Range(206), `/call/dial` 의 바로 걸기·다이얼러 폴백.
- `PairUriTest`: 페어링 URI 인코딩/디코딩, 잘못된 주소·코드 거부, 토큰이 든 URI 거부, 빌드 설정에 토큰 주입이 다시 생기지 않는지.
- `NotifyActionsTest`: 알림 버튼 고르기(최대 3개, 시스템 추천·답장 칸 제외)와 답장 글을 넣을 입력 칸 고르기.
- `ReplyEchoTest`: 맥에서 답장한 직후 같은 알림 갱신 중 내 답장이 반영된 것(마지막 메시지가 나, 답장 기록, 같은 내용)만 거르고, 상대의 새 메시지는 바로 보내는지.
- `UrlPickTest`: 공유 글에서 http·https 주소 고르기, 다른 스킴 거절.
- `UploadSourceTest`: 폰 → 맥 파일의 SHA-256. 평소에는 원본을 두 번만 열고, 두 번째 열기 실패·길이 다름·보내는 중 내용 바뀜(맥 422)·짧아짐이면 캐시로 복사해 다시 보내고, 보낸 뒤(실패해도) 복사본을 지우는지. 맥은 `/files` 만 흉내 내는 127.0.0.1 서버입니다.
- `BatteryTest`·`MediaTest`·`RingTest`: 배터리를 맥에 보낼지(온도만 바뀌면 보내지 않음, 30분마다, 실패 뒤 60초 쉼), 미디어 대상 고르기·toggle·이전 곡 되감기·실패 코드, 벨 시간 5~120초·울리는 중 다시 시작하면 끝날 시각만 늦추기·두 번 끄지 않기, 끝날 때 볼륨·손전등을 되돌리는 코드가 남아 있는지, 원래 볼륨 저장·복원·삭제(울리다 죽은 뒤 다시 뜰 때 복원, 남은 값이 지금 최대 볼륨보다 우선, 되돌리기 실패 시 남겨 둠).
- `PhotosTest`·`CallsTest`: 사진·동영상 권한 범위(동영상만 허용·선택한 항목만 포함), 경로·종류·커서·limit 검사, 사진 모음과 동영상 모음을 합칠 때의 순서, 같은 폴더의 사진·동영상을 한 앨범으로 세기, 같은 초에 들어온 항목을 건너뛰지 않는 쪽 나누기, 썸네일 크기, Range. 다이얼러 버튼 이름 → 받기·거절·끊기 규칙(**메시지로 거절**·**스피커** 같은 이름을 잘못 잡지 않는지 포함), 통화 상태 판정, 번호 규칙, 걸기 방식(권한이 있으면 바로 걸기, 없으면 다이얼러), 매니페스트의 전화 권한이 `CALL_PHONE` 하나뿐인지.

### 프로토콜 표본(fixtures)

맥과 폰이 주고받는 형식은 [`protocol/PROTOCOL.md`](protocol/PROTOCOL.md) 에 적었고, 엔드포인트마다 요청·응답 표본을 `protocol/fixtures/` 에 두었습니다(합성 데이터만). 같은 표본을 두 쪽이 각자의 코드로 맞춥니다.

- 맥 쪽 `server/tests/test_protocol_fixtures.py`: 표본 요청을 시험용 `clipd` 에 그대로 보내 응답과 효과(가짜 클립보드, 받은 파일, 가짜 알림, 페어링 기기, 배터리)를 확인합니다. `clipd` 가 폰으로 보내는 요청(`push_to_phone`, 알림 답장, 통화 버튼)은 가짜 폰과 가짜 alerter 로 받아 `phone.*` 표본과 맞춥니다. `clipd.py` 의 경로마다 표본이 있는지도 봅니다.
- 폰 쪽 `ProtocolFixtureTest`(JVM): `MacApi` 가 만든 요청이 `mac.*` 표본과 같은지, 표본 응답을 읽어 내는지 봅니다. `PhoneApi` 는 `phone.*` 표본 요청을 읽어 같은 모양의 응답을 내야 합니다. 표본을 새로 넣고 처리를 넣지 않으면 실패합니다.

표본 JSON 은 `protocol/gen_fixtures.py` 가 만듭니다. 파일을 손으로 고치지 않고 스크립트를 고친 뒤 `python3 protocol/gen_fixtures.py` 로 다시 씁니다. `test_protocol_fixtures.py` 가 스크립트 결과와 커밋된 파일이 같은지 봅니다.

엔드포인트를 추가하거나 형식을 바꾸면 같은 커밋에 표본(스크립트와 결과 파일), PROTOCOL.md 표 한 줄, 두 테스트의 처리를 같이 넣습니다(PROTOCOL.md 7·8절).

### E2E (`scripts/e2e.sh`)

1부는 폰 → 맥 방향입니다. 임시 HOME·설정(600)·상태·받은 파일 폴더를 만들고 `env -i` 로 시험용 `clipd` 를 띄운 뒤, 폰 앱의 JVM 코드(`MacApi`·`MacClient`·`PairUri`·`FileTransfer`)로 `CrossPlatformE2ETest` 를 돌립니다. 순서는 QR 페어링 → 기기 토큰 `/health` → 클립보드 왕복 → 파일(예전 `POST /file`, 1MB 에서 끊고 이어 보내기) → 맥 → 폰 파일(700000바이트에서 끊고 Range 로 이어 받기) → 클립보드 이미지 → 맥에서 열기 → 알림(버튼·답장 정보 포함)과 `/notify-removed` → `/watch` → 배터리 보고(40%·15%·14%) → 통화 상태(수신 중 → 통화 중 → 끝남) → 틀린 토큰 403 입니다.

그다음 스크립트가 맥 쪽을 직접 확인합니다. 가짜 클립보드와 받은 파일을 원본과 `cmp` 하고, `.part` 가 남지 않았는지, 두 번 저장되지 않았는지, 가짜 알림 기록(배터리 "부족" 한 번, 통화 알림 한 번씩), 상대 이름이 `clipd` 로그에 없는지, 페어링 대기 기록이 지워졌는지, Traceback 이 없는지 봅니다. 끝나면 서버를 끄고 임시 폴더를 지웁니다.

2부는 맥 → 폰 방향입니다. 폰 수신 서버의 HTTP 처리는 Android 와 떨어진 `PhoneHttpCore` 라서, 스크립트가 이것을 JVM(`PhoneCoreE2ETest`)에서 127.0.0.1 임의 포트로 띄웁니다. 클립보드·「다운로드」·알림·통화 같은 Android 동작은 가짜 `PhoneBackend` 가 임시 폴더에 파일로 남깁니다. 두 번째 시험용 `clipd` 는 `CLIPBRIDGE_PHONE_HOST=127.0.0.1`, `CLIPBRIDGE_TEST_PHONE_PORT=<그 포트>`, 가짜 alerter(`CLIPBRIDGE_ALERTER`, 인자를 보고 바로 답장·첫 버튼·닫기를 냄)로 띄웁니다. 순서는 다음과 같습니다.

1. JVM 폰 서버가 QR 페어링을 하고 응답의 기기 토큰을 저장합니다. 이때부터 `clipd` 와 CLI 는 이 토큰으로 폰에 보내고, 폰 서버는 같은 토큰으로 확인합니다.
2. 폰 서버가 `clipd` 에 알림 세 건(답장 칸, 버튼 두 개, 둘 다 없음)을 올립니다. `clipd` 가 가짜 alerter 결과를 폰 `/notify/reply`·`/notify/action`·`/notify/dismiss` 로 보내는지 봅니다(버튼은 폰 쪽 번호 2 로 돌아와야 함).
3. 통화 수신 중을 올리면 `clipd` 가 **받기** 결과를 폰 `/call/action` answer 로, 통화 중을 올리면 **끊기** 를 hang_up 으로 보냅니다. 두 번째 수신 중 통화는 가짜 alerter 가 알림을 닫고, `clipd` 가 그것을 decline 으로 보내는지 봅니다.
4. 스크립트가 `clipd` `POST /push`(본문 없이, 가짜 맥 클립보드를 읽어 폰 `/clip`) → `clip2phone "<글>"` → 폰 `/clip-image` → `file2phone` 을 돌립니다. `file2phone` 때 폰 서버는 첫 `/fetch` 를 700000 바이트에서 끊고 504 를 돌려줍니다. `file2phone` 이 다시 부르면 폰은 `.part` 에서 Range 로 이어 받고 SHA-256 을 확인한 뒤에만 「다운로드」에 넣습니다.
5. 틀린 토큰으로 폰에 보내면 403 인지 봅니다.

스크립트는 폰 쪽 결과(클립보드 글·PNG, 받은 파일과 원본의 `cmp`, `.part` 가 남지 않았는지, 알림·통화 명령 순서, `/fetch` 가 두 번이었는지)와 답장 글·통화 상대 이름이 `clipd` 로그에 없는지를 확인합니다.

### 테스트가 변경을 잡는지

기능을 넣을 때 코드를 일부러 틀리게 바꿔 테스트가 실패하는지 보고 되돌렸습니다. 예: `MacApi` 의 Content-Type 을 바꾸면 `ProtocolFixtureTest` 가, `clipd` 의 `unquote_plus` 를 `unquote` 로 바꾸면 `e2e.sh` 가, `transfer.finish` 의 해시 확인을 끄면 `[mac.files.put.bad-hash]` 표본이, `Ring.MAX_SECONDS` 를 300 으로 바꾸면 `phone.ring.post.long` 표본이, 통화 버튼 이름 목록에 **통화** 를 넣으면 `CallsTest` 가, `PhoneHttpCore` 가 `/fetch` 때마다 `.part` 를 지우게 하면 `e2e.sh` 2부(이어 받지 않음)가, 통화 알림 닫기를 상태와 상관없이 거절로 보내게 하면 `test_protocol_fixtures` 의 닫기 테스트 2개가, `open_scheme_blocked` 가 늘 거짓을 내게 하면 `test_transfer` 의 맥에서 열기 테스트 3개가 실패했습니다.

### 실기 확인

자동 테스트로 확인할 수 없는 것(폰 권한 화면, 카메라, Keystore, 실제 알림·통화·미디어 앱, 진짜 맥 클립보드·알림센터, 실제 tailnet)은 폴드8 에서 직접 확인해야 합니다. 아직 해 보지 않은 항목과 확인 방법은 [docs/VERIFY.md](docs/VERIFY.md) 에 있습니다.

## 알려진 한계

- **폰 → 맥 클립보드는 완전 자동이 안 됩니다.** Android 10+ 는 포커스가 없는 앱의 클립보드 읽기를 막고, Android 17 에서 로그 읽기 + 오버레이 우회도 `Denying clipboard access … not in focus` 로 막히는 것을 확인했습니다. 그래서 타일을 눌러 잠깐 창을 띄운 뒤 읽는 두 동작 방식입니다. KDE Connect 도 같은 이유로 타일 방식을 씁니다.
- 문자 **발송**은 권한과 확인 절차까지만 만들었고 실제 발송은 검증하지 않았습니다.
- `phone-cam` 은 폰 카메라 앱과 동시에 쓸 수 없습니다(동시에 열 수 있는 카메라 개수 한도). 화상회의 앱에서 실제 통화로 확인하는 일은 아직 못 했습니다.
- `screen2` 는 보기 전용입니다(Deskreen 이 터치를 넘기지 않습니다). 브라우저 디코딩 지연이 있습니다.
- `phone-home` 은 One UI 런처의 라벨과 resource-id 에 기대므로 런처가 바뀌면 깨질 수 있습니다. `ls`·`pull` 외의 쓰기 명령은 CLI 형태로는 충분히 돌려 보지 못했습니다.
- 맥과 폰이 한 쌍이라는 전제입니다. 맥은 여러 폰과 페어링할 수 있지만 맥 → 폰 전송은 가장 최근에 페어링한 폰으로만 갑니다. 폰은 맥 하나와만 페어링합니다.
- **12월에 넣은 기능은 아직 실기에서 확인하지 않았습니다.** 페어링(QR·Keystore), 알림 답장·삭제 동기화, 파일 이어받기, 클립보드 이미지, **맥에서 열기**, 배터리, 미디어, 벨, 사진·동영상, 통화(바로 걸기, 수신 중 알림 닫기 = 거절 포함), 앱 스킴 열기는 빌드, JVM·파이썬 테스트, `scripts/e2e.sh` 까지만 확인했습니다. 폰에서 볼 항목과 방법은 [docs/VERIFY.md](docs/VERIFY.md) 에 있습니다.
- alerter 는 답장 칸과 버튼을 한 알림에 같이 보여 주지 못합니다. 그래서 답장 칸이 있는 알림은 맥에서 답장 칸만 보입니다. 맥 알림은 대화(알림 key)마다 따로 뜨고, 앱 하나에 3개·전체 20개까지만 남습니다(`server/macnotify.py` 의 `PER_APP`·`MAX_LIVE`). `clipd` 가 다시 시작되면 떠 있던 맥 알림에 반응해도 폰으로 가지 않습니다.
- **삼성 다이얼러에서 받기·거절이 되는지는 실기로 확인하지 않았습니다.** CallStyle 알림(Android 12+ 표준)이면 버튼 이름을 보지 않고 알림이 알려 주는 받기·거절·끊기 동작을 그대로 씁니다. CallStyle 이 아닌 통화 알림은 버튼 이름으로 동작을 고르는데, 삼성 다이얼러의 실제 이름이 규칙(**응답**·**거절**·**종료** 등, `extras/Calls.kt` 의 `labelKind`)과 다르면 맥 알림에 버튼이 빠지거나 `phone-call answer` 가 "누를 통화가 없다"로 끝납니다. 이름이 다르면 `labelKind` 목록에 넣고 `CallsTest` 에 한 줄 더하면 됩니다.
- **맥에서 열기**의 앱 스킴은 그 앱이 주소를 받아 무엇을 하는지에 따라 위험이 다릅니다. ClipBridge 는 파일·코드·디스크·시스템 설정을 여는 스킴만 막고, 나머지는 설정에 넣은 대로 엽니다. 회의 참가 주소처럼 맥에서 바로 무언가를 시작하는 앱 주소도 있으니 쓰는 앱만 넣으세요.
- 맥에서 **전화 걸기**는 화면이 꺼져 있거나 **다른 앱 위에 표시**가 꺼져 있으면 바로 걸지 못하고 알림이 뜹니다(누르면 걸립니다). **전화 걸기** 권한이 없으면 다이얼러에 번호만 채웁니다. 긴급 번호는 Android 가 바로 걸기를 막고 다이얼러로 엽니다.
- 미디어 목록의 앱 이름은 Android 11+ 의 패키지 공개 범위 때문에 앱에 따라 패키지 이름으로 나올 수 있습니다.
- 배터리 보고는 폰 수신 서버(포그라운드 서비스)가 떠 있는 동안만 갑니다. 서비스가 꺼져 있으면 맥에는 마지막 값만 남습니다.
- 폰 → 맥 파일은 보내기 전에 파일을 한 번 다 읽어 해시를 냅니다. 큰 동영상은 보내기 시작까지 몇 초 걸립니다.
- 폰이 `/fetch` 를 처리하는 동안(내려받는 내내) `file2phone` 은 응답을 기다립니다. 한 번에 한 파일씩 받습니다.
- 폰 온디바이스 전사(삼성 음성녹음 앱 자동화)는 이 저장소에서 뺐습니다. 별도 저장소로 공개합니다.

## 만든 과정

2026년 9월 20일부터 22일까지 Claude Code 와 사흘 동안 대부분을 만들었고, 이후 며칠에 걸쳐 앱 화면을 다시 만들고 홈 화면 정리 도구를 붙였습니다. 기억에 남는 삽질은 이렇습니다.

1. **클립보드는 읽기만 막히고 쓰기는 열려 있었습니다.** 처음에는 폰 → 맥 자동화에 매달렸다가 Android 17 에서 막힌 것을 확인했습니다. 반대로 맥 → 폰은 `setPrimaryClip` 이 포커스 없이도 되는 것을 실측하고, 폰에 작은 수신 서버를 두는 쪽으로 방향을 틀었습니다. 한쪽이 막혔다고 양쪽을 다 포기할 필요는 없었습니다.
2. **조용히 실패하는 API 가 많았습니다.** 평문 HTTP 차단, MediaStore 가 `.apk` 에 `.zip` 을 덧붙이는 동작, 백그라운드 액티비티 실행 제한은 모두 예외 없이 실패합니다. 「보냈다」를 성공으로 믿지 않고, 넣은 값을 다시 읽어 대조하는 습관이 생겼습니다.
3. **네트워크 문제는 Tailscale 로 한 번에 풀렸습니다.** 공용 Wi-Fi 의 AP 격리 때문에 무선 디버깅이 안 되던 것을, Tailscale 을 쓰자는 제 제안으로 전환하면서 해결했습니다. 그 뒤로는 어느 망에 있든 주소가 같습니다.
4. **맥 셸 스크립트의 조용한 실패.** macOS 의 BSD grep 은 `\s` 를 모르고, `set -e` 아래에서 `var=$(grep …)` 가 매치 없이 끝나면 스크립트가 아무 말 없이 종료됩니다. 한동안 핫스팟 연결이 안 되는 원인을 네트워크에서 찾았는데 실제 원인은 이것이었습니다.

그 밖에 쓴 것: 보조 모니터용 Wi-Fi 를 2.4GHz 에서 5GHz 로 옮기자 평균 ping 이 17.6ms 에서 11.9ms 로 줄었습니다.

## 홍보 영상

<!-- VIDEO:START -->
### 홍보 영상

[![홍보 영상 미리보기 — 누르면 전체 영상(가로 16:9, 65초)이 재생됩니다](docs/images/video-preview.webp)](https://pub-81d14e6ebfb841109968e9c0ee057d1b.r2.dev/android-mac-lab/videos/clipbridge/clipbridge_16x9.mp4)

▶ [가로 16:9 · 65초](https://pub-81d14e6ebfb841109968e9c0ee057d1b.r2.dev/android-mac-lab/videos/clipbridge/clipbridge_16x9.mp4) · ▶ [세로 9:16 · 64초](https://pub-81d14e6ebfb841109968e9c0ee057d1b.r2.dev/android-mac-lab/videos/clipbridge/clipbridge_9x16.mp4) — 영상 속 화면은 설명용 목업이고, 책상 사진은 AI로 만든 배경입니다.
<!-- VIDEO:END -->

## 관련 프로젝트

- 허브: https://github.com/joonlab/android-mac-lab — 폴드8 ↔ 맥 연동 실험 전체 목록

## 라이선스

MIT — [LICENSE](LICENSE). 앱에 들어 있는 Pretendard 글꼴은 SIL Open Font License 1.1 입니다([third_party/Pretendard-OFL.txt](third_party/Pretendard-OFL.txt)). 페어링 QR 읽기 코드 두 파일은 Unison(MIT)의 구조를 따랐고, 알림 답장과 파일 이어받기는 Unison 의 구조를 참고해 새로 썼습니다. 자세한 내용은 [NOTICE](NOTICE).
