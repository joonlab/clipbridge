#!/usr/bin/env python3
"""
transfer — 끊겨도 이어지는 파일 전송(맥 쪽). clipd.py 와 cli/file2phone 이 쓴다. 표준 라이브러리만 쓴다.

파일 id 는 파일 내용의 SHA-256(소문자 hex 64자)이다. 같은 파일을 다시 보내면 같은 id 가 되므로
앱이 따로 기록을 남기지 않아도 끊긴 자리에서 이어 보낸다. 받는 쪽은 다 받은 뒤 내용을 다시 해시해
id 와 같을 때만 파일로 둔다.

폰 → 맥(업로드)
  HEAD /files/<id>   → 200 + Upload-Offset: <맥이 가진 바이트>, 받은 적 없으면 404
  PUT  /files/<id>   Content-Range: bytes <시작>-<끝>/<전체>, X-Filename: <URL 인코딩 이름>
       시작이 맥이 가진 바이트보다 크면 409, 작으면 그 자리부터 다시 쓴다.
       받는 중인 바이트는 받은 파일 폴더 안 .clipbridge-parts/<id>.part 에 이어 쓴다.
       다 받으면 해시를 확인하고 받은 파일 폴더로 옮긴다.

맥 → 폰(다운로드)
  cli/file2phone 이 `python3 transfer.py offer <파일>` 로 내보낼 목록(outbox)에 올린다.
  폰이 GET /files/<id> (Range: bytes=<시작>-) 로 받아 간다. clipd 는 outbox 에 올라온 파일만 내준다.

구조는 Unison(MIT) 의 FileRoutes.swift·TransferClient.kt(HEAD 로 위치 확인 → Content-Range PUT,
Range GET, SHA-256 확인)를 참고해 새로 썼다. NOTICE 참고.
"""
import hashlib
import json
import os
import re
import sys
import threading
import time

ID_RE = re.compile(r"^[0-9a-f]{64}$")
CHUNK = 64 * 1024
# 한 파일의 상한. 폰 수신 서버의 /file 상한과 같다.
MAX_FILE_BYTES = 2 * 1024 * 1024 * 1024
# 끝나지 않은 .part 와 outbox 기록을 지우는 나이
PART_MAX_AGE = 24 * 3600
OFFER_MAX_AGE = 24 * 3600
# 받은 기록(같은 파일을 다시 받으면 새로 저장하지 않고 앞서 저장한 이름을 돌려준다)
RECEIVED_KEEP = 200

_CR_RE = re.compile(r"^bytes (\d+)-(\d+)/(\d+)$")
_RANGE_RE = re.compile(r"^bytes=(\d+)-$")


def valid_id(s):
    return isinstance(s, str) and bool(ID_RE.match(s))


def parse_content_range(value):
    """'bytes a-b/total' → (a, b, total). 형식이 틀리거나 a>b, b>=total 이면 ValueError."""
    m = _CR_RE.match((value or "").strip())
    if not m:
        raise ValueError("Content-Range 형식: bytes <시작>-<끝>/<전체>")
    a, b, total = (int(x) for x in m.groups())
    if a > b or b >= total:
        raise ValueError("Content-Range 범위가 맞지 않다")
    return a, b, total


def parse_range_start(value):
    """'bytes=N-' → N. 여러 구간·끝 지정은 받지 않는다(ValueError)."""
    m = _RANGE_RE.match((value or "").strip())
    if not m:
        raise ValueError("Range 형식: bytes=<시작>-")
    return int(m.group(1))


def sha256_file(path, limit=None):
    h = hashlib.sha256()
    left = limit
    with open(path, "rb") as f:
        while True:
            n = CHUNK if left is None else min(CHUNK, left)
            if n == 0:
                break
            b = f.read(n)
            if not b:
                break
            h.update(b)
            if left is not None:
                left -= len(b)
    return h.hexdigest()


def unique_dest(folder, name):
    """같은 이름이 있으면 '이름 (2).확장자' 처럼 번호를 붙인다."""
    dest = os.path.join(folder, name)
    if not os.path.exists(dest):
        return dest
    stem, ext = os.path.splitext(name)
    n = 2
    while os.path.exists(os.path.join(folder, f"{stem} ({n}){ext}")):
        n += 1
    return os.path.join(folder, f"{stem} ({n}){ext}")


