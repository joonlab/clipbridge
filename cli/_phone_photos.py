"""phone-photos 가 쓰는 도우미(사진·동영상). 요청 경로를 만들고, 응답을 글로 바꾸고, 원본·썸네일을 받는다.

셸 스크립트가 `python3 _phone_photos.py <하위명령>` 으로 부른다. 응답 JSON 은 stdin 으로 넘긴다.
파일을 받는 하위 명령(get·thumb)은 stdin 첫 줄로 토큰을 받는다. 토큰을 명령 인자에 싣지 않기 위해서다.
경로와 응답 모양은 protocol/fixtures 의 phone.photos.* 와 같아야 한다(server/tests/test_phone_photos_calls.py).

하위 명령
  albums                                   GET /photos/albums 응답을 글로
  list                                     GET /photos 응답을 글로
  list-path [앨범] [limit] [cursor] [kind]  GET /photos 경로(쿼리 포함). kind 는 photo|video|all(기본 all)
  albums-path [kind]                       GET /photos/albums 경로
  get --host H --port P --out 폴더 <id>...   원본을 받는다. 끊긴 .part 가 있으면 그 자리부터 이어 받는다
  thumb --host H --port P --out 파일 <id>   썸네일(JPEG)을 받는다
종료 코드: 실패면 1, 사용법이 틀리면 2.
"""
import json
import os
import re
import sys
import urllib.error
import urllib.parse
import urllib.request

ID = re.compile(r"[0-9]{1,19}")
ALBUM = re.compile(r"-?[0-9]{1,19}")
CURSOR = re.compile(r"[0-9]{1,19}\.[0-9]{1,19}")
MAX_LIMIT = 200
KINDS = ("photo", "video", "all")
KIND_LABEL = {"photo": "사진", "video": "동영상"}
ACCESS = {"full": "전체", "partial": "고른 사진만", "none": "권한 없음"}
ERRORS = {
    "no_access": "폰에서 ClipBridge 사진·동영상 권한이 꺼져 있다(앱 → 권한 → 사진·동영상 보기)",
    "gone": "그 사진(동영상)이 없거나, 지금 권한으로 보이지 않는다",
    "bad range": "이어 받을 자리가 파일보다 뒤다",
    "bad request": "요청 형식이 틀렸다",
    "forbidden": "토큰이 맞지 않는다(clipbridge-pair 로 다시 페어링)",
}
NO_ACCESS_HINT = "폰에서 ClipBridge 앱을 열고 «사진·동영상 보기»를 허용할 것"


def _kind(kind):
    kind = kind or "all"
    if kind not in KINDS:
        raise ValueError("--kind 는 photo, video, all 중 하나")
    return kind


def albums_path(kind="all"):
    """GET /photos/albums 경로. kind 가 all 이면 쿼리를 붙이지 않는다(예전 앱도 받는 모양)."""
    kind = _kind(kind)
    return "/photos/albums" if kind == "all" else "/photos/albums?" + urllib.parse.urlencode([("kind", kind)])


def list_path(album="all", limit=50, cursor=None, kind="all"):
    """GET /photos 경로. 형식이 틀리면 ValueError. kind 가 all 이면 쿼리에 넣지 않는다(예전 앱도 받는 모양)."""
    kind = _kind(kind)
    album = album or "all"
    if album != "all" and not ALBUM.fullmatch(album):
        raise ValueError("앨범 id 는 all 이거나 정수(phone-photos albums 의 첫 칸)")
    limit = int(limit)
    if not 1 <= limit <= MAX_LIMIT:
        raise ValueError(f"limit 은 1~{MAX_LIMIT}")
    q = [("album", album)]
    if kind != "all":
        q.append(("kind", kind))
    if cursor:
        if not CURSOR.fullmatch(cursor):
            raise ValueError("커서는 list 출력 마지막 줄의 «다음:» 값")
        q.append(("cursor", cursor))
    q.append(("limit", str(limit)))
    return "/photos?" + urllib.parse.urlencode(q)


def _size(n):
    if not isinstance(n, int):
        return "?"
    for unit in ("B", "KB", "MB", "GB"):
        if n < 1024 or unit == "GB":
            return f"{n:.0f}{unit}" if unit == "B" else f"{n:.1f}{unit}"
        n /= 1024
    return "?"


def _duration(ms):
    """동영상 길이 «1:05» 꼴. 모르면 빈 글"""
    if not isinstance(ms, int) or ms <= 0:
        return ""
    s = (ms + 500) // 1000
    h, rest = divmod(s, 3600)
    m, s = divmod(rest, 60)
    return f"{h}:{m:02d}:{s:02d}" if h else f"{m}:{s:02d}"


