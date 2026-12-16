#!/usr/bin/env python3
"""
clipd — 폰에서 보낸 텍스트를 맥 클립보드에 넣는 수신 서버.

Tailscale 인터페이스에만 바인딩한다. tailnet 밖에서는 포트 자체가 안 보인다.
폰 앱(ClipBridge)이 공유 시트로 받은 텍스트를 여기로 POST 한다.

설정은 ~/.config/clipbridge/clipbridge.env (config.example.env 참고) 또는 환경변수로 준다.
GET /health 를 뺀 모든 엔드포인트는 X-ClipBridge-Token 헤더를 요구한다. 토큰은 헤더로만 받는다.
URL 쿼리(?token=)는 브라우저 기록·프록시 로그·Referer 에 남으므로 받지 않는다.
헤더를 직접 붙일 수 없는 폰 브라우저(APK 받기)는 HTTP Basic 인증 창에 토큰을 넣는다(Authorization 헤더).

폰은 페어링(POST /pair, server/pairing.py)으로 받은 기기별 토큰을 쓴다. 설정 파일의 CLIPBRIDGE_TOKEN 은
맥 쪽 CLI 와 APK 받기 페이지가 쓰고, 기기 토큰도 같은 헤더로 통한다.

시험용: CLIPBRIDGE_FAKE_MAC=1 이면 pbcopy·pbpaste·맥 알림 대신 STATE_DIR 안의 파일을 쓴다.
"""
import base64
import http.server
import hashlib
import hmac
import json
import re
import os
import shutil
import subprocess
import sys
import threading
import time
import datetime
import socket
import urllib.parse
import urllib.request
import urllib.error
import stat

sys.path.insert(0, os.path.dirname(os.path.realpath(__file__)))
import pairing  # noqa: E402  (같은 폴더의 server/pairing.py)
import macnotify  # noqa: E402  (같은 폴더의 server/macnotify.py)
import transfer  # noqa: E402  (같은 폴더의 server/transfer.py — 이어받기 파일 전송)

PORT = 8787
HERE = os.path.dirname(os.path.realpath(__file__))
REPO = os.path.dirname(HERE)


def load_config():
    """~/.config/clipbridge/clipbridge.env 의 KEY=VALUE 를 읽는다. 환경변수가 있으면 그쪽이 이긴다."""
    path = os.environ.get("CLIPBRIDGE_CONFIG",
                          os.path.expanduser("~/.config/clipbridge/clipbridge.env"))
    cfg = {}
    try:
        with open(path) as f:
            for line in f:
                line = line.strip()
                if not line or line.startswith("#") or "=" not in line:
                    continue
                k, v = line.split("=", 1)
                k = k.replace("export ", "").strip()
                v = v.strip().strip('"').strip("'").replace("$HOME", os.path.expanduser("~"))
                cfg[k] = v
    except FileNotFoundError:
        pass
    cfg.update({k: v for k, v in os.environ.items() if k.startswith("CLIPBRIDGE_")})
    return cfg


CFG = load_config()

# ── 맥 → 폰 (2026-09-21 추가) ────────────────────────────────────────────────
# Android 의 "포커스 있는 앱만" 제약은 읽기에만 걸린다. 쓰기(setPrimaryClip)는
# 포커스를 요구하지 않아서, 이 방향은 완전 자동이 된다(실측). 폰의 ClipBridge
# 수신 서버로 밀어 넣는다 — adb 는 절전에 끊기므로 쓰지 않는다.
PHONE_HOST = CFG.get("CLIPBRIDGE_PHONE_HOST", "")   # 폰의 Tailscale 주소
PHONE_PORT = 8788
# 맥 쪽 토큰. CLI 와 APK 받기 페이지가 쓴다. 폰은 페어링으로 받은 기기 토큰을 쓴다(PAIRS).
TOKEN = CFG.get("CLIPBRIDGE_TOKEN", "")
# 페어링 대기 기록·기기 목록(설정 파일과 같은 폴더, 600). server/pairing.py 참고
PAIRS = pairing.PairStore(pairing.config_dir(CFG))
MAX_PUSH_CHARS = 100_000
# install.sh 는 48자(24바이트 hex)를 만든다. 이보다 짧으면 시작은 하되 경고한다.
MIN_TOKEN_CHARS = 32
CLIPWATCH = os.path.join(HERE, "clipwatch")

# 실행 중 생기는 상태·로그는 저장소 밖에 둔다 — 로그에는 사적인 흔적이 남는다.
STATE_DIR = CFG.get("CLIPBRIDGE_STATE_DIR") or os.path.expanduser("~/.local/state/clipbridge")
WATCH_STATE = os.path.join(STATE_DIR, "watch.state")
NOTIFY_FILTER = os.path.join(STATE_DIR, "notify-filter.json")
NOTIFY_STATS = os.path.join(STATE_DIR, "notify-stats.json")
BATTERY_STATE = os.path.join(STATE_DIR, "phone-battery.json")
LOG = os.path.join(STATE_DIR, "clipd.log")

# 폰에서 보낸 파일이 떨어지는 곳.
INBOX = CFG.get("CLIPBRIDGE_INBOX") or os.path.expanduser("~/ClipBridge-inbox")
# 이어받기 업로드(PUT /files/<id>)의 .part 와 받은 기록. server/transfer.py
UPLOADS = transfer.Uploads(INBOX, STATE_DIR)

# 클립보드 이미지(PNG) 한 장의 상한. 폰 앱(MacApi.MAX_CLIP_IMAGE_BYTES)과 같은 값이다.
MAX_CLIP_IMAGE_BYTES = 10 * 1024 * 1024
PNG_MAGIC = b"\x89PNG\r\n\x1a\n"
# 폰 «맥에서 열기» URL 길이 상한
MAX_OPEN_URL = 4096

# «맥에서 열기»가 늘 여는 스킴. 그 밖의 앱 스킴은 설정 CLIPBRIDGE_OPEN_SCHEMES(쉼표 목록)에 넣은 것만 연다.
OPEN_ALWAYS = ("http", "https")
# 설정과 무관하게 열지 않는 스킴. 맥에서 파일을 열거나, 코드·스크립트를 돌리거나, 디스크를 붙이거나,
# 시스템 설정을 바꿀 수 있는 것들이다. 폰 앱 UrlPick.BLOCKED 와 같은 목록이다(test_transfer 가 맞춰 본다).
OPEN_BLOCKED = frozenset({
    "file", "javascript", "vbscript", "data", "blob", "about", "view-source",
    "vscode", "vscode-insiders", "vscodium", "cursor", "windsurf", "idea", "jetbrains", "subl", "txmt", "mvim",
    "x-man-page", "help", "applescript", "shortcuts", "workflow", "automator", "terminal", "ssh", "telnet",
    "smb", "afp", "nfs", "ftp", "ftps", "sftp", "webdav", "dav", "vnc", "rdp",
    "raycast", "alfred", "kmtrigger", "keyboardmaestro", "hammerspoon", "btt", "x-callback-url",
    "intent", "content", "android-app", "itms-services",
})
# 접두어로 막는 스킴(같은 계열 이름이 많은 것): x-apple.systempreferences·x-apple-helpbook·ms-settings 등
OPEN_BLOCKED_PREFIXES = ("x-apple", "ms-", "vscode", "jetbrains")
_SCHEME = re.compile(r"[a-z][a-z0-9+.\-]{0,31}")


def open_scheme_blocked(scheme):
    s = (scheme or "").lower()
    return s in OPEN_BLOCKED or s.startswith(OPEN_BLOCKED_PREFIXES)


def parse_open_schemes(raw):
    """CLIPBRIDGE_OPEN_SCHEMES 값 → (열 스킴 tuple, 버린 것 list). http·https 는 늘 열므로 넣지 않는다.

    이름 꼴이 아니거나(«zoommtg://» 처럼 :// 를 붙인 것도 이름만 남긴다) 막는 목록에 든 것은 버린다."""
    keep, dropped = [], []
    for part in (raw or "").split(","):
        name = part.strip().lower()
        if name.endswith("://"):
            name = name[:-3]
        elif name.endswith(":"):
            name = name[:-1]
        if not name or name in OPEN_ALWAYS:
            continue
        if not _SCHEME.fullmatch(name) or open_scheme_blocked(name):
            dropped.append(name)
        elif name not in keep:
            keep.append(name)
    return tuple(keep), dropped


OPEN_SCHEMES, _OPEN_DROPPED = parse_open_schemes(CFG.get("CLIPBRIDGE_OPEN_SCHEMES", ""))

# adb 가 끊겨도 앱을 폰에 넣을 수 있게, APK 를 HTTP 로 제공한다.
# 폰 브라우저에서 http://<맥 주소>:8787/ 을 열고, 인증 창의 비밀번호 칸에 토큰을 넣는다(사용자 이름은 아무거나).
APKS = {
    "clipbridge": os.path.join(REPO, "android/app/build/outputs/apk/debug/app-debug.apk"),
}


