"""이어받기 파일 전송·클립보드 이미지·«맥에서 열기» 테스트(맥 쪽).

실행: python3 -B -m unittest discover -s server/tests -v

clipd 를 가짜 백엔드(CLIPBRIDGE_FAKE_MAC=1), 127.0.0.1 임의 포트, 임시 폴더로 띄운다.
진짜 클립보드·알림센터·브라우저를 건드리지 않는다. 표본(fixture)으로 못 보는 것을 여기서 본다:
연결이 중간에 끊긴 업로드, 이미 받은 파일, 바뀐 원본, 상한, 검사 함수의 경계값.
"""
import hashlib
import importlib.util
import json
import os
import shutil
import socket
import sys
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.parse
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
SERVER = os.path.dirname(HERE)
CLIPD = os.path.join(SERVER, "clipd.py")
TOKEN = "t" * 48
sys.path.insert(0, SERVER)
import transfer  # noqa: E402


def _load_clipd(tmp):
    os.environ.update({
        "CLIPBRIDGE_CONFIG": os.path.join(tmp, "config", "clipbridge.env"),
        "CLIPBRIDGE_TOKEN": TOKEN,
        "CLIPBRIDGE_STATE_DIR": tmp,
        "CLIPBRIDGE_INBOX": os.path.join(tmp, "inbox"),
        "CLIPBRIDGE_PHONE_HOST": "",
        "CLIPBRIDGE_FAKE_MAC": "1",
    })
    os.makedirs(os.path.join(tmp, "config"), exist_ok=True)
    spec = importlib.util.spec_from_file_location("clipd_transfer_test", CLIPD)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


class TransferFunctionsTest(unittest.TestCase):

    def test_parse_content_range(self):
        self.assertEqual(transfer.parse_content_range("bytes 0-9/10"), (0, 9, 10))
        self.assertEqual(transfer.parse_content_range("bytes 5-5/6"), (5, 5, 6))
        for bad in ("", "bytes 0-9", "bytes 9-0/10", "bytes 0-10/10", "bytes */10", "items 0-1/2", "bytes -1-2/3"):
            with self.subTest(bad), self.assertRaises(ValueError):
                transfer.parse_content_range(bad)

    def test_parse_range_start(self):
        self.assertEqual(transfer.parse_range_start("bytes=0-"), 0)
        self.assertEqual(transfer.parse_range_start("bytes=123-"), 123)
        for bad in ("bytes=0-9", "bytes=1-,5-", "bytes=-5", "0-"):
            with self.subTest(bad), self.assertRaises(ValueError):
                transfer.parse_range_start(bad)

    def test_valid_id_and_safe_name(self):
        self.assertTrue(transfer.valid_id("a" * 64))
        for bad in ("A" * 64, "a" * 63, "../" + "a" * 61, "g" * 64, None):
            self.assertFalse(transfer.valid_id(bad))
        self.assertEqual(transfer.safe_name("../../etc/passwd"), "passwd")
        self.assertEqual(transfer.safe_name(".hidden"), "hidden")
        self.assertEqual(transfer.safe_name(".."), "phone-file")
        self.assertEqual(transfer.safe_name("a\\b.txt"), "b.txt")

    def test_offer_lookup_gone_and_expiry(self):
        with tempfile.TemporaryDirectory() as tmp:
            src = os.path.join(tmp, "a.txt")
            with open(src, "wb") as f:
                f.write(b"hello")
            m = transfer.offer(tmp, src, "보낼 파일.txt", "text/plain")
            self.assertEqual(m["id"], hashlib.sha256(b"hello").hexdigest())
            self.assertEqual(transfer.lookup_offer(tmp, m["id"])["name"], "보낼 파일.txt")
            self.assertIsNone(transfer.lookup_offer(tmp, "0" * 64))
            self.assertIsNone(transfer.lookup_offer(tmp, "../x"))
            # 원본이 바뀌면 Gone
            time.sleep(0.01)
            with open(src, "ab") as f:
                f.write(b"!")
            with self.assertRaises(transfer.Gone):
                transfer.lookup_offer(tmp, m["id"])
            # 하루 지난 기록은 지운다
            self.assertIsNone(transfer.lookup_offer(tmp, m["id"], now=time.time() + transfer.OFFER_MAX_AGE + 5))
            self.assertFalse(os.path.exists(os.path.join(transfer.outbox_dir(tmp), m["id"] + ".json")))

    def test_prune_old_parts(self):
        with tempfile.TemporaryDirectory() as tmp:
            up = transfer.Uploads(os.path.join(tmp, "inbox"), tmp)
            os.makedirs(up.parts)
            old, new = up.part_path("a" * 64), up.part_path("b" * 64)
            for p in (old, new):
                with open(p, "wb") as f:
                    f.write(b"x")
            past = time.time() - transfer.PART_MAX_AGE - 60
            os.utime(old, (past, past))
            self.assertEqual(up.prune(), 1)
            self.assertEqual(sorted(os.listdir(up.parts)), ["b" * 64 + ".part"])