def safe_name(raw, default="phone-file"):
    name = os.path.basename((raw or "").replace("\\", "/")).replace("/", "_").strip()
    if name in ("", ".", ".."):
        return default
    # 숨김 파일로 떨어지지 않게
    return name.lstrip(".") or default


# ── 폰 → 맥: 받는 중인 파일 ─────────────────────────────────────────────────

class Busy(Exception):
    """같은 id 를 다른 요청이 받고 있다."""


class Uploads:
    """받는 중인 .part 와 받은 기록. inbox 는 받은 파일 폴더, state_dir 은 clipd 상태 폴더."""

    def __init__(self, inbox, state_dir):
        self.inbox = inbox
        self.parts = os.path.join(inbox, ".clipbridge-parts")
        self.received_path = os.path.join(state_dir, "received.json")
        self._lock = threading.Lock()
        self._busy = set()

    def part_path(self, fid):
        return os.path.join(self.parts, fid + ".part")

    def offset(self, fid):
        try:
            return os.path.getsize(self.part_path(fid))
        except FileNotFoundError:
            return None

    # 받은 기록 ────────────────────────────────────────────────────────────

    def _load_received(self):
        try:
            with open(self.received_path, encoding="utf-8") as f:
                d = json.load(f)
            return d if isinstance(d, dict) else {}
        except (FileNotFoundError, json.JSONDecodeError):
            return {}

    def received(self, fid):
        """이미 다 받아 둔 파일이면 {"saved","bytes"}. 사용자가 그 파일을 지웠거나 크기가 다르면 None."""
        with self._lock:
            rec = self._load_received().get(fid)
        if not rec:
            return None
        path = os.path.join(self.inbox, rec.get("saved", ""))
        try:
            if os.path.getsize(path) == rec.get("bytes"):
                return rec
        except OSError:
            pass
        return None

    def _remember(self, fid, saved, size):
        with self._lock:
            d = self._load_received()
            d[fid] = {"saved": saved, "bytes": size, "at": int(time.time())}
            if len(d) > RECEIVED_KEEP:
                for k in sorted(d, key=lambda k: d[k].get("at", 0))[:len(d) - RECEIVED_KEEP]:
                    d.pop(k, None)
            tmp = self.received_path + ".tmp"
            with open(tmp, "w", encoding="utf-8") as f:
                json.dump(d, f, ensure_ascii=False)
            os.replace(tmp, self.received_path)

    # 받기 ────────────────────────────────────────────────────────────────

    def claim(self, fid):
        with self._lock:
            if fid in self._busy:
                raise Busy(fid)
            self._busy.add(fid)

    def release(self, fid):
        with self._lock:
            self._busy.discard(fid)

    def prune(self, now=None):
        """하루 넘게 손대지 않은 .part 를 지운다."""
        now = now or time.time()
        try:
            names = os.listdir(self.parts)
        except FileNotFoundError:
            return 0
        n = 0
        for name in names:
            p = os.path.join(self.parts, name)
            try:
                if name.endswith(".part") and now - os.path.getmtime(p) > PART_MAX_AGE:
                    os.remove(p)
                    n += 1
            except OSError:
                pass
        return n

    def write(self, fid, start, total, length, rfile):
        """rfile 에서 length 바이트를 .part 의 start 자리부터 쓴다. claim 한 뒤에 부른다.

        돌려주는 값: ("offset", 지금 크기) — start 가 .part 크기보다 크면(빈 곳이 생기므로) 아무것도 쓰지 않는다.
                     ("partial", 지금 크기) — 이번 요청 몫은 다 받았지만 파일은 아직 덜 왔다.
                     ("eof", 지금 크기)     — 보내는 쪽이 중간에 끊었다(받은 만큼은 남긴다).
        """
        os.makedirs(self.parts, mode=0o700, exist_ok=True)
        part = self.part_path(fid)
        have = self.offset(fid) or 0
        if have > total:                      # 다른 크기로 보내던 흔적 — 처음부터
            os.remove(part)
            have = 0
        if start > have:
            return "offset", have
        # start < have: 보내는 쪽이 이미 보낸 자리를 다시 보낸다(응답을 못 받은 경우 등). 내용이 id 로 정해져 있어
        # 같은 바이트이므로 그 자리에서 잘라 이어 쓴다. 틀린 바이트였다면 마지막 해시 확인에서 걸러진다.
        if start < have:
            with open(part, "r+b") as f:
                f.truncate(start)
            have = start
        written = 0
        with open(part, "ab") as f:
            while written < length:
                try:
                    chunk = rfile.read(min(CHUNK, length - written))
                except (OSError, TimeoutError):
                    chunk = b""
                if not chunk:
                    f.flush()
                    return "eof", have + written
                f.write(chunk)
                written += len(chunk)
        return "partial", have + written

    def finish(self, fid, name):
        """.part 가 다 찼을 때. 해시가 id 와 같으면 받은 파일 폴더로 옮기고 (True, 저장한 이름),
        다르면 .part 를 지우고 (False, 실제 해시)."""
        part = self.part_path(fid)
        digest = sha256_file(part)
        if digest != fid:
            os.remove(part)
            return False, digest
        size = os.path.getsize(part)
        dest = unique_dest(self.inbox, safe_name(name))
        os.replace(part, dest)
        saved = os.path.basename(dest)
        self._remember(fid, saved, size)
        return True, saved