def pick_tailscale_ip(ifconfig_text):
    """ifconfig 출력에서 100.64/10 (CGNAT, Tailscale 대역) IPv4 를 고른다. 없으면 None.

    None 일 때 모든 인터페이스(0.0.0.0)로 여는 폴백은 두지 않는다. 호출 쪽이 시작을 거절한다."""
    for line in ifconfig_text.splitlines():
        parts = line.strip().split()
        if len(parts) < 2 or parts[0] != "inet":
            continue
        octets = parts[1].split(".")
        if len(octets) != 4 or not all(o.isdigit() and int(o) <= 255 for o in octets):
            continue
        if octets[0] == "100" and 64 <= int(octets[1]) <= 127:      # CGNAT 대역만
            return parts[1]
    return None


# 시험용 열기 주소(scripts/e2e.sh). 가짜 백엔드(CLIPBRIDGE_FAKE_MAC=1)일 때, 루프백 주소에만 연다.
TEST_LOOPBACK = ("127.0.0.1",)


def test_listen_addr(cfg):
    """CLIPBRIDGE_TEST_LISTEN=127.0.0.1:<포트>(0 이면 임의 포트) 을 (주소, 포트) 로. 없으면 None.

    진짜 클립보드를 쓰는 상태(FAKE_MAC 아님)나 루프백이 아닌 주소면 ValueError — 시험 설정으로
    Tailscale 바깥에 열리는 일을 막는다."""
    raw = cfg.get("CLIPBRIDGE_TEST_LISTEN", "").strip()
    if not raw:
        return None
    if cfg.get("CLIPBRIDGE_FAKE_MAC", "") in ("", "0"):
        raise ValueError("CLIPBRIDGE_TEST_LISTEN 은 CLIPBRIDGE_FAKE_MAC=1 과 함께만 쓴다")
    host, _, port = raw.rpartition(":")
    if host not in TEST_LOOPBACK:
        raise ValueError(f"CLIPBRIDGE_TEST_LISTEN 은 루프백 주소만 받는다: {host!r}")
    if not port.isdigit() or not 0 <= int(port) <= 65535:
        raise ValueError(f"CLIPBRIDGE_TEST_LISTEN 포트가 잘못됐다: {port!r}")
    return host, int(port)


def test_phone_port(cfg):
    """CLIPBRIDGE_TEST_PHONE_PORT=<포트> 를 int 로. 없으면 None.

    scripts/e2e.sh 가 JVM 에 띄운 폰 서버(PhoneHttpCore, 127.0.0.1 임의 포트)로 맥→폰 요청을 보낼 때 쓴다.
    시험 모드(CLIPBRIDGE_TEST_LISTEN)이고 폰 주소(CLIPBRIDGE_PHONE_HOST)가 루프백일 때만 받는다. 아니면 ValueError."""
    raw = cfg.get("CLIPBRIDGE_TEST_PHONE_PORT", "").strip()
    if not raw:
        return None
    if not cfg.get("CLIPBRIDGE_TEST_LISTEN", "").strip():
        raise ValueError("CLIPBRIDGE_TEST_PHONE_PORT 는 CLIPBRIDGE_TEST_LISTEN(시험 모드)과 함께만 쓴다")
    if cfg.get("CLIPBRIDGE_PHONE_HOST", "") not in TEST_LOOPBACK:
        raise ValueError("CLIPBRIDGE_TEST_PHONE_PORT 는 CLIPBRIDGE_PHONE_HOST 가 루프백일 때만 쓴다")
    if not raw.isdigit() or not 1 <= int(raw) <= 65535:
        raise ValueError(f"CLIPBRIDGE_TEST_PHONE_PORT 가 잘못됐다: {raw!r}")
    return int(raw)


def tailscale_ip():
    """utun 중 100.64/10 (CGNAT, Tailscale 대역) 주소를 찾는다."""
    out = subprocess.run(["ifconfig"], capture_output=True, text=True).stdout
    return pick_tailscale_ip(out)


# ── 맥 클립보드·알림 백엔드 ─────────────────────────────────────────────────
# 시험 때는 진짜 클립보드·알림센터를 건드리지 않도록 파일로 바꾼다.
FAKE_MAC = CFG.get("CLIPBRIDGE_FAKE_MAC", "") not in ("", "0")
FAKE_CLIPBOARD = os.path.join(STATE_DIR, "fake-clipboard.txt")
FAKE_NOTIFY = os.path.join(STATE_DIR, "fake-notify.jsonl")
FAKE_CLIPBOARD_IMAGE = os.path.join(STATE_DIR, "fake-clipboard.png")
FAKE_OPEN = os.path.join(STATE_DIR, "fake-open.jsonl")


def mac_paste():
    if FAKE_MAC:
        try:
            with open(FAKE_CLIPBOARD, encoding="utf-8") as f:
                return f.read()
        except FileNotFoundError:
            return ""
    return subprocess.run(["pbpaste"], capture_output=True, text=True).stdout


def mac_copy(text):
    if FAKE_MAC:
        with open(FAKE_CLIPBOARD, "w", encoding="utf-8") as f:
            f.write(text)
        return
    subprocess.run(["pbcopy"], input=text, text=True)


def mac_copy_image(png):
    """PNG 를 맥 클립보드에 넣는다. 다른 앱에서 붙여 넣으면 이미지로 들어간다."""
    if FAKE_MAC:
        with open(FAKE_CLIPBOARD_IMAGE, "wb") as f:
            f.write(png)
        return True
    tmp = os.path.join(STATE_DIR, "clip-in.png")
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "wb") as f:
        f.write(png)
    try:
        r = subprocess.run(["osascript", "-e",
                            f"set the clipboard to (read (POSIX file {_as_str(tmp)}) as «class PNGf»)"],
                           capture_output=True, timeout=10)
        return r.returncode == 0
    except Exception:   # noqa: BLE001
        return False
    finally:
        try:
            os.remove(tmp)
        except OSError:
            pass


def check_open_url(raw, schemes=None):
    """폰 «맥에서 열기»로 온 URL 을 검사한다. 공백·제어 문자가 없어야 하고, 스킴은 다음 규칙을 따른다.

    - http·https: 늘 연다. 호스트가 있어야 한다.
    - schemes(기본은 설정 CLIPBRIDGE_OPEN_SCHEMES)에 든 앱 스킴(zoommtg·slack 등): 스킴 뒤에 내용이 있어야 한다.
    - file:·javascript:·vscode: 등 OPEN_BLOCKED: 설정과 무관하게 "blocked scheme".
    - 그 밖: "scheme not allowed".
    통과하면 앞뒤 공백을 뺀 URL, 아니면 ValueError(이유)."""
    if schemes is None:
        schemes = OPEN_SCHEMES
    url = (raw or "").strip()
    if not url:
        raise ValueError("empty")
    if len(url) > MAX_OPEN_URL:
        raise ValueError("too long")
    if any(c.isspace() or ord(c) < 0x20 or ord(c) == 0x7f for c in url):
        raise ValueError("bad characters")
    head, sep, rest = url.partition(":")
    scheme = head.lower()
    if not sep or not _SCHEME.fullmatch(scheme):
        raise ValueError("no scheme")
    if open_scheme_blocked(scheme):
        raise ValueError("blocked scheme")
    if scheme in OPEN_ALWAYS:
        if not urllib.parse.urlsplit(url).hostname:
            raise ValueError("no host")
        return url
    if scheme not in {s.lower() for s in schemes} or open_scheme_blocked(scheme):
        raise ValueError("scheme not allowed")
    if not rest.strip("/"):
        raise ValueError("empty")
    return url


def open_log_target(url):
    """로그에 남길 것. http·https 는 호스트만, 앱 스킴은 스킴 이름만(주소 전체는 남기지 않는다)."""
    scheme = url.partition(":")[0].lower()
    if scheme in OPEN_ALWAYS:
        return urllib.parse.urlsplit(url).hostname
    return f"{scheme}:"



def mac_open_url(url):
    """검사를 통과한 URL 을 기본 브라우저로 연다."""
    if FAKE_MAC:
        with open(FAKE_OPEN, "a", encoding="utf-8") as f:
            f.write(json.dumps({"url": url}, ensure_ascii=False) + "\n")
        return True
    try:
        return subprocess.run(["open", url], capture_output=True, timeout=10).returncode == 0
    except Exception:   # noqa: BLE001
        return False


def _fake_notify(title, body, **extra):
    with open(FAKE_NOTIFY, "a", encoding="utf-8") as f:
        f.write(json.dumps({"title": title, "body": body, **extra}, ensure_ascii=False) + "\n")


def _warn_loose_config_mode():
    """설정 파일을 다른 사용자가 읽을 수 있으면 경고한다(토큰이 들어 있다)."""
    path = os.environ.get("CLIPBRIDGE_CONFIG",
                          os.path.expanduser("~/.config/clipbridge/clipbridge.env"))
    try:
        mode = os.stat(path).st_mode
    except FileNotFoundError:
        return
    if mode & (stat.S_IRWXG | stat.S_IRWXO):
        print(f"⚠️ {path} 권한이 {oct(mode & 0o777)} 이다 — chmod 600 을 권한다", file=sys.stderr)