def _readable_note(resp):
    """동영상(또는 사진) 권한이 없어 한쪽만 보일 때 한 줄. 예전 앱(readable 없음)이면 None"""
    readable = resp.get("readable")
    if not isinstance(readable, list) or resp.get("access") == "none":
        return None
    missing = [KIND_LABEL[k] for k in ("photo", "video") if k not in readable]
    if not missing:
        return None
    return f"({'·'.join(missing)} 권한이 없어 보이지 않는다 — 폰 ClipBridge 앱에서 «사진·동영상 보기»를 다시 허용)"


def _fail(resp):
    if not isinstance(resp, dict):
        return "응답을 읽지 못했다"
    return "실패: " + ERRORS.get(resp.get("error"), str(resp.get("error")))


def albums_text(resp):
    if not isinstance(resp, dict) or not resp.get("ok"):
        return _fail(resp), False
    if resp.get("access") == "none":
        return NO_ACCESS_HINT, False
    lines = [f"{'id':>12}  {'장수':>5}  이름"]
    for a in resp.get("albums") or []:
        lines.append(f"{a.get('id'):>12}  {a.get('count'):>5}  {a.get('name')}")
    if resp.get("access") == "partial":
        lines.append("(«선택한 사진만» 허용 중 — 고른 사진·동영상만 보인다)")
    note = _readable_note(resp)
    if note:
        lines.append(note)
    return "\n".join(lines), True


def list_text(resp):
    if not isinstance(resp, dict) or not resp.get("ok"):
        return _fail(resp), False
    if resp.get("access") == "none":
        return NO_ACCESS_HINT, False
    import datetime
    lines = []
    for it in resp.get("items") or []:
        t = it.get("taken_ms")
        when = datetime.datetime.fromtimestamp(t / 1000).strftime("%Y-%m-%d %H:%M") if isinstance(t, int) else "?"
        kind = it.get("kind") or "photo"      # 예전 앱 응답에는 kind 가 없다(사진만)
        label = KIND_LABEL.get(kind, kind)
        if kind == "video" and _duration(it.get("duration_ms")):
            label += " " + _duration(it.get("duration_ms"))
        lines.append(f"{it.get('id'):>10}  {label:<10}  {when}  {it.get('width')}x{it.get('height')}  "
                     f"{_size(it.get('size')):>7}  {it.get('name')}")
    if not lines:
        lines.append("사진·동영상이 없다")
    note = _readable_note(resp)
    if note:
        lines.append(note)
    if resp.get("next"):
        lines.append(f"다음: {resp['next']}  (phone-photos list ... --cursor {resp['next']})")
    return "\n".join(lines), True


def _safe_name(raw, fallback):
    name = urllib.parse.unquote_plus(raw or "")
    name = os.path.basename(name.replace("\\", "/")).strip().lstrip(".")
    name = "".join(ch for ch in name if ch.isprintable())
    return name[:200] or fallback


def _unique(folder, name):
    dest = os.path.join(folder, name)
    if not os.path.exists(dest):
        return dest
    stem, ext = os.path.splitext(name)
    n = 2
    while os.path.exists(os.path.join(folder, f"{stem} ({n}){ext}")):
        n += 1
    return os.path.join(folder, f"{stem} ({n}){ext}")


def _request(base, path, token, offset=0, timeout=30):
    """(상태, 헤더 dict(소문자), 응답 객체 또는 본문 bytes)"""
    h = {"X-ClipBridge-Token": token}
    if offset > 0:
        h["Range"] = f"bytes={offset}-"
    req = urllib.request.Request(base + path, headers=h, method="GET")
    try:
        r = urllib.request.urlopen(req, timeout=timeout)
        return r.status, {k.lower(): v for k, v in r.headers.items()}, r
    except urllib.error.HTTPError as e:
        return e.code, {k.lower(): v for k, v in e.headers.items()}, e.read()


def _error_of(body):
    try:
        return json.loads(body.decode("utf-8")).get("error")
    except (ValueError, AttributeError, UnicodeDecodeError):
        return None


