"""폰 페어링 — 기기별 토큰을 만들고, 일회용 코드로 한 번 확인한 뒤에만 쓰게 한다.

흐름
1. 맥에서 `clipbridge-pair` 를 실행하면 기기 토큰(무작위)과 일회용 코드(120초)를 만든다.
   대기 기록(pairing-pending.json)에는 코드의 SHA-256 과 토큰을 적는다.
   맥 주소·포트·코드·토큰을 담은 URI 를 QR 로 보여 준다.
2. 폰이 QR 을 읽거나(또는 주소와 코드를 직접 입력해) 맥 clipd 에 POST /pair 를 한 번 보낸다.
   본문은 {"code": ..., "name": ...}, QR 로 받은 토큰은 X-ClipBridge-Token 헤더에 싣는다.
3. 코드가 맞고 만료 전이면 대기 기록을 지우고 기기 목록(devices.json)에 넣는다.
   이때부터 그 토큰이 통한다. 코드를 직접 입력한 경우(헤더 없음)에는 응답으로 토큰을 돌려준다.

저장 위치는 설정 파일과 같은 폴더(~/.config/clipbridge/)이고 파일 권한은 600 이다.
틀린 코드를 MAX_ATTEMPTS 번 넣으면 대기 기록을 지운다(새로 `clipbridge-pair` 를 실행해야 한다).

표준 라이브러리만 쓴다. `python3 pairing.py phone-env` 는 CLI 가 폰으로 보낼 때 쓸 토큰과 주소를 두 줄로 찍는다.
"""
import contextlib
import fcntl
import hashlib
import hmac
import ipaddress
import json
import os
import re
import secrets
import sys
import time
import urllib.parse

SCHEME = "clipbridge"
URI_VERSION = "1"
# 헷갈리는 글자(0·O·1·I)를 뺀 32자. 8자리 = 40비트
CODE_ALPHABET = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ"
CODE_LEN = 8
CODE_TTL = 120
MAX_ATTEMPTS = 5
TOKEN_RE = re.compile(r"^[A-Za-z0-9_-]{32,128}$")
HOST_RE = re.compile(r"^[A-Za-z0-9]([A-Za-z0-9.-]{0,251}[A-Za-z0-9])?$")
TAILNET_V4 = ipaddress.ip_network("100.64.0.0/10")

PENDING_FILE = "pairing-pending.json"
DEVICES_FILE = "devices.json"
LOCK_FILE = ".pairing.lock"


# ── 값 만들기·검사 ──────────────────────────────────────────────────────────

def new_code():
    return "".join(secrets.choice(CODE_ALPHABET) for _ in range(CODE_LEN))


def new_token():
    return secrets.token_urlsafe(32)          # 43자, URL 에 그대로 실을 수 있다


def normalize_code(s):
    """사람이 입력한 코드를 맞춘다: 공백·하이픈 제거, 대문자."""
    return re.sub(r"[\s-]", "", s or "").upper()


def valid_code(code):
    return len(code) == CODE_LEN and all(c in CODE_ALPHABET for c in code)


def valid_host(host):
    """tailnet 주소만 받는다. IPv4 는 100.64.0.0/10, 이름은 MagicDNS 이름(점 포함 가능)."""
    if not host:
        return False
    try:
        ip = ipaddress.ip_address(host)
    except ValueError:
        # «1.2.3» 처럼 숫자와 점만 있는 것은 이름으로 보지 않는다(폰 앱 PairUri.validHost 와 같은 규칙)
        if all(c.isdigit() or c == "." for c in host):
            return False
        return bool(HOST_RE.match(host))
    return ip.version == 4 and ip in TAILNET_V4


def code_hash(code):
    return hashlib.sha256(code.encode()).hexdigest()


def format_code(code):
    """화면에 보여 줄 때만 4자씩 끊는다(입력할 때는 하이픈을 넣어도 되고 안 넣어도 된다)."""
    return f"{code[:4]}-{code[4:]}"


# ── URI ─────────────────────────────────────────────────────────────────────