def log(msg):
    stamp = datetime.datetime.now().strftime("%Y-%m-%d %H:%M:%S")
    line = f"[{stamp}] {msg}"
    print(line, flush=True)
    with open(LOG, "a") as f:
        f.write(line + "\n")


def _as_str(s):
    """AppleScript 문자열 리터럴로 안전하게 — 파일명에 따옴표가 있어도 스크립트가 깨지지 않게."""
    return '"' + str(s).replace("\\", "\\\\").replace('"', '\\"') + '"'


def notify(title, body):
    """맥 알림센터로 알린다 — 파일이 조용히 쌓이면 온 줄도 모른다."""
    if FAKE_MAC:
        _fake_notify(title, body)
        return
    try:
        subprocess.run([
            "osascript", "-e",
            f'display notification {_as_str(body)} with title "ClipBridge" subtitle {_as_str(title)}'
        ], capture_output=True, timeout=5)
    except Exception:
        pass


# ── 맥 → 폰 전송 ────────────────────────────────────────────────────────────

class Suppressor:
    """폰에서 받아 맥 클립보드에 넣은 값을 잠시 기억해, clipwatch 가 그 변경을 다시 폰으로 보내지 않게 한다.

    요청 처리 스레드(ThreadingHTTPServer)와 clipwatch 를 읽는 스레드가 같이 쓰므로 Lock 으로 감싼다.
    폰이 거의 동시에 두 번 보내도 둘 다 걸러지게 한 칸이 아니라 최근 MAX 개를 TTL 초 동안 둔다.
    take(v) 는 v 가 있으면 하나를 지우고 True 다(한 번 받은 값은 한 번만 거른다).
    """
    MAX = 16
    TTL = 15.0

    def __init__(self, clock=time.monotonic):
        self._lock = threading.Lock()
        self._items = []        # [(값, 넣은 시각)] 오래된 순
        self._clock = clock

    def _expire(self, now):
        self._items = [(v, t) for v, t in self._items if now - t < self.TTL][-self.MAX:]

    def add(self, value):
        with self._lock:
            now = self._clock()
            self._expire(now)
            self._items.append((value, now))
            self._items = self._items[-self.MAX:]

    def take(self, value):
        with self._lock:
            self._expire(self._clock())
            for i, (v, _) in enumerate(self._items):
                if v == value:
                    del self._items[i]
                    return True
            return False

    def pending(self):
        """지금 기억하고 있는 값(시험용)"""
        with self._lock:
            self._expire(self._clock())
            return [v for v, _ in self._items]

    def clear(self):
        with self._lock:
            self._items = []


# 폰에서 받아 pbcopy 한 텍스트. 그대로 되돌려 보내지 않기 위한 표시.
_SUPPRESS = Suppressor()
# 폰에서 받아 맥 클립보드에 넣은 이미지의 SHA-256. 같은 이유로 되돌려 보내지 않는다.
_SUPPRESS_IMAGE = Suppressor()
# 마지막 전송 성공 여부. 상태가 바뀔 때만 로그한다(끊겨 있으면 로그가 폭주한다).
_phone_ok = None


def watch_enabled():
    """기본은 켜짐. 파일이 있으면 그 값을 따른다."""
    try:
        with open(WATCH_STATE) as f:
            return f.read().strip() != "off"
    except FileNotFoundError:
        return True


def set_watch(on):
    with open(WATCH_STATE, "w") as f:
        f.write("on" if on else "off")


def phone_post(path, data, content_type, timeout=4):
    """폰 수신 서버로 POST 한다. (HTTP 상태, 응답 JSON 또는 None). 연결이 안 되면 예외를 그대로 낸다."""
    # 페어링한 폰이 있으면 그 기기 토큰으로, 주소는 설정값이 우선이고 없으면 페어링 때 본 주소
    host, token = pairing.phone_target(PAIRS, PHONE_HOST, TOKEN)
    if not host:
        raise ConnectionError("폰 주소 없음(CLIPBRIDGE_PHONE_HOST 또는 페어링)")
    req = urllib.request.Request(
        f"http://{host}:{PHONE_PORT}{path}",
        data=data,
        headers={
            "X-ClipBridge-Token": token,
            "Content-Type": content_type,
        },
        method="POST",
    )
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            status, raw = r.status, r.read()
    except urllib.error.HTTPError as e:
        status, raw = e.code, e.read()
    try:
        return status, json.loads(raw.decode("utf-8"))
    except (UnicodeDecodeError, json.JSONDecodeError):
        return status, None


def push_to_phone(text):
    """폰 클립보드에 넣는다. (성공여부, 메시지)"""
    global _phone_ok
    if not text:
        return False, "빈 텍스트"
    if len(text) > MAX_PUSH_CHARS:
        return False, f"너무 김 ({len(text)}자 > {MAX_PUSH_CHARS})"
    if not pairing.phone_target(PAIRS, PHONE_HOST, TOKEN)[0]:
        return False, "폰 주소 없음(CLIPBRIDGE_PHONE_HOST 또는 페어링)"
    try:
        status, _ = phone_post("/clip", text.encode("utf-8"), "text/plain; charset=utf-8")
        if status != 200:
            raise ConnectionError(f"HTTP {status}")
        if _phone_ok is False:
            log("폰 연결 회복 — 맥→폰 전송 재개")
        _phone_ok = True
        return True, "ok"
    except Exception as e:
        if _phone_ok is not False:
            log(f"⚠️ 폰에 못 보냄 ({type(e).__name__}) — ClipBridge 수신 서버·Tailscale 확인")
        _phone_ok = False
        return False, f"{type(e).__name__}: {e}"


def push_image_to_phone(png):
    """PNG 를 폰 클립보드에 넣는다(폰 POST /clip-image). (성공여부, 메시지)"""
    global _phone_ok
    if not png.startswith(PNG_MAGIC):
        return False, "PNG 가 아님"
    if len(png) > MAX_CLIP_IMAGE_BYTES:
        return False, f"너무 큼 ({len(png)} > {MAX_CLIP_IMAGE_BYTES} 바이트)"
    if not pairing.phone_target(PAIRS, PHONE_HOST, TOKEN)[0]:
        return False, "폰 주소 없음(CLIPBRIDGE_PHONE_HOST 또는 페어링)"
    try:
        status, reply = phone_post("/clip-image", png, "image/png", timeout=15)
        if status != 200:
            raise ConnectionError(f"HTTP {status} {(reply or {}).get('error', '')}".strip())
        _phone_ok = True
        return True, "ok"
    except Exception as e:   # noqa: BLE001
        if _phone_ok is not False:
            log(f"⚠️ 폰에 이미지를 못 보냄 ({type(e).__name__})")
        return False, f"{type(e).__name__}: {e}"


# ── 폰 알림 → 맥 ────────────────────────────────────────────────────────────
# 기본은 «다 보여주되 소음만 뺀다». 어느 앱이 시끄러운지는 써 보기 전에는 모르므로,
# 앱별 차단은 쓰면서 늘린다(phone-notify deny <pkg>). 통계를 남기는 이유가 그것이다.
# ── 폰 배터리 ───────────────────────────────────────────────────────────────

BATTERY_PLUGGED = ("ac", "usb", "wireless", "dock", "none")


def _battery_low_threshold():
    try:
        return max(0, min(100, int(CFG.get("CLIPBRIDGE_BATTERY_LOW", "15"))))
    except ValueError:
        return 15


BATTERY_LOW = _battery_low_threshold()


def clean_battery(ev):
    """폰이 보낸 POST /battery 본문을 검사한다. 맞으면 {level, charging, plugged, temp_c}, 아니면 None."""
    if not isinstance(ev, dict):
        return None
    level, charging, plugged = ev.get("level"), ev.get("charging"), ev.get("plugged")
    temp = ev.get("temp_c")
    if not isinstance(level, int) or isinstance(level, bool) or not 0 <= level <= 100:
        return None
    if not isinstance(charging, bool) or plugged not in BATTERY_PLUGGED:
        return None
    if temp is not None:
        if isinstance(temp, bool) or not isinstance(temp, (int, float)) or not -40 <= temp <= 100:
            return None
        temp = round(float(temp), 1)
    return {"level": level, "charging": charging, "plugged": plugged, "temp_c": temp}


def read_battery():
    """마지막으로 받은 배터리 상태(received_at 포함). 없으면 None."""
    try:
        with open(BATTERY_STATE, encoding="utf-8") as f:
            d = json.load(f)
        return d if isinstance(d, dict) and isinstance(d.get("received_at"), int) else None
    except (FileNotFoundError, json.JSONDecodeError, OSError):
        return None