class ClipdTransferTest(unittest.TestCase):

    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.mkdtemp(prefix="clipd-transfer-")
        cls.c = _load_clipd(cls.tmp)
        assert cls.c.FAKE_MAC
        cls.server = cls.c.QuietHTTPServer(("127.0.0.1", 0), cls.c.Handler)
        cls.port = cls.server.server_address[1]
        threading.Thread(target=cls.server.serve_forever, daemon=True).start()

    @classmethod
    def tearDownClass(cls):
        cls.server.shutdown()
        cls.server.server_close()
        shutil.rmtree(cls.tmp, ignore_errors=True)

    def setUp(self):
        shutil.rmtree(self.c.INBOX, ignore_errors=True)
        shutil.rmtree(transfer.outbox_dir(self.c.STATE_DIR), ignore_errors=True)
        for p in (self.c.UPLOADS.received_path, self.c.FAKE_OPEN, self.c.FAKE_CLIPBOARD_IMAGE):
            try:
                os.remove(p)
            except FileNotFoundError:
                pass

    # ── 도우미 ────────────────────────────────────────────────────────────

    def req(self, method, path, body=None, headers=None, token=TOKEN):
        h = dict(headers or {})
        if token:
            h["X-ClipBridge-Token"] = token
        r = urllib.request.Request(f"http://127.0.0.1:{self.port}{path}", data=body, method=method, headers=h)
        try:
            with urllib.request.urlopen(r, timeout=10) as resp:
                return resp.status, resp.read(), resp.headers
        except urllib.error.HTTPError as e:
            return e.code, e.read(), e.headers

    def put(self, fid, data, start, total, name="파일.bin", token=TOKEN):
        end = start + len(data) - 1
        return self.req("PUT", f"/files/{fid}", data, {
            "Content-Range": f"bytes {start}-{end}/{total}",
            "X-Filename": urllib.parse.quote_plus(name),
            "Content-Type": "application/octet-stream"}, token)

    def head(self, fid, token=TOKEN):
        return self.req("HEAD", f"/files/{fid}", token=token)

    def cut_upload(self, fid, data, sent, name="끊긴 파일.bin"):
        """Content-Length 로 전체를 알리고 sent 바이트만 보낸 뒤 연결을 끊는다(폰이 망을 잃은 경우)."""
        s = socket.create_connection(("127.0.0.1", self.port), timeout=5)
        head = (f"PUT /files/{fid} HTTP/1.1\r\nHost: x\r\nX-ClipBridge-Token: {TOKEN}\r\n"
                f"X-Filename: {urllib.parse.quote_plus(name)}\r\n"
                f"Content-Range: bytes 0-{len(data) - 1}/{len(data)}\r\nContent-Length: {len(data)}\r\n\r\n")
        s.sendall(head.encode() + data[:sent])
        s.shutdown(socket.SHUT_WR)
        s.close()
        # 서버 스레드가 끊김을 알아채고 .part 를 닫을 때까지
        for _ in range(100):
            if self.c.UPLOADS.offset(fid) == sent and fid not in self.c.UPLOADS._busy:
                return
            time.sleep(0.05)
        self.fail(f".part 크기가 {sent} 이 되지 않았다: {self.c.UPLOADS.offset(fid)}")

    # ── 업로드 ────────────────────────────────────────────────────────────

    def test_interrupted_upload_resumes_from_head_offset(self):
        data = os.urandom(300_000)
        fid = hashlib.sha256(data).hexdigest()
        self.assertEqual(self.head(fid)[0], 404)
        self.cut_upload(fid, data, 123_457)
        st, _, h = self.head(fid)
        self.assertEqual((st, h["Upload-Offset"]), (200, "123457"))
        # 이어 보내기
        st, body, _ = self.put(fid, data[123_457:], 123_457, len(data), "끊긴 파일.bin")
        reply = json.loads(body)
        self.assertEqual(st, 200, reply)
        self.assertEqual(reply, {"ok": True, "done": True, "offset": len(data), "saved": "끊긴 파일.bin", "sha256": fid})
        with open(os.path.join(self.c.INBOX, "끊긴 파일.bin"), "rb") as f:
            self.assertEqual(f.read(), data)
        self.assertEqual(os.listdir(self.c.UPLOADS.parts), [], ".part 가 남았다")

    def test_completed_upload_is_not_saved_twice(self):
        data = b"same content twice"
        fid = hashlib.sha256(data).hexdigest()
        st, body, _ = self.put(fid, data, 0, len(data), "a.txt")
        self.assertEqual(st, 200, body)
        # 응답을 못 받은 폰이 다시 물으면: 다 받았다고 알려 주고 저장한 이름을 준다
        st, _, h = self.head(fid)
        self.assertEqual((st, h["Upload-Offset"], urllib.parse.unquote_plus(h["X-Saved"])), (200, str(len(data)), "a.txt"))
        self.assertEqual(sorted(os.listdir(self.c.INBOX)), [".clipbridge-parts", "a.txt"])
        # 사용자가 받은 파일을 지우면 다시 받는다
        os.remove(os.path.join(self.c.INBOX, "a.txt"))
        self.assertEqual(self.head(fid)[0], 404)

    def test_resending_earlier_bytes_rewinds(self):
        """응답을 못 받은 폰이 이미 보낸 자리부터 다시 보내면 그 자리에서 잘라 이어 쓴다. 뒤로 건너뛰면 409."""
        data = os.urandom(50_000)
        fid = hashlib.sha256(data).hexdigest()
        self.assertEqual(json.loads(self.put(fid, data[:30_000], 0, len(data))[1])["offset"], 30_000)
        st, body, h = self.put(fid, data[40_000:], 40_000, len(data))
        self.assertEqual((st, json.loads(body)["offset"], h["Upload-Offset"]), (409, 30_000, "30000"))
        self.assertEqual(json.loads(self.put(fid, data[20_000:40_000], 20_000, len(data))[1])["offset"], 40_000)
        st, body, _ = self.put(fid, data[40_000:], 40_000, len(data), "다시 보낸 파일.bin")
        self.assertEqual((st, json.loads(body)["done"]), (200, True))
        with open(os.path.join(self.c.INBOX, "다시 보낸 파일.bin"), "rb") as f:
            self.assertEqual(f.read(), data)

    def test_full_part_without_finish_is_completed_by_last_byte(self):
        """맥이 바이트를 다 가졌는데 마무리 전에 멈췄던 경우: 마지막 바이트를 다시 받으면 마무리한다."""
        data = os.urandom(10_000)
        fid = hashlib.sha256(data).hexdigest()
        os.makedirs(self.c.UPLOADS.parts, exist_ok=True)
        with open(self.c.UPLOADS.part_path(fid), "wb") as f:
            f.write(data)
        self.assertEqual(self.head(fid)[2]["Upload-Offset"], "10000")
        st, body, _ = self.put(fid, data[-1:], len(data) - 1, len(data), "마무리.bin")
        self.assertEqual((st, json.loads(body)["saved"]), (200, "마무리.bin"))

    def test_same_name_gets_number(self):
        for i, data in enumerate((b"one", b"two")):
            fid = hashlib.sha256(data).hexdigest()
            st, body, _ = self.put(fid, data, 0, len(data), "같은 이름.txt")
            self.assertEqual(json.loads(body)["saved"], ["같은 이름.txt", "같은 이름 (2).txt"][i])

    def test_put_rejects_bad_requests(self):
        data = b"0123456789"
        fid = hashlib.sha256(data).hexdigest()
        self.assertEqual(self.put(fid, data, 0, len(data), token="")[0], 403)
        self.assertEqual(self.put(fid, data, 0, len(data), token="x" * 48)[0], 403)
        self.assertEqual(self.head(fid, token="x" * 48)[0], 403)
        self.assertEqual(self.put("XYZ", data, 0, len(data))[0], 400)
        self.assertEqual(self.head("../../etc")[0], 400)
        # Content-Range 없음 / 길이와 범위가 다름
        st, body, _ = self.req("PUT", f"/files/{fid}", data, {"Content-Type": "application/octet-stream"})
        self.assertEqual(st, 400, body)
        st, body, _ = self.req("PUT", f"/files/{fid}", data, {"Content-Range": "bytes 0-3/10"})
        self.assertEqual(st, 400, body)
        # 상한
        st, body, _ = self.req("PUT", f"/files/{fid}", b"x", {
            "Content-Range": f"bytes 0-0/{transfer.MAX_FILE_BYTES + 1}"})
        self.assertEqual(st, 413, body)
        self.assertIsNone(self.c.UPLOADS.offset(fid))

    def test_busy_id_is_refused(self):
        fid = "c" * 64
        self.c.UPLOADS.claim(fid)
        try:
            st, body, _ = self.put(fid, b"x", 0, 1)
            self.assertEqual((st, json.loads(body)["error"]), (409, "busy"))
        finally:
            self.c.UPLOADS.release(fid)

    # ── 다운로드(맥 → 폰) ──────────────────────────────────────────────────

    def test_download_full_range_and_errors(self):
        data = os.urandom(200_001)
        src = os.path.join(self.tmp, "offer.bin")
        with open(src, "wb") as f:
            f.write(data)
        m = transfer.offer(self.c.STATE_DIR, src)
        st, body, h = self.req("GET", f"/files/{m['id']}")
        self.assertEqual((st, body, h["X-File-Sha256"]), (200, data, m["id"]))
        self.assertIsNone(h.get("Content-Range"))
        st, body, h = self.req("GET", f"/files/{m['id']}", headers={"Range": "bytes=150000-"})
        self.assertEqual((st, body, h["Content-Range"]), (206, data[150000:], f"bytes 150000-200000/{len(data)}"))
        st, body, h = self.req("GET", f"/files/{m['id']}", headers={"Range": f"bytes={len(data)}-"})
        self.assertEqual((st, h["Content-Range"]), (416, f"bytes */{len(data)}"))
        self.assertEqual(self.req("GET", f"/files/{m['id']}", headers={"Range": "bytes=1-5"})[0], 400)
        self.assertEqual(self.req("GET", f"/files/{m['id']}", token="")[0], 403)
        # 원본이 바뀌면 내주지 않는다
        time.sleep(0.01)
        with open(src, "ab") as f:
            f.write(b"changed")
        st, body, _ = self.req("GET", f"/files/{m['id']}")
        self.assertEqual((st, json.loads(body)["error"]), (410, "gone"))

    # ── 클립보드 이미지 ───────────────────────────────────────────────────

    def test_clip_image_limits(self):
        c = self.c
        # 상한을 넘는 Content-Length 는 본문을 읽기 전에 413 으로 끊는다(헤더만 보내 응답을 읽는다)
        s = socket.create_connection(("127.0.0.1", self.port), timeout=5)
        s.sendall((f"POST /clip-image HTTP/1.1\r\nHost: x\r\nX-ClipBridge-Token: {TOKEN}\r\n"
                   f"Content-Type: image/png\r\nContent-Length: {c.MAX_CLIP_IMAGE_BYTES + 1}\r\n\r\n").encode())
        resp = b""
        while True:
            chunk = s.recv(65536)
            if not chunk:
                break
            resp += chunk
        s.close()
        self.assertTrue(resp.startswith(b"HTTP/1.0 413"), resp[:40])
        self.assertIn(b'"bad length"', resp)
        self.assertEqual(self.req("POST", "/clip-image", c.PNG_MAGIC + b"x", token="")[0], 403)
        self.assertFalse(os.path.exists(c.FAKE_CLIPBOARD_IMAGE))
        # 받은 이미지는 clipwatch 가 되쏘지 않게 표시해 둔다
        png = c.PNG_MAGIC + b"body"
        self.assertEqual(self.req("POST", "/clip-image", png, {"Content-Type": "image/png"})[0], 200)
        self.assertIn(hashlib.sha256(png).hexdigest(), c._SUPPRESS_IMAGE.pending())

    def test_image_event_from_clipwatch(self):
        """clipwatch 가 떨어뜨린 PNG 만 읽고, 읽은 뒤 지우고, 폰에서 받은 이미지는 되쏘지 않는다."""
        c = self.c
        sent = []
        orig = c.push_image_to_phone
        c.push_image_to_phone = lambda png: (sent.append(png), (True, "ok"))[1]
        os.makedirs(c.CLIP_IMAGE_DIR, exist_ok=True)
        try:
            def drop(data, name="clip-1.png", folder=c.CLIP_IMAGE_DIR):
                p = os.path.join(folder, name)
                with open(p, "wb") as f:
                    f.write(data)
                return p
            png = c.PNG_MAGIC + b"from-mac"
            p = drop(png)
            c.handle_image_event({"n": 1, "concealed": False, "image": p})
            self.assertEqual(sent, [png]); self.assertFalse(os.path.exists(p))
            # 폰에서 방금 받은 것
            c._SUPPRESS_IMAGE.add(hashlib.sha256(png).hexdigest())
            c.handle_image_event({"n": 2, "concealed": False, "image": drop(png)})
            self.assertEqual(len(sent), 1)
            # 비밀번호 관리자 표시
            c.handle_image_event({"n": 3, "concealed": True, "image": drop(c.PNG_MAGIC + b"secret")})
            self.assertEqual(len(sent), 1)
            # 폴더 밖 경로는 읽지도 지우지도 않는다
            outside = drop(png, "x.png", self.tmp)
            c.handle_image_event({"n": 4, "concealed": False, "image": outside})
            self.assertTrue(os.path.exists(outside)); self.assertEqual(len(sent), 1)
            c.handle_image_event({"n": 5, "concealed": False, "image_too_big": 99_999_999})
            self.assertEqual(len(sent), 1)
        finally:
            c.push_image_to_phone = orig

    # ── 맥에서 열기 ───────────────────────────────────────────────────────

    def test_check_open_url(self):
        ok = ["https://example.com", "http://example.com/a?b=c#d", " https://example.com/x \n",
              "HTTPS://EXAMPLE.COM/", "https://예시.한국/경로"]
        for u in ok:
            with self.subTest(u):
                self.assertEqual(self.c.check_open_url(u), u.strip())
        bad = ["", "file:///etc/hosts", "javascript:alert(1)", "ftp://example.com", "https://", "https:///path",
               "https://exa mple.com", "https://example.com/\x00", "-a https://example.com", "example.com",
               "x-apple.systempreferences:com.apple.preference", "https://example.com/" + "a" * 5000,
               "https://example.com/\nfile:///etc"]
        for u in bad:
            with self.subTest(u), self.assertRaises(ValueError):
                self.c.check_open_url(u)

    def test_open_endpoint(self):
        st, body, _ = self.req("POST", "/open", b"vnd.example://open", {"Content-Type": "text/plain; charset=utf-8"})
        self.assertEqual((st, json.loads(body)["error"]), (400, "only http/https"))
        self.assertEqual(self.req("POST", "/open", b"https://example.com", token="")[0], 403)
        self.assertFalse(os.path.exists(self.c.FAKE_OPEN))
        st, body, _ = self.req("POST", "/open", b"https://example.com/ok", {"Content-Type": "text/plain"})
        self.assertEqual((st, json.loads(body)), (200, {"ok": True, "opened": True}))


if __name__ == "__main__":
    unittest.main()