# ── 맥 → 폰: 내보낼 목록(outbox) ────────────────────────────────────────────

def outbox_dir(state_dir):
    return os.path.join(state_dir, "outbox")


def offer(state_dir, path, name=None, mime=None):
    """파일을 내보낼 목록에 올린다. 기록에는 원래 경로·크기·mtime·해시가 들어간다(권한 600).
    clipd 는 이 기록이 있는 파일만, 그 뒤로 바뀌지 않았을 때만 내준다."""
    path = os.path.realpath(path)
    st = os.stat(path)
    if st.st_size > MAX_FILE_BYTES:
        raise ValueError(f"너무 크다 ({st.st_size} > {MAX_FILE_BYTES})")
    fid = sha256_file(path)
    meta = {
        "id": fid,
        "path": path,
        "name": safe_name(name or os.path.basename(path), "mac-file"),
        "size": st.st_size,
        "mtime_ns": st.st_mtime_ns,
        "mime": mime or "application/octet-stream",
        "at": int(time.time()),
    }
    d = outbox_dir(state_dir)
    os.makedirs(d, mode=0o700, exist_ok=True)
    tmp = os.path.join(d, fid + ".json.tmp")
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w", encoding="utf-8") as f:
        json.dump(meta, f, ensure_ascii=False)
    os.replace(tmp, os.path.join(d, fid + ".json"))
    return meta


class Gone(Exception):
    """outbox 에 있지만 원본이 사라졌거나 바뀌었다."""


def lookup_offer(state_dir, fid, now=None):
    """outbox 기록. 없거나 오래됐으면 None, 원본이 바뀌었으면 Gone."""
    if not valid_id(fid):
        return None
    p = os.path.join(outbox_dir(state_dir), fid + ".json")
    try:
        with open(p, encoding="utf-8") as f:
            meta = json.load(f)
    except (FileNotFoundError, json.JSONDecodeError):
        return None
    if (now or time.time()) - meta.get("at", 0) > OFFER_MAX_AGE:
        try:
            os.remove(p)
        except OSError:
            pass
        return None
    try:
        st = os.stat(meta["path"])
    except OSError:
        raise Gone(fid)
    if st.st_size != meta["size"] or st.st_mtime_ns != meta["mtime_ns"]:
        raise Gone(fid)
    return meta


def withdraw(state_dir, fid):
    try:
        os.remove(os.path.join(outbox_dir(state_dir), fid + ".json"))
        return True
    except FileNotFoundError:
        return False


def _state_dir_from_env():
    return os.environ.get("CLIPBRIDGE_STATE_DIR") or os.path.expanduser("~/.local/state/clipbridge")


if __name__ == "__main__":
    # cli/file2phone 이 쓴다:  transfer.py offer <파일> [이름] [MIME]  → 기록 JSON 한 줄
    #                          transfer.py withdraw <id>
    args = sys.argv[1:]
    if len(args) >= 2 and args[0] == "offer":
        m = offer(_state_dir_from_env(), args[1], *(args[2:4]))
        print(json.dumps({k: m[k] for k in ("id", "name", "size", "mime")}, ensure_ascii=False))
    elif len(args) == 2 and args[0] == "withdraw":
        withdraw(_state_dir_from_env(), args[1])
    else:
        print("쓰는 법: transfer.py offer <파일> [이름] [MIME] | withdraw <id>", file=sys.stderr)
        sys.exit(2)