def record_battery(state):
    """받은 상태를 저장하고, 충전 중이 아닌데 BATTERY_LOW 이하로 «내려왔을 때» 한 번 알린다. 알렸으면 True."""
    prev = read_battery()
    data = dict(state, received_at=int(time.time()))
    tmp = BATTERY_STATE + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(data, f, ensure_ascii=False)
    os.replace(tmp, BATTERY_STATE)
    was_low = prev is not None and isinstance(prev.get("level"), int) and prev["level"] <= BATTERY_LOW
    low = (BATTERY_LOW > 0 and not state["charging"] and state["level"] <= BATTERY_LOW
           and not (was_low and not prev.get("charging")))
    if low:
        notify(f"폰 배터리 {state['level']}%", "충전기를 연결해 주세요")
        log(f"폰 배터리 부족 알림 {state['level']}%")
    return low


NOTIFY_DEFAULT_DENY = [
    "com.android.systemui",
    "com.samsung.android.lool",          # 디바이스 케어
    "com.sec.android.daemonapp",         # 날씨 위젯
    "com.google.android.gms",            # Play 서비스
    "android",                           # 시스템(USB 디버깅 연결 등)
]


def notify_filter():
    try:
        with open(NOTIFY_FILTER) as f:
            cfg = json.load(f)
    except (FileNotFoundError, json.JSONDecodeError):
        cfg = {}
    cfg.setdefault("enabled", True)
    cfg.setdefault("mode", "deny")          # deny: 목록만 막는다 / allow: 목록만 통과
    cfg.setdefault("apps", list(NOTIFY_DEFAULT_DENY))
    return cfg


def save_notify_filter(cfg):
    with open(NOTIFY_FILTER, "w") as f:
        json.dump(cfg, f, ensure_ascii=False, indent=2)


def bump_notify_stat(pkg, app, blocked):
    """어느 앱이 얼마나 오는지 세어 둔다 — 차단 목록을 짤 근거가 된다."""
    try:
        with open(NOTIFY_STATS) as f:
            st = json.load(f)
    except (FileNotFoundError, json.JSONDecodeError):
        st = {}
    e = st.setdefault(pkg, {"app": app, "count": 0, "blocked": 0, "last": ""})
    e["app"] = app or e.get("app", pkg)
    e["count"] += 1
    if blocked:
        e["blocked"] += 1
    e["last"] = datetime.datetime.now().strftime("%m-%d %H:%M")
    with open(NOTIFY_STATS, "w") as f:
        json.dump(st, f, ensure_ascii=False, indent=2)


# 맥 알림을 띄우는 도구. alerter 가 있으면 답장 칸·버튼을 쓰고 결과를 폰으로 돌려보낸다(server/macnotify.py).
# 시험(FAKE_MAC) 때는 CLIPBRIDGE_ALERTER 로 가짜 alerter 를 직접 준 경우에만 쓴다.
if FAKE_MAC:
    ALERTER = CFG.get("CLIPBRIDGE_ALERTER") or None
else:
    ALERTER = macnotify.find_tool("alerter", macnotify.ALERTER_CANDIDATES, CFG.get("CLIPBRIDGE_ALERTER", ""))
TERMINAL_NOTIFIER = None if FAKE_MAC else macnotify.find_tool("terminal-notifier", macnotify.TN_CANDIDATES)

# 맥 알림에서 한 일 → 폰 수신 서버 경로
ALERT_PATHS = {"reply": "/notify/reply", "action": "/notify/action", "dismiss": "/notify/dismiss",
               "click": "/notify/open"}


def alert_request(key, result):
    """alerter 결과를 폰으로 보낼 (경로, 본문 dict) 로 바꾼다. 보낼 것이 없으면 None."""
    kind = result.get("kind")
    if kind == "reply":
        return ALERT_PATHS[kind], {"key": key, "text": result["text"]}
    if kind == "action":
        return ALERT_PATHS[kind], {"key": key, "index": result["index"]}
    if kind in ("dismiss", "click"):
        return ALERT_PATHS[kind], {"key": key}
    return None


def open_hint(reply):
    """POST /notify/open 성공 응답을 보고, 폰 화면이 안 보일 수 있으면 맥에 띄울 안내 한 줄. 없으면 None."""
    if not isinstance(reply, dict):
        return None
    if reply.get("locked") is True:
        return "폰 잠금을 풀어야 그 알림 화면이 보입니다"
    if reply.get("direct") is False:
        return "폰에서 ClipBridge 의 «다른 앱 위에 표시»를 허용해야 화면이 바로 열립니다"
    return None


def send_alert_result(key, result):
    """맥 알림에서 답장·버튼·닫기를 하면 폰 알림에 같은 일을 시킨다. (성공여부, error)"""
    req = alert_request(key, result)
    if not req:
        return False, "nothing"
    path, body = req
    try:
        status, reply = phone_post(path, json.dumps(body, ensure_ascii=False).encode("utf-8"),
                                   "application/json; charset=utf-8")
    except Exception as e:   # noqa: BLE001
        log(f"⚠️ 알림 {result['kind']} 을 폰에 못 보냄 ({type(e).__name__})")
        return False, type(e).__name__
    ok = status == 200 and bool(reply and reply.get("ok"))
    err = None if ok else ((reply or {}).get("error") or f"HTTP {status}")
    # 답장 글은 로그에 남기지 않는다
    log(f"🔔 맥 → 폰 알림 {result['kind']} {'ok' if ok else err}")
    if result["kind"] == "click":
        hint = open_hint(reply) if ok else (
            "폰에 그 알림이 이미 없습니다" if err == "gone" else
            "눌러서 열 화면이 없는 알림입니다" if err == "no_intent" else None)
        if hint:
            notify("폰 알림 열기", hint)
    return ok, err


ALERTS = macnotify.AlertCenter(ALERTER, send_alert_result, log) if ALERTER else None


# ── 통화(폰 다이얼러 알림) ─────────────────────────────────────────────────
# 폰 앱이 통화 알림을 읽어 상태가 바뀔 때 POST /call 로 보낸다. 수신 중이면 받기·거절, 통화 중이면 끊기 버튼이
# 있는 맥 알림을 띄우고, 누르면 폰 POST /call/action 으로 돌려보낸다. 수신 중인 통화 알림을 닫으면(@CLOSED) 거절로
# 보낸다. 통화 중·끝난 통화의 알림을 닫는 것은 아무것도 보내지 않는다(닫기가 끊기로 읽히면 안 된다).
# 본문 누르기·시간 지나 사라짐도 아무것도 보내지 않는다. 이름·번호는 로그에 남기지 않는다.

CALL_STATES = ("ringing", "active", "ended")
CALL_ACTIONS = ("answer", "decline", "hang_up")
CALL_LABELS = {"answer": "받기", "decline": "거절", "hang_up": "끊기"}
CALL_TEXT = {"ringing": "전화가 왔어요", "active": "통화 중"}
CALL_APP = "전화"

# key → 맥 알림 버튼 순서대로의 동작(alerter 결과의 위치를 동작으로 되돌릴 때 쓴다)
_call_buttons = {}
# key → 마지막으로 받은 통화 상태(ringing·active). 닫기를 거절로 볼지 정할 때 쓴다
_call_state = {}
_call_lock = threading.Lock()


def clean_call(ev):
    """폰이 보낸 POST /call 본문을 검사한다. 맞으면 정리한 dict, 아니면 None."""
    if not isinstance(ev, dict):
        return None
    key, pkg, state = ev.get("key"), ev.get("pkg"), ev.get("state")
    if not isinstance(key, str) or not 0 < len(key) <= 512:
        return None
    if not isinstance(pkg, str) or len(pkg) > 255 or state not in CALL_STATES:
        return None
    out = {"key": key, "pkg": pkg, "state": state}
    for k, limit in (("name", 80), ("number", 40)):
        v = ev.get(k)
        if v is not None and (not isinstance(v, str) or len(v) > limit):
            return None
        out[k] = v.strip() if isinstance(v, str) and v.strip() else None
    acts = ev.get("actions", [])
    if not isinstance(acts, list) or any(a not in CALL_ACTIONS for a in acts):
        return None
    allowed = {"ringing": ("answer", "decline"), "active": ("hang_up",), "ended": ()}[state]
    out["actions"] = [a for a in CALL_ACTIONS if a in acts and a in allowed]
    return out


def call_alert(call):
    """맥 알림에 띄울 (제목, 본문, 버튼 목록). 버튼은 [{"index": 위치, "title": 이름}]."""
    who = call["name"] or call["number"] or "모르는 번호"
    actions = [{"index": i, "title": CALL_LABELS[a]} for i, a in enumerate(call["actions"])]
    return who, CALL_TEXT.get(call["state"], ""), actions