def build_uri(host, port, code, token=None):
    """clipbridge://pair?v=1&host=…&port=…&code=…&token=…"""
    if not valid_host(host):
        raise ValueError("host must be a tailnet address (100.64.0.0/10 or a MagicDNS name)")
    if not 1 <= int(port) <= 65535:
        raise ValueError("bad port")
    if not valid_code(code):
        raise ValueError("bad code")
    q = [("v", URI_VERSION), ("host", host), ("port", str(int(port))), ("code", code)]
    if token is not None:
        if not TOKEN_RE.match(token):
            raise ValueError("bad token")
        q.append(("token", token))
    return f"{SCHEME}://pair?" + urllib.parse.urlencode(q)


def parse_uri(uri):
    """build_uri 의 반대. 잘못된 값이면 ValueError. 돌려주는 값: host, port, code, token(없으면 None)."""
    parts = urllib.parse.urlsplit((uri or "").strip())
    if parts.scheme != SCHEME or parts.netloc != "pair":
        raise ValueError("not a clipbridge pairing uri")
    q = urllib.parse.parse_qs(parts.query, keep_blank_values=True, strict_parsing=False)

    def one(k, required=True):
        v = q.get(k)
        if not v:
            if required:
                raise ValueError(f"missing {k}")
            return None
        if len(v) != 1:
            raise ValueError(f"duplicate {k}")
        return v[0]

    if one("v") != URI_VERSION:
        raise ValueError("unsupported version")
    host = one("host")
    if not valid_host(host):
        raise ValueError("bad host")
    port_s = one("port")
    if not port_s.isdigit() or not 1 <= int(port_s) <= 65535:
        raise ValueError("bad port")
    code = normalize_code(one("code"))
    if not valid_code(code):
        raise ValueError("bad code")
    token = one("token", required=False)
    if token is not None and not TOKEN_RE.match(token):
        raise ValueError("bad token")
    return {"host": host, "port": int(port_s), "code": code, "token": token}


# ── 파일 ────────────────────────────────────────────────────────────────────

def config_dir(cfg=None):
    """설정 파일(clipbridge.env)이 있는 폴더. CLIPBRIDGE_CONFIG 를 따른다."""
    cfg = cfg if cfg is not None else os.environ
    path = cfg.get("CLIPBRIDGE_CONFIG") or os.path.expanduser("~/.config/clipbridge/clipbridge.env")
    return os.path.dirname(os.path.abspath(path))


def _write_private(path, obj):
    """임시 파일에 600 으로 쓰고 바꿔 끼운다(쓰는 도중 읽어도 반쯤 쓴 파일이 보이지 않는다)."""
    tmp = f"{path}.{os.getpid()}.tmp"
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w", encoding="utf-8") as f:
        json.dump(obj, f, ensure_ascii=False, indent=1)
    os.chmod(tmp, 0o600)
    os.replace(tmp, path)


def _read(path, default):
    try:
        with open(path, encoding="utf-8") as f:
            return json.load(f)
    except (FileNotFoundError, json.JSONDecodeError):
        return default