def get_original(base, token, pid, folder, retry_range=True):
    """원본 하나를 받는다. (저장한 경로, None) 또는 (None, 오류 글)."""
    os.makedirs(folder, exist_ok=True)
    part = os.path.join(folder, f".phone-photo-{pid}.part")
    have = os.path.getsize(part) if os.path.exists(part) else 0
    try:
        status, headers, r = _request(base, f"/photos/{pid}", token, have, timeout=60)
    except (urllib.error.URLError, OSError) as e:
        return None, f"폰에 못 닿는다 ({type(e).__name__})"
    if status == 416 and have and retry_range:
        # 이어 받을 자리가 맞지 않는다(사진이 바뀌었을 수 있다). 처음부터 다시 받는다
        os.remove(part)
        return get_original(base, token, pid, folder, retry_range=False)
    if status not in (200, 206):
        err = _error_of(r) if isinstance(r, bytes) else None
        return None, "실패: " + ERRORS.get(err, err or f"HTTP {status}")
    mode = "ab" if status == 206 else "wb"
    try:
        with r, open(part, mode) as f:
            os.chmod(part, 0o600)
            while True:
                chunk = r.read(256 * 1024)
                if not chunk:
                    break
                f.write(chunk)
    except (urllib.error.URLError, OSError) as e:
        return None, f"받다가 끊겼다 ({type(e).__name__}) — 다시 실행하면 이어 받는다"
    total = None
    cr = headers.get("content-range", "")
    m = re.fullmatch(r"bytes (\d+)-(\d+)/(\d+)", cr.strip())
    if m:
        total = int(m.group(3))
    elif headers.get("content-length", "").isdigit():
        total = int(headers["content-length"])
    if total is not None and os.path.getsize(part) != total:
        return None, "받은 크기가 맞지 않는다 — 다시 실행하면 이어 받는다"
    dest = _unique(folder, _safe_name(headers.get("x-filename"), f"phone-photo-{pid}.jpg"))
    os.replace(part, dest)
    return dest, None


def get_thumb(base, token, pid, out):
    try:
        status, headers, r = _request(base, f"/photos/{pid}/thumb", token)
    except (urllib.error.URLError, OSError) as e:
        return None, f"폰에 못 닿는다 ({type(e).__name__})"
    if status != 200:
        err = _error_of(r) if isinstance(r, bytes) else None
        return None, "실패: " + ERRORS.get(err, err or f"HTTP {status}")
    with r:
        data = r.read(4 * 1024 * 1024)
    if not data.startswith(b"\xff\xd8"):
        return None, "JPEG 가 아닌 응답"
    # --out 에 폴더를 주면(get 과 같게) 그 안에 thumb-<id>.jpg 로 둔다
    if out.endswith(os.sep) or os.path.isdir(out):
        out = os.path.join(out, f"thumb-{pid}.jpg")
    os.makedirs(os.path.dirname(os.path.abspath(out)), exist_ok=True)
    with open(out, "wb") as f:
        f.write(data)
    return out, None


# ── 진입점 ──────────────────────────────────────────────────────────────

def _read_stdin_json():
    try:
        return json.loads(sys.stdin.read())
    except (json.JSONDecodeError, UnicodeDecodeError):
        return None


def _opts(rest):
    """--host H --port P --out X 와 나머지 인자"""
    o, args, i = {}, [], 0
    while i < len(rest):
        if rest[i] in ("--host", "--port", "--out") and i + 1 < len(rest):
            o[rest[i][2:]] = rest[i + 1]
            i += 2
        else:
            args.append(rest[i])
            i += 1
    return o, args


def main(argv):
    if not argv:
        print(__doc__, file=sys.stderr)
        return 2
    cmd, rest = argv[0], argv[1:]
    if cmd in ("albums", "list"):
        text, ok = (albums_text if cmd == "albums" else list_text)(_read_stdin_json())
        print(text)
        return 0 if ok else 1
    if cmd == "albums-path":
        try:
            print(albums_path(rest[0] if rest else "all"))
        except ValueError as e:
            print(str(e), file=sys.stderr)
            return 2
        return 0
    if cmd == "list-path":
        try:
            print(list_path(rest[0] if rest else "all", rest[1] if len(rest) > 1 else 50,
                            rest[2] if len(rest) > 2 and rest[2] else None,
                            rest[3] if len(rest) > 3 else "all"))
        except ValueError as e:
            print(str(e) if str(e) and not str(e).startswith("invalid literal") else "limit 은 숫자로", file=sys.stderr)
            return 2
        return 0
    if cmd in ("get", "thumb"):
        o, ids = _opts(rest)
        if not ids or not all(ID.fullmatch(i) for i in ids) or not {"host", "port", "out"} <= o.keys():
            print("사진 id 는 숫자(phone-photos list 의 첫 칸)", file=sys.stderr)
            return 2
        if cmd == "thumb" and len(ids) != 1:
            print("썸네일은 한 번에 하나", file=sys.stderr)
            return 2
        token = sys.stdin.readline().strip()
        base = f"http://{o['host']}:{o['port']}"
        failed = 0
        for pid in ids:
            path, err = (get_original(base, token, pid, o["out"]) if cmd == "get"
                         else get_thumb(base, token, pid, o["out"]))
            if err:
                failed += 1
                print(f"{pid}: {err}", file=sys.stderr)
            else:
                print(path)
        return 1 if failed else 0
    print(__doc__, file=sys.stderr)
    return 2


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