def call_action_request(key, result):
    """맥 통화 알림의 결과 → 폰 POST /call/action 본문. 보낼 것이 없으면 None.

    - 버튼을 누르면 그 버튼의 동작.
    - 닫기(dismiss, alerter @CLOSED)는 그 통화가 지금 수신 중이고 폰 알림에 거절이 있을 때만 거절.
      통화 중(끊기 알림)이나 이미 끝난 통화에서 닫기는 아무것도 보내지 않는다.
    - 본문 누르기·답장·시간 지나 사라짐은 아무것도 보내지 않는다.
    """
    kind = result.get("kind")
    with _call_lock:
        buttons = list(_call_buttons.get(key, []))
        state = _call_state.get(key)
    if kind == "dismiss":
        if state == "ringing" and "decline" in buttons:
            return {"key": key, "action": "decline", "by": "close"}
        return None
    if kind != "action":
        return None
    i = result.get("index")
    if not isinstance(i, int) or not 0 <= i < len(buttons):
        return None
    return {"key": key, "action": buttons[i]}


def send_call_result(key, result):
    """맥 통화 알림에서 누른 버튼을 폰에 시킨다. (성공여부, error)"""
    body = call_action_request(key, result)
    if body is None:
        return False, "nothing"
    by_close = body.pop("by", None) == "close"
    try:
        status, reply = phone_post("/call/action", json.dumps(body).encode("utf-8"),
                                   "application/json; charset=utf-8")
    except Exception as e:   # noqa: BLE001
        log(f"⚠️ 통화 {body['action']} 을 폰에 못 보냄 ({type(e).__name__})")
        return False, type(e).__name__
    ok = status == 200 and bool(reply and reply.get("ok"))
    err = None if ok else ((reply or {}).get("error") or f"HTTP {status}")
    log(f"📞 맥 → 폰 통화 {body['action']}{'(알림 닫기)' if by_close else ''} {'ok' if ok else err}")
    return ok, err


def handle_call(call):
    """POST /call 을 처리한다. 맥 알림을 띄웠으면 True."""
    key = call["key"]
    if call["state"] == "ended":
        with _call_lock:
            _call_buttons.pop(key, None)
            _call_state.pop(key, None)
        if CALL_ALERTS:
            CALL_ALERTS.remove(key)
        log("📞 통화 끝남")
        return False
    title, text, actions = call_alert(call)
    with _call_lock:
        _call_buttons[key] = list(call["actions"])
        _call_state[key] = call["state"]
    log(f"📞 통화 {call['state']}")
    if FAKE_MAC:
        _fake_notify(title, text, actions=[a["title"] for a in actions], call=call["state"])
    if CALL_ALERTS and CALL_ALERTS.show(key, call["pkg"], CALL_APP, title, text, actions):
        return True
    if FAKE_MAC:
        return True
    if call["state"] != "ringing":
        return False         # 버튼 없는 알림으로 «통화 중»까지 띄우면 소음만 된다
    notify(f"📞 {title}", text)
    return True


# 통화 알림은 따로 둔다(결과를 /call/action 으로 보낸다). 통화는 많아야 두세 건이라 상한을 작게 둔다
CALL_ALERTS = macnotify.AlertCenter(ALERTER, send_call_result, log, max_live=4, per_app=4) if ALERTER else None


def clean_actions(raw):
    """/notify 의 actions 를 검사한다. [{"index": int, "title": str}] 최대 3개, 아니면 빈 목록."""
    out = []
    if not isinstance(raw, list):
        return out
    for a in raw:
        if isinstance(a, dict) and isinstance(a.get("index"), int) and not isinstance(a.get("index"), bool) \
                and isinstance(a.get("title"), str) and a["title"].strip():
            out.append({"index": a["index"], "title": a["title"].strip()[:40]})
        if len(out) == 3:
            break
    return out


def show_mac_notification(app, title, text, pkg, key="", actions=(), reply=False):
    """alerter 가 있으면 답장·버튼이 되는 알림으로, 없으면 terminal-notifier, 그것도 없으면 osascript."""
    body = text or title
    sub = title if text else ""
    if FAKE_MAC:
        _fake_notify(app, body, actions=[a["title"] for a in actions], reply=bool(reply))
    if ALERTS:
        if ALERTS.show(key or f"{pkg}|{title}", pkg, app, title, text, actions, reply):
            return
    if FAKE_MAC:
        return
    if TERMINAL_NOTIFIER:
        try:
            subprocess.run([
                TERMINAL_NOTIFIER,
                "-title", f"📱 {app}",
                "-subtitle", sub,
                "-message", body[:400],
                "-group", f"clipbridge-{pkg}",    # 같은 앱은 갈아끼운다 — 쌓이지 않게
            ], capture_output=True, timeout=5)
            return
        except Exception:
            pass
    notify(app, (f"{title} — " if title else "") + body[:150])


# clipwatch 가 클립보드 이미지를 PNG 로 떨어뜨리는 폴더(상태 폴더 안, 700)
CLIP_IMAGE_DIR = os.path.join(STATE_DIR, "clip-images")


def handle_image_event(ev):
    """clipwatch 의 이미지 이벤트 {"image": <PNG 경로>} 또는 {"image_too_big": <바이트>} 를 처리한다.
    PNG 파일은 읽은 뒤 지운다. 내용은 로그에 남기지 않는다."""
    if "image_too_big" in ev:
        log(f"🖼 맥 클립보드 이미지가 {ev['image_too_big']} 바이트로 상한을 넘어 폰으로 보내지 않음")
        return
    path = ev.get("image", "")
    # clipwatch 가 쓴 폴더 안의 파일만 읽는다
    if os.path.dirname(os.path.realpath(path)) != os.path.realpath(CLIP_IMAGE_DIR):
        return
    try:
        with open(path, "rb") as f:
            png = f.read(MAX_CLIP_IMAGE_BYTES + 1)
    except OSError:
        return
    finally:
        try:
            os.remove(path)
        except OSError:
            pass
    digest = hashlib.sha256(png).hexdigest()
    if _SUPPRESS_IMAGE.take(digest):       # 폰에서 방금 받은 이미지
        return
    if not watch_enabled():
        return
    if ev.get("concealed"):
        log("🔒 concealed 클립보드 이미지 — 폰으로 보내지 않음")
        return
    ok, msg = push_image_to_phone(png)
    if ok:
        log(f"← 맥 → 폰 이미지 {len(png) // 1024}KB")


def clipboard_watcher():
    """clipwatch(Swift) 가 흘리는 변경 이벤트를 받아 폰으로 밀어 넣는다."""
    while True:
        try:
            proc = subprocess.Popen(
                [CLIPWATCH, "--image-dir", CLIP_IMAGE_DIR, "--max-image-bytes", str(MAX_CLIP_IMAGE_BYTES)],
                stdout=subprocess.PIPE, text=True, bufsize=1)
        except Exception as e:
            log(f"clipwatch 기동 실패: {e} — 30초 후 재시도")
            time.sleep(30)
            continue

        for line in proc.stdout:
            try:
                ev = json.loads(line)
            except json.JSONDecodeError:
                continue
            if "image" in ev or "image_too_big" in ev:
                handle_image_event(ev)
                continue
            text = ev.get("text", "")
            if not text:
                continue
            # 폰에서 방금 받은 것을 되쏘지 않는다
            if _SUPPRESS.take(text):
                continue
            if not watch_enabled():
                continue
            # 비밀번호 관리자가 붙인 표시 — 자동 동기화에서 제외한다
            if ev.get("concealed"):
                log("🔒 concealed 클립보드 — 폰으로 보내지 않음")
                continue
            ok, msg = push_to_phone(text)
            if ok:
                log(f"← 맥 → 폰 {len(text)}자")   # 내용은 남기지 않는다

        proc.wait()
        log("clipwatch 가 종료됐다 — 2초 후 재시작")
        time.sleep(2)


class QuietHTTPServer(http.server.ThreadingHTTPServer):
    """요청마다 스레드를 쓰는 서버. 폰이 응답 전에 끊거나 맥이 잠들며 소켓이 닫힌 경우는 한 줄로만 남긴다.

    단일 스레드 HTTPServer 에서는 폰이 본문을 덜 보내고 멈춘 연결 하나가 rfile.read 에서
    서버 전체를 붙잡아 폰→맥 전송이 모두 막혔다. 그래서 스레드형 + Handler.timeout 을 쓴다.
    기본 handle_error 는 traceback 을 stderr 로 쏟아 감시 잡이 장애로 오인하므로 끊김은 조용히 처리한다."""
    daemon_threads = True

    def handle_error(self, request, client_address):
        exc = sys.exc_info()[1]
        if isinstance(exc, (ConnectionError, TimeoutError, socket.timeout)) or \
                (isinstance(exc, OSError) and exc.errno == 9):
            log(f"연결 끊김 {client_address[0]} ({type(exc).__name__})")
            return
        super().handle_error(request, client_address)