class PairStore:
    """대기 기록과 기기 목록. 여러 프로세스(clipd·clipbridge-pair)가 같이 쓰므로 flock 으로 묶는다."""

    def __init__(self, directory):
        self.dir = directory
        self.pending_path = os.path.join(directory, PENDING_FILE)
        self.devices_path = os.path.join(directory, DEVICES_FILE)
        self._cache = (None, [])          # (mtime_ns, devices)

    @contextlib.contextmanager
    def _locked(self):
        os.makedirs(self.dir, mode=0o700, exist_ok=True)
        fd = os.open(os.path.join(self.dir, LOCK_FILE), os.O_RDWR | os.O_CREAT, 0o600)
        try:
            fcntl.flock(fd, fcntl.LOCK_EX)
            yield
        finally:
            fcntl.flock(fd, fcntl.LOCK_UN)
            os.close(fd)

    # 대기 기록 -----------------------------------------------------------------

    def start(self, host, port, now=None):
        """새 대기 기록을 만든다(이전 대기 기록은 버린다). (code, token, expires_at) 를 돌려준다."""
        now = time.time() if now is None else now
        code, token = new_code(), new_token()
        rec = {"v": 1, "code_sha256": code_hash(code), "token": token,
               "host": host, "port": int(port), "created_at": now,
               "expires_at": now + CODE_TTL, "attempts": 0}
        with self._locked():
            _write_private(self.pending_path, rec)
        return code, token, rec["expires_at"]

    def pending(self):
        return _read(self.pending_path, None)

    def cancel(self):
        with self._locked():
            with contextlib.suppress(FileNotFoundError):
                os.remove(self.pending_path)

    def confirm(self, code, token=None, name="", client_host="", now=None):
        """폰이 내민 코드를 확인한다. (상태, 기기 기록) 를 돌려준다.

        상태: ok · no_pending · expired · bad_code · bad_token · locked
        token 이 None 이면(코드 직접 입력) 토큰 대조 없이 코드만 본다.
        """
        now = time.time() if now is None else now
        code = normalize_code(code)
        with self._locked():
            rec = _read(self.pending_path, None)
            if not rec:
                return "no_pending", None
            if now >= rec.get("expires_at", 0):
                with contextlib.suppress(FileNotFoundError):
                    os.remove(self.pending_path)
                return "expired", None
            ok_code = valid_code(code) and hmac.compare_digest(code_hash(code), rec["code_sha256"])
            ok_token = token is None or hmac.compare_digest(token.encode(), rec["token"].encode())
            if not (ok_code and ok_token):
                rec["attempts"] = rec.get("attempts", 0) + 1
                if rec["attempts"] >= MAX_ATTEMPTS:
                    with contextlib.suppress(FileNotFoundError):
                        os.remove(self.pending_path)
                    return "locked", None
                _write_private(self.pending_path, rec)
                return ("bad_code" if not ok_code else "bad_token"), None

            dev = {"id": secrets.token_hex(4), "name": (name or "phone")[:64],
                   "token": rec["token"], "host": client_host, "paired_at": now}
            devices = _read(self.devices_path, {"devices": []})
            devices.setdefault("devices", []).append(dev)
            _write_private(self.devices_path, devices)
            os.remove(self.pending_path)
            return "ok", dev

    # 기기 목록 -----------------------------------------------------------------

    def devices(self):
        """기기 목록. clipd 가 요청마다 부르므로 파일이 바뀌었을 때만 다시 읽는다."""
        try:
            m = os.stat(self.devices_path).st_mtime_ns
        except FileNotFoundError:
            self._cache = (None, [])
            return []
        if self._cache[0] != m:
            self._cache = (m, _read(self.devices_path, {"devices": []}).get("devices", []))
        return self._cache[1]

    def find_by_token(self, token):
        if not token:
            return None
        hit = None
        for d in self.devices():
            # 끝까지 다 비교한다(일찍 빠져나가면 몇 번째 기기인지가 시간으로 드러난다)
            if hmac.compare_digest(token.encode(), d.get("token", "").encode()):
                hit = d
        return hit

    def latest(self):
        devs = self.devices()
        return max(devs, key=lambda d: d.get("paired_at", 0)) if devs else None

    def remove(self, dev_id):
        with self._locked():
            devices = _read(self.devices_path, {"devices": []})
            before = len(devices.get("devices", []))
            devices["devices"] = [d for d in devices.get("devices", []) if d.get("id") != dev_id]
            if len(devices["devices"]) == before:
                return False
            _write_private(self.devices_path, devices)
            return True


def phone_target(store, fallback_host="", fallback_token=""):
    """맥 → 폰으로 보낼 때 쓸 (주소, 토큰). 가장 최근에 페어링한 기기를 쓰고, 없으면 설정 파일 값."""
    dev = store.latest()
    if dev:
        return (fallback_host or dev.get("host", "")), dev.get("token", "")
    return fallback_host, fallback_token


if __name__ == "__main__":
    # CLI(clipbridge-env.sh)용: 페어링된 기기 토큰과 주소를 두 줄로 찍는다. 없으면 빈 줄 두 개.
    if sys.argv[1:] == ["phone-env"]:
        dev = PairStore(config_dir()).latest()
        print(dev.get("token", "") if dev else "")
        print(dev.get("host", "") if dev else "")
    else:
        print("usage: pairing.py phone-env", file=sys.stderr)
        sys.exit(2)