class Handler(http.server.BaseHTTPRequestHandler):
    timeout = 60    # 소켓 읽기·쓰기 한 번의 상한(총량 아님). 큰 파일 전송은 그대로 된다

    def _token_from_headers(self):
        """헤더에서만 토큰을 읽는다. X-ClipBridge-Token 이 기본이고,
        헤더를 직접 못 붙이는 폰 브라우저(APK 받기)는 Basic 인증의 비밀번호 칸으로 준다."""
        got = self.headers.get("X-ClipBridge-Token", "")
        if got:
            return got
        auth = self.headers.get("Authorization", "")
        if auth[:6].lower() == "basic ":
            try:
                decoded = base64.b64decode(auth[6:].strip(), validate=True).decode("utf-8")
            except (ValueError, UnicodeDecodeError):
                return ""
            return decoded.partition(":")[2]
        return ""

    def _authorized(self):
        """토큰 확인. URL 쿼리(?token=)는 보지 않는다. 비교는 hmac.compare_digest."""
        got = self._token_from_headers()
        if not got:
            return False
        if TOKEN and hmac.compare_digest(got.encode(), TOKEN.encode()):
            return True
        return PAIRS.find_by_token(got) is not None

    def _query_has_token(self):
        q = urllib.parse.parse_qs(urllib.parse.urlsplit(self.path).query, keep_blank_values=True)
        return "token" in q

    def _deny(self):
        """403 을 돌려준다. 쿼리에 토큰을 실은 요청에는 이유를 알려 준다(예전 방식에서 넘어온 경우)."""
        if self._query_has_token():
            self._reply(403, {"ok": False, "error": "token must be sent in X-ClipBridge-Token header, not in the URL"})
        else:
            self._reply(403, {"ok": False, "error": "forbidden"})

    def _ask_basic_auth(self):
        """폰 브라우저가 인증 창을 띄우게 한다. 비밀번호 칸에 토큰을 넣으면 된다."""
        body = "토큰이 필요합니다. 비밀번호 칸에 CLIPBRIDGE_TOKEN 을 넣으세요.".encode()
        self.send_response(401)
        self.send_header("WWW-Authenticate", 'Basic realm="clipd", charset="UTF-8"')
        self.send_header("Content-Type", "text/plain; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _route(self):
        return urllib.parse.urlsplit(self.path).path

    def _reply(self, code, payload):
        body = json.dumps(payload, ensure_ascii=False).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _serve_apk(self, key):
        path = APKS.get(key)
        if not path or not os.path.exists(path):
            self._reply(404, {"ok": False, "error": f"apk not found: {key}"})
            return
        data = open(path, "rb").read()
        self.send_response(200)
        self.send_header("Content-Type", "application/vnd.android.package-archive")
        self.send_header("Content-Disposition", f'attachment; filename="{key}.apk"')
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)
        log(f"{self.client_address[0]} ← apk/{key} ({len(data)//1024}KB)")

    def _serve_index(self):
        import datetime as dt
        rows = []
        for k, p in APKS.items():
            if os.path.exists(p):
                st = os.stat(p)
                built = dt.datetime.fromtimestamp(st.st_mtime).strftime("%m-%d %H:%M")
                rows.append(f'<li><a href="/apk/{k}">{k}</a> — {st.st_size//1024}KB · {built} 빌드</li>')
            else:
                rows.append(f"<li>{k} — 빌드 안 됨</li>")
        html = ("<!doctype html><meta charset=utf-8>"
                "<meta name=viewport content='width=device-width,initial-scale=1'>"
                "<title>clipd</title>"
                "<style>body{font-family:-apple-system,system-ui,sans-serif;padding:24px;"
                "background:#111;color:#eee}a{color:#7ab7ff;font-size:18px}"
                "li{margin:14px 0}</style>"
                "<h2>clipd — APK 배포</h2><ul>" + "".join(rows) + "</ul>")
        body = html.encode()
        self.send_response(200)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        route = self._route()
        if route == "/health":
            # 토큰 없이는 «살아 있다»만. 맥 이름은 토큰이 맞을 때만 준다.
            if self._authorized():
                self._reply(200, {"ok": True, "host": socket.gethostname()})
            else:
                self._reply(200, {"ok": True})
            return
        if not self._authorized():
            # 브라우저로 여는 APK 페이지만 인증 창을 띄운다. 쿼리 토큰이 붙은 요청은 창 없이 거절한다.
            if (route in ("/", "/apk") or route.startswith("/apk/")) and not self._query_has_token():
                self._ask_basic_auth()
            else:
                self._deny()
            return
        if route.startswith("/apk/"):
            self._serve_apk(route[len("/apk/"):])
        elif route in ("/", "/apk"):
            self._serve_index()
        elif route.startswith("/files/"):
            self._serve_file(route[len("/files/"):])
        elif route == "/clip":
            # 폰이 당겨 가는 경로: 현재 맥 클립보드를 돌려준다
            self._reply(200, {"ok": True, "text": mac_paste()})
        elif route == "/notify-filter":
            self._reply(200, {"ok": True, "filter": notify_filter()})
        elif route == "/notify-stats":
            try:
                with open(NOTIFY_STATS) as f:
                    self._reply(200, {"ok": True, "stats": json.load(f)})
            except (FileNotFoundError, json.JSONDecodeError):
                self._reply(200, {"ok": True, "stats": {}})
        elif route == "/battery":
            # 폰이 마지막으로 보고한 값. 맥 CLI(phone-battery)가 폰에 직접 못 닿을 때 쓴다
            b = read_battery()
            age = max(0, int(time.time()) - b["received_at"]) if b else None
            self._reply(200, {"ok": True, "battery": b, "age_s": age})
        elif route == "/watch":
            self._reply(200, {
                "ok": True,
                "watch": watch_enabled(),
                "phone": f"{pairing.phone_target(PAIRS, PHONE_HOST)[0]}:{PHONE_PORT}",
                "phone_reachable": _phone_ok,
            })
        else:
            self._reply(404, {"ok": False, "error": "not found"})

    def _recv_file(self):
        """파일 수신. 큰 파일도 메모리에 다 올리지 않고 청크로 흘려 쓴다."""
        raw_name = self.headers.get("X-Filename", "")
        # 앱이 URLEncoder.encode() 로 보내면 공백이 "+" 가 된다 → unquote 가 아니라 unquote_plus
        name = urllib.parse.unquote_plus(raw_name) or "phone-file"
        name = os.path.basename(name).replace("/", "_") or "phone-file"

        os.makedirs(INBOX, exist_ok=True)

        # 같은 이름이 있으면 덮어쓰지 않고 번호를 붙인다
        dest = os.path.join(INBOX, name)
        if os.path.exists(dest):
            stem, ext = os.path.splitext(name)
            n = 2
            while os.path.exists(os.path.join(INBOX, f"{stem} ({n}){ext}")):
                n += 1
            dest = os.path.join(INBOX, f"{stem} ({n}){ext}")

        total = int(self.headers.get("Content-Length", 0))
        written = 0
        try:
            with open(dest, "wb") as f:
                remaining = total
                while remaining > 0:
                    chunk = self.rfile.read(min(65536, remaining))
                    if not chunk:
                        break
                    f.write(chunk)
                    remaining -= len(chunk)
                    written += len(chunk)
        except Exception as e:
            log(f"파일 수신 실패 {name}: {e}")
            self._reply(500, {"ok": False, "error": str(e)})
            return

        if written != total:
            log(f"⚠️ 불완전 수신 {os.path.basename(dest)}: {written}/{total} bytes")
            self._reply(500, {"ok": False, "error": f"incomplete {written}/{total}"})
            return

        mb = written / 1024 / 1024
        log(f"{self.client_address[0]} → 파일 {os.path.basename(dest)} ({mb:.1f}MB)")
        notify(f"{os.path.basename(dest)}", f"{mb:.1f}MB 받음")
        self._reply(200, {"ok": True, "saved": os.path.basename(dest), "bytes": written})

    # ── 이어받기 파일 전송(server/transfer.py) ─────────────────────────────

    def _bare(self, code, headers=None):
        """본문 없는 응답(HEAD)."""
        self.send_response(code)
        for k, v in (headers or {}).items():
            self.send_header(k, v)
        self.send_header("Content-Length", "0")
        self.end_headers()

    def do_HEAD(self):
        """HEAD /files/<id> — 폰이 이어 보내기 전에 맥이 가진 바이트 수를 묻는다."""
        route = self._route()
        if not self._authorized():
            self._bare(403)
            return
        if not route.startswith("/files/"):
            self._bare(404)
            return
        fid = route[len("/files/"):]
        if not transfer.valid_id(fid):
            self._bare(400)
            return
        UPLOADS.prune()
        done = UPLOADS.received(fid)
        if done:
            # 이미 다 받은 파일: 다시 받지 않는다. 저장한 이름을 알려 준다
            self._bare(200, {"Upload-Offset": str(done["bytes"]),
                             "X-Saved": urllib.parse.quote_plus(done["saved"])})
            return
        have = UPLOADS.offset(fid)
        if have is None:
            self._bare(404)
            return
        self._bare(200, {"Upload-Offset": str(have)})

    def do_PUT(self):
        """PUT /files/<id> — Content-Range 의 시작이 맥이 가진 바이트 수와 같아야 이어 쓴다."""
        route = self._route()
        if not self._authorized():
            self._deny()
            return
        if not route.startswith("/files/"):
            self._reply(404, {"ok": False, "error": "not found"})
            return
        fid = route[len("/files/"):]
        if not transfer.valid_id(fid):
            self._reply(400, {"ok": False, "error": "bad id"})
            return
        try:
            start, end, total = transfer.parse_content_range(self.headers.get("Content-Range", ""))
            length = int(self.headers.get("Content-Length", "-1"))
        except ValueError as e:
            self._reply(400, {"ok": False, "error": str(e)})
            return
        if length != end - start + 1:
            self._reply(400, {"ok": False, "error": "Content-Length 와 Content-Range 가 맞지 않다"})
            return
        if total > transfer.MAX_FILE_BYTES:
            self._reply(413, {"ok": False, "error": "too large"})
            return
        name = urllib.parse.unquote_plus(self.headers.get("X-Filename", "")) or "phone-file"
        try:
            UPLOADS.claim(fid)
        except transfer.Busy:
            self._reply(409, {"ok": False, "error": "busy", "offset": UPLOADS.offset(fid) or 0})
            return
        try:
            UPLOADS.prune()
            kind, have = UPLOADS.write(fid, start, total, length, self.rfile)
            if kind == "offset":
                self.send_response(409)
                body = json.dumps({"ok": False, "error": "offset mismatch", "offset": have}).encode()
                self.send_header("Upload-Offset", str(have))
                self.send_header("Content-Type", "application/json; charset=utf-8")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)
                return
            if kind == "eof":
                # 보내는 쪽이 끊었다. 받은 만큼은 .part 에 남아 다음 HEAD 가 알려 준다
                log(f"{self.client_address[0]} 파일 받다 끊김 — {have}/{total} 바이트 남김")
                return
            if have < total:
                self._reply(200, {"ok": True, "done": False, "offset": have, "saved": "", "sha256": ""})
                return
            ok, saved = UPLOADS.finish(fid, name)
            if not ok:
                log(f"⚠️ 파일 해시가 맞지 않아 버림 ({total} 바이트)")
                self._reply(422, {"ok": False, "error": "sha256 mismatch"})
                return
            mb = total / 1024 / 1024
            log(f"{self.client_address[0]} → 파일 {saved} ({mb:.1f}MB, 해시 확인)")
            notify(saved, f"{mb:.1f}MB 받음")
            self._reply(200, {"ok": True, "done": True, "offset": total, "saved": saved, "sha256": fid})
        finally:
            UPLOADS.release(fid)

    def _serve_file(self, fid):
        """GET /files/<id> — cli/file2phone 이 outbox 에 올린 파일을 폰이 받아 간다. Range: bytes=N- 로 이어 받는다."""
        try:
            meta = transfer.lookup_offer(STATE_DIR, fid)
        except transfer.Gone:
            self._reply(410, {"ok": False, "error": "gone"})
            return
        if meta is None:
            self._reply(404, {"ok": False, "error": "not found"})
            return
        size = meta["size"]
        start = 0
        if self.headers.get("Range"):
            try:
                start = transfer.parse_range_start(self.headers["Range"])
            except ValueError as e:
                self._reply(400, {"ok": False, "error": str(e)})
                return
            if start >= size and size > 0:
                self.send_response(416)
                body = json.dumps({"ok": False, "error": "range not satisfiable"}).encode()
                self.send_header("Content-Range", f"bytes */{size}")
                self.send_header("Content-Type", "application/json; charset=utf-8")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)
                return
        try:
            f = open(meta["path"], "rb")
        except OSError:
            self._reply(410, {"ok": False, "error": "gone"})
            return
        with f:
            f.seek(start)
            self.send_response(206 if start > 0 else 200)
            self.send_header("Content-Type", "application/octet-stream")
            self.send_header("Content-Length", str(size - start))
            self.send_header("X-File-Sha256", meta["id"])
            if start > 0:
                self.send_header("Content-Range", f"bytes {start}-{size - 1}/{size}")
            self.end_headers()
            left = size - start
            while left > 0:
                b = f.read(min(transfer.CHUNK, left))
                if not b:
                    break
                self.wfile.write(b)
                left -= len(b)
        log(f"{self.client_address[0]} ← 파일 {meta['name']} ({start}바이트부터)")

    def _recv_clip_image(self):
        """POST /clip-image — 폰 클립보드의 이미지(PNG)를 맥 클립보드에 넣는다."""
        n = int(self.headers.get("Content-Length", 0) or 0)
        if n <= 0 or n > MAX_CLIP_IMAGE_BYTES:
            self._reply(413, {"ok": False, "error": "bad length"})
            return
        png = self.rfile.read(n)
        if len(png) != n:
            self._reply(400, {"ok": False, "error": "incomplete"})
            return
        if not png.startswith(PNG_MAGIC):
            self._reply(415, {"ok": False, "error": "not png"})
            return
        _SUPPRESS_IMAGE.add(hashlib.sha256(png).hexdigest())    # clipwatch 가 되쏘지 않게
        if not mac_copy_image(png):
            self._reply(500, {"ok": False, "error": "clipboard failed"})
            return
        log(f"폰 → 맥 이미지 {n // 1024}KB")
        self._reply(200, {"ok": True, "bytes": n})

    def _open_url(self):
        """POST /open — 폰 공유 시트 «맥에서 열기». http·https 와 설정에 넣은 앱 스킴만 연다(check_open_url)."""
        n = int(self.headers.get("Content-Length", 0) or 0)
        if n <= 0 or n > MAX_OPEN_URL:
            self._reply(413, {"ok": False, "error": "bad length"})
            return
        try:
            url = check_open_url(self.rfile.read(n).decode("utf-8"))
        except UnicodeDecodeError:
            self._reply(400, {"ok": False, "error": "utf-8 decode failed"})
            return
        except ValueError as e:
            self._reply(400, {"ok": False, "error": str(e)})
            return
        ok = mac_open_url(url)
        # 주소는 로그에 남기지 않는다(호스트, 앱 스킴이면 스킴 이름만)
        log(f"폰 → 맥 링크 열기 {open_log_target(url)} {'ok' if ok else '실패'}")
        self._reply(200 if ok else 500, {"ok": ok, "opened": ok})

    def _pair(self):
        """폰 페어링 확정. 토큰 없이 받는 유일한 POST 다. 일회용 코드가 맞아야 기기 토큰이 살아난다."""
        n = int(self.headers.get("Content-Length", 0) or 0)
        if n > 4096:
            self._reply(413, {"ok": False, "error": "too large"})
            return
        try:
            body = json.loads(self.rfile.read(n).decode("utf-8")) if n else {}
        except (json.JSONDecodeError, UnicodeDecodeError):
            self._reply(400, {"ok": False, "error": "bad json"})
            return
        if not isinstance(body, dict):
            self._reply(400, {"ok": False, "error": "bad json"})
            return
        # 토큰 헤더는 보지 않는다. 토큰은 QR 에 없고, 아래 응답 본문으로만 건넨다.
        status, dev = PAIRS.confirm(str(body.get("code", "")),
                                    name=str(body.get("name", ""))[:64],
                                    client_host=self.client_address[0])
        if status != "ok":
            log(f"{self.client_address[0]} 페어링 거절({status})")
            self._reply(403, {"ok": False, "error": status})
            return
        log(f"{self.client_address[0]} 페어링 완료 — {dev['name']} ({dev['id']})")
        notify("ClipBridge 페어링", f"{dev['name']} 연결됨")
        # 토큰을 건네는 곳은 여기 하나다(tailnet 은 WireGuard 로 암호화돼 있다). 로그에는 남기지 않는다.
        self._reply(200, {"ok": True, "device_id": dev["id"], "token": dev["token"]})

    def do_POST(self):
        if self._route() == "/pair":
            self._pair()
            return
        # 인증 없이 받던 /clip·/file·/watch 도 이제 토큰을 요구한다(폰 앱·CLI 는 헤더를 붙인다).
        if not self._authorized():
            self._deny()
            return
        if self.path == "/file":
            self._recv_file()
            return
        if self.path == "/clip-image":
            self._recv_clip_image()
            return
        if self.path == "/open":
            self._open_url()
            return

        if self.path.startswith("/watch"):
            n = int(self.headers.get("Content-Length", 0))
            body = self.rfile.read(n).decode("utf-8").strip() if n else ""
            qs = [x for x in self.path.partition("?")[2].split("&") if x]
            arg = body or (qs[0] if qs else "")
            if arg in ("on", "off"):
                set_watch(arg == "on")
                log(f"맥→폰 자동 동기화 {'켬' if arg == 'on' else '끔'}")
            self._reply(200, {"ok": True, "watch": watch_enabled()})
            return

        if self.path == "/notify":
            n = int(self.headers.get("Content-Length", 0))
            try:
                ev = json.loads(self.rfile.read(n).decode("utf-8"))
            except (json.JSONDecodeError, UnicodeDecodeError):
                self._reply(400, {"ok": False, "error": "bad json"})
                return

            pkg = ev.get("pkg", "")
            app = ev.get("app", pkg)
            title = ev.get("title", "")
            text = ev.get("text", "")
            key = ev.get("key", "") if isinstance(ev.get("key"), str) else ""
            # 예전 폰 앱은 actions·reply 를 보내지 않는다. 그때는 버튼 없는 알림이다
            actions = clean_actions(ev.get("actions"))
            reply = ev.get("reply") is True

            cfg = notify_filter()
            listed = pkg in cfg["apps"]
            blocked = (not cfg["enabled"]) or \
                      (listed if cfg["mode"] == "deny" else not listed)
            bump_notify_stat(pkg, app, blocked)

            if not blocked:
                show_mac_notification(app, title, text, pkg, key, actions, reply)
                # 본문은 로그에 남기지 않는다 — 카톡·문자 내용이 평문으로 쌓인다.
                # 알림 자체는 맥 알림센터에 뜨므로 로그에는 «왔다»만 있으면 된다.
                log(f"🔔 {app} ({len(title) + len(text)}자)")
            self._reply(200, {"ok": True, "shown": not blocked})
            return

        if self.path == "/battery":
            n = int(self.headers.get("Content-Length", 0))
            if n > 4096:
                self._reply(413, {"ok": False, "error": "too large"})
                return
            try:
                ev = json.loads(self.rfile.read(n).decode("utf-8")) if n else None
            except (json.JSONDecodeError, UnicodeDecodeError):
                ev = None
            state = clean_battery(ev)
            if state is None:
                self._reply(400, {"ok": False, "error": "bad battery"})
                return
            self._reply(200, {"ok": True, "low": record_battery(state)})
            return

        if self.path == "/call":
            n = int(self.headers.get("Content-Length", 0))
            if n > 4096:
                self._reply(413, {"ok": False, "error": "too large"})
                return
            try:
                ev = json.loads(self.rfile.read(n).decode("utf-8")) if n else None
            except (json.JSONDecodeError, UnicodeDecodeError):
                ev = None
            call = clean_call(ev)
            if call is None:
                self._reply(400, {"ok": False, "error": "bad call"})
                return
            self._reply(200, {"ok": True, "shown": handle_call(call)})
            return

        if self.path == "/notify-removed":
            # 폰에서 알림이 지워졌다(읽음·스와이프·앱이 치움). 맥에 떠 있는 같은 알림도 치운다.
            n = int(self.headers.get("Content-Length", 0))
            try:
                ev = json.loads(self.rfile.read(n).decode("utf-8")) if n else {}
            except (json.JSONDecodeError, UnicodeDecodeError):
                ev = None
            if not isinstance(ev, dict) or not isinstance(ev.get("key"), str) or not ev["key"]:
                self._reply(400, {"ok": False, "error": "bad json"})
                return
            closed = ALERTS.remove(ev["key"]) if ALERTS else False
            self._reply(200, {"ok": True, "closed": closed})
            return

        if self.path.startswith("/notify-filter"):
            n = int(self.headers.get("Content-Length", 0))
            try:
                cmd = json.loads(self.rfile.read(n).decode("utf-8")) if n else {}
            except json.JSONDecodeError:
                cmd = {}
            cfg = notify_filter()
            action, pkg = cmd.get("action"), cmd.get("pkg")
            if action == "deny" and pkg:
                if cfg["mode"] == "deny":
                    if pkg not in cfg["apps"]:
                        cfg["apps"].append(pkg)
                else:
                    cfg["apps"] = [a for a in cfg["apps"] if a != pkg]
            elif action == "allow" and pkg:
                if cfg["mode"] == "deny":
                    cfg["apps"] = [a for a in cfg["apps"] if a != pkg]
                elif pkg not in cfg["apps"]:
                    cfg["apps"].append(pkg)
            elif action in ("on", "off"):
                cfg["enabled"] = action == "on"
            elif action == "mode" and cmd.get("mode") in ("allow", "deny"):
                cfg["mode"] = cmd["mode"]
                cfg["apps"] = []
            save_notify_filter(cfg)
            log(f"알림 필터 변경: {action} {pkg or ''}".strip())
            self._reply(200, {"ok": True, "filter": cfg})
            return

        if self.path == "/push":
            # 수동 전송: 지금 맥 클립보드를 폰으로. 자동 감시와 무관하게 동작한다.
            n = int(self.headers.get("Content-Length", 0))
            text = self.rfile.read(n).decode("utf-8") if n else mac_paste()
            ok, msg = push_to_phone(text)
            if ok:
                log(f"← 맥 → 폰 (수동) {len(text)}자")
            self._reply(200 if ok else 502,
                        {"ok": ok, "chars": len(text), "error": None if ok else msg})
            return

        if self.path != "/clip":
            self._reply(404, {"ok": False, "error": "not found"})
            return
        n = int(self.headers.get("Content-Length", 0))
        raw = self.rfile.read(n)
        try:
            text = raw.decode("utf-8")
        except UnicodeDecodeError:
            self._reply(400, {"ok": False, "error": "utf-8 decode failed"})
            return

        # Content-Type 이 json 이면 {"text": ...} 로도 받는다
        if self.headers.get("Content-Type", "").startswith("application/json"):
            try:
                text = json.loads(text).get("text", "")
            except json.JSONDecodeError:
                pass

        _SUPPRESS.add(text)       # 방금 받은 것을 watcher 가 되쏘지 않게
        mac_copy(text)
        log(f"폰 → 맥 {len(text)}자")   # 내용은 남기지 않는다
        self._reply(200, {"ok": True, "chars": len(text)})

    def log_message(self, *args):
        pass  # 기본 접근로그 끔 — 우리 log() 만 쓴다


if __name__ == "__main__":
    if not TOKEN:
        print("❌ CLIPBRIDGE_TOKEN 이 비어 있다 — ~/.config/clipbridge/clipbridge.env 를 채울 것"
              " (config.example.env 참고)", file=sys.stderr)
        sys.exit(1)
    if len(TOKEN) < MIN_TOKEN_CHARS:
        print(f"⚠️ CLIPBRIDGE_TOKEN 이 {len(TOKEN)}자로 짧다 — {MIN_TOKEN_CHARS}자 이상을 권한다"
              " (cli/install.sh 가 새로 만들어 준다)", file=sys.stderr)
    _warn_loose_config_mode()
    if _OPEN_DROPPED:
        print(f"⚠️ CLIPBRIDGE_OPEN_SCHEMES 에서 열지 않는 스킴을 뺐다: {', '.join(_OPEN_DROPPED)}"
              " (file·javascript·vscode 처럼 맥에서 파일·코드를 여는 스킴은 설정과 무관하게 막는다)", file=sys.stderr)
    if not PHONE_HOST and not PAIRS.latest():
        print("⚠️ CLIPBRIDGE_PHONE_HOST 가 비어 있고 페어링한 폰도 없다 — 맥→폰 방향은 동작하지 않는다"
              " (clipbridge-pair 로 페어링할 것)", file=sys.stderr)
    os.makedirs(STATE_DIR, exist_ok=True)
    os.makedirs(CLIP_IMAGE_DIR, mode=0o700, exist_ok=True)

    # 시험 모드(scripts/e2e.sh): 루프백 임의 포트, 가짜 클립보드·알림, 클립보드 감시 없음
    try:
        test_addr = test_listen_addr(CFG)
        PHONE_PORT = test_phone_port(CFG) or PHONE_PORT
    except ValueError as e:
        print(f"❌ {e}", file=sys.stderr)
        sys.exit(2)
    if test_addr:
        srv = QuietHTTPServer(test_addr, Handler)
        log(f"clipd 시험 모드 — http://{test_addr[0]}:{srv.server_address[1]}")
        print(f"LISTENING {srv.server_address[1]}", flush=True)
        try:
            srv.serve_forever()
        except KeyboardInterrupt:
            pass
        sys.exit(0)

    ip = tailscale_ip()
    if not ip:
        # 모든 인터페이스로 열지 않는다. launchd(KeepAlive)가 다시 띄우므로 Tailscale 이 뜨면 이어진다.
        print("❌ Tailscale IP 를 못 찾았다. Tailscale 이 떠 있는지 확인할 것.", file=sys.stderr)
        time.sleep(10)
        sys.exit(1)
    log(f"clipd 시작 — http://{ip}:{PORT}  (Tailscale 전용 바인딩)")

    # 맥 클립보드 변경 → 폰으로. clipwatch 가 없으면 이 방향만 조용히 꺼진다.
    if os.path.exists(CLIPWATCH) and not FAKE_MAC:
        threading.Thread(target=clipboard_watcher, daemon=True).start()
        log(f"맥→폰 자동 동기화 {'켜짐' if watch_enabled() else '꺼짐'} "
            f"→ {pairing.phone_target(PAIRS, PHONE_HOST)[0] or '(폰 주소 없음)'}:{PHONE_PORT}")
    else:
        log("⚠️ clipwatch 가 없다(server/clipwatch) — 맥→폰 자동 동기화 꺼짐."
            " 빌드: swiftc -O -o server/clipwatch server/clipwatch.swift")

    QuietHTTPServer((ip, PORT), Handler).serve_forever()
