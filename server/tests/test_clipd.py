"""clipd 보안 회귀 테스트.

실행: python3 -B -m unittest discover -s server/tests -v

- 진짜 맥 클립보드·알림센터를 건드리지 않는다(CLIPBRIDGE_FAKE_MAC=1).
- 설정·상태 폴더는 임시 폴더를 쓰고, 서버는 127.0.0.1 의 임의 포트로 연다.
- 이 맥에서 돌고 있는 clipd(:8787)에는 닿지 않는다.
"""
import base64
import importlib.util
import json
import os
import re
import tempfile
import threading
import unittest
import urllib.error
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
CLIPD = os.path.join(os.path.dirname(HERE), "clipd.py")
TOKEN = "t" * 48


def _load_clipd(tmp):
    os.environ.update({
        "CLIPBRIDGE_CONFIG": os.path.join(tmp, "none.env"),   # 없는 파일 — 진짜 설정을 읽지 않는다
        "CLIPBRIDGE_TOKEN": TOKEN,
        "CLIPBRIDGE_STATE_DIR": tmp,
        "CLIPBRIDGE_INBOX": os.path.join(tmp, "inbox"),
        "CLIPBRIDGE_PHONE_HOST": "",
        "CLIPBRIDGE_FAKE_MAC": "1",
    })
    spec = importlib.util.spec_from_file_location("clipd_under_test", CLIPD)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


class ClipdSecurityTest(unittest.TestCase):

    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.mkdtemp(prefix="clipd-test-")
        cls.clipd = _load_clipd(cls.tmp)
        assert cls.clipd.FAKE_MAC, "가짜 백엔드가 켜지지 않았다"
        cls.server = cls.clipd.QuietHTTPServer(("127.0.0.1", 0), cls.clipd.Handler)
        cls.base = f"http://127.0.0.1:{cls.server.server_address[1]}"
        cls.thread = threading.Thread(target=cls.server.serve_forever, daemon=True)
        cls.thread.start()

    @classmethod
    def tearDownClass(cls):
        cls.server.shutdown()
        cls.server.server_close()

    def setUp(self):
        try:
            os.remove(self.clipd.FAKE_CLIPBOARD)
        except FileNotFoundError:
            pass

    def req(self, path, method="GET", data=None, headers=None):
        r = urllib.request.Request(self.base + path, data=data, method=method, headers=headers or {})
        try:
            with urllib.request.urlopen(r, timeout=5) as resp:
                return resp.status, dict(resp.headers), resp.read().decode("utf-8")
        except urllib.error.HTTPError as e:
            return e.code, dict(e.headers), e.read().decode("utf-8")

    # ── /health ────────────────────────────────────────────────────────────

    def test_health_without_token_is_minimal(self):
        code, _, body = self.req("/health")
        self.assertEqual(code, 200)
        self.assertEqual(json.loads(body), {"ok": True})

    def test_health_with_token_has_detail(self):
        code, _, body = self.req("/health", headers={"X-ClipBridge-Token": TOKEN})
        self.assertEqual(code, 200)
        self.assertIn("host", json.loads(body))

    def test_health_with_query_token_is_minimal(self):
        code, _, body = self.req("/health?token=" + TOKEN)
        self.assertEqual(json.loads(body), {"ok": True})

    # ── 쿼리 토큰 거부 ─────────────────────────────────────────────────────

    def test_query_token_rejected_on_get(self):
        code, _, body = self.req("/watch?token=" + TOKEN)
        self.assertEqual(code, 403)
        self.assertIn("header", json.loads(body)["error"])

    def test_query_token_rejected_on_post_clip(self):
        code, _, _ = self.req("/clip?token=" + TOKEN, method="POST", data=b"hello")
        self.assertEqual(code, 403)
        self.assertFalse(os.path.exists(self.clipd.FAKE_CLIPBOARD), "거절된 요청이 클립보드를 썼다")

    def test_query_token_rejected_on_apk_page_without_prompt(self):
        code, headers, _ = self.req("/?token=" + TOKEN)
        self.assertEqual(code, 403)
        self.assertNotIn("WWW-Authenticate", headers)

    # ── 헤더 토큰 통과 ─────────────────────────────────────────────────────

    def test_header_token_passes(self):
        code, _, body = self.req("/watch", headers={"X-ClipBridge-Token": TOKEN})
        self.assertEqual(code, 200)
        self.assertTrue(json.loads(body)["ok"])

    def test_header_token_post_clip_uses_fake_clipboard(self):
        code, _, _ = self.req("/clip", method="POST", data="안녕".encode(),
                              headers={"X-ClipBridge-Token": TOKEN})
        self.assertEqual(code, 200)
        with open(self.clipd.FAKE_CLIPBOARD, encoding="utf-8") as f:
            self.assertEqual(f.read(), "안녕")

    def test_wrong_or_missing_header_token_rejected(self):
        self.assertEqual(self.req("/watch", headers={"X-ClipBridge-Token": "x" * 48})[0], 403)
        self.assertEqual(self.req("/watch")[0], 403)
        self.assertEqual(self.req("/clip", method="POST", data=b"x")[0], 403)

    def test_basic_auth_for_phone_browser(self):
        code, headers, _ = self.req("/")
        self.assertEqual(code, 401)
        self.assertIn("Basic", headers.get("WWW-Authenticate", ""))

        bad = base64.b64encode(b"phone:wrong").decode()
        self.assertEqual(self.req("/", headers={"Authorization": "Basic " + bad})[0], 401)

        good = base64.b64encode(("phone:" + TOKEN).encode()).decode()
        code, _, body = self.req("/", headers={"Authorization": "Basic " + good})
        self.assertEqual(code, 200)
        self.assertNotIn("token=", body, "APK 페이지 링크에 토큰이 들어갔다")
        self.assertNotIn(TOKEN, body)

    # ── 바인딩 주소 ────────────────────────────────────────────────────────

    def test_pick_tailscale_ip(self):
        pick = self.clipd.pick_tailscale_ip
        only_lan = "en0: flags\n\tinet 192.168.0.5 netmask 0xffffff00\n\tinet 100.200.1.2 netmask 0xff\n"
        self.assertIsNone(pick(only_lan))
        self.assertIsNone(pick(""))
        with_ts = only_lan + "utun4: flags\n\tinet 100.101.102.103 --> 100.101.102.103 netmask 0xffffffff\n"
        self.assertEqual(pick(with_ts), "100.101.102.103")
        self.assertIsNone(pick("\tinet 100.64.0\n\tinet 100.300.1.1\n"))

    def test_test_listen_only_loopback_with_fake_backend(self):
        """시험 모드(CLIPBRIDGE_TEST_LISTEN)는 가짜 백엔드와 127.0.0.1 에서만 열린다."""
        f = self.clipd.test_listen_addr
        self.assertIsNone(f({}))
        self.assertEqual(f({"CLIPBRIDGE_FAKE_MAC": "1", "CLIPBRIDGE_TEST_LISTEN": "127.0.0.1:0"}), ("127.0.0.1", 0))
        self.assertEqual(f({"CLIPBRIDGE_FAKE_MAC": "1", "CLIPBRIDGE_TEST_LISTEN": "127.0.0.1:18787"}),
                         ("127.0.0.1", 18787))
        for bad in ({"CLIPBRIDGE_TEST_LISTEN": "127.0.0.1:0"},                       # 진짜 클립보드
                    {"CLIPBRIDGE_FAKE_MAC": "0", "CLIPBRIDGE_TEST_LISTEN": "127.0.0.1:0"},
                    {"CLIPBRIDGE_FAKE_MAC": "1", "CLIPBRIDGE_TEST_LISTEN": ":0"},     # 모든 인터페이스
                    {"CLIPBRIDGE_FAKE_MAC": "1", "CLIPBRIDGE_TEST_LISTEN": "100.101.102.103:0"},
                    {"CLIPBRIDGE_FAKE_MAC": "1", "CLIPBRIDGE_TEST_LISTEN": "127.0.0.1:x"}):
            with self.subTest(bad):
                with self.assertRaises(ValueError):
                    f(bad)

    def test_test_phone_port_only_in_test_mode_on_loopback(self):
        """맥→폰 E2E 의 폰 포트(CLIPBRIDGE_TEST_PHONE_PORT)는 시험 모드 + 루프백 폰 주소에서만 받는다."""
        f = self.clipd.test_phone_port
        ok = {"CLIPBRIDGE_FAKE_MAC": "1", "CLIPBRIDGE_TEST_LISTEN": "127.0.0.1:0", "CLIPBRIDGE_PHONE_HOST": "127.0.0.1"}
        self.assertIsNone(f({}))
        self.assertIsNone(f(ok))
        self.assertEqual(f({**ok, "CLIPBRIDGE_TEST_PHONE_PORT": "18788"}), 18788)
        for bad in ({"CLIPBRIDGE_TEST_PHONE_PORT": "18788", "CLIPBRIDGE_PHONE_HOST": "127.0.0.1"},   # 시험 모드 아님
                    {**ok, "CLIPBRIDGE_TEST_PHONE_PORT": "18788", "CLIPBRIDGE_PHONE_HOST": "100.101.102.103"},
                    {**ok, "CLIPBRIDGE_TEST_PHONE_PORT": "18788", "CLIPBRIDGE_PHONE_HOST": ""},
                    {**ok, "CLIPBRIDGE_TEST_PHONE_PORT": "0"},
                    {**ok, "CLIPBRIDGE_TEST_PHONE_PORT": "x"}):
            with self.subTest(bad):
                with self.assertRaises(ValueError):
                    f(bad)

    def test_source_has_no_wildcard_bind(self):
        with open(CLIPD, encoding="utf-8") as f:
            src = f.read()
        self.assertNotRegex(src, r"""["']0\.0\.0\.0["']""")
        self.assertNotRegex(src, r"""\(\s*["']{2}\s*,\s*PORT\s*\)""")
        self.assertIn("QuietHTTPServer((ip, PORT), Handler)", src)
        self.assertRegex(src, r"ip = tailscale_ip\(\)\n\s+if not ip:")

    def test_source_reads_token_only_from_headers(self):
        with open(CLIPD, encoding="utf-8") as f:
            src = f.read()
        self.assertIn("hmac.compare_digest", src)
        auth = src[src.index("    def _token_from_headers"):src.index("    def _query_has_token")]
        self.assertNotIn("parse_qs", auth)
        self.assertNotIn("self.path", auth)
        self.assertNotRegex(src, r"""["']\?token=["']\s*\+""")


class CliNoQueryTokenTest(unittest.TestCase):
    def test_cli_does_not_put_token_in_url(self):
        cli = os.path.join(os.path.dirname(os.path.dirname(HERE)), "cli")
        for name in sorted(os.listdir(cli)):
            path = os.path.join(cli, name)
            if not os.path.isfile(path):
                continue
            with open(path, encoding="utf-8", errors="replace") as f:
                src = f.read()
            self.assertIsNone(re.search(r"[?&]token=", src), f"cli/{name} 가 토큰을 URL 에 싣는다")


if __name__ == "__main__":
    unittest.main()


class SuppressConcurrencyTest(unittest.TestCase):
    """되쏘기 방지(_SUPPRESS·_SUPPRESS_IMAGE)를 요청 스레드 여럿과 clipwatch 스레드가 같이 써도 값이 섞이지 않는다."""

    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.mkdtemp(prefix="clipd-suppress-")
        cls.clipd = _load_clipd(cls.tmp)
        cls.server = cls.clipd.QuietHTTPServer(("127.0.0.1", 0), cls.clipd.Handler)
        cls.base = f"http://127.0.0.1:{cls.server.server_address[1]}"
        threading.Thread(target=cls.server.serve_forever, daemon=True).start()

    @classmethod
    def tearDownClass(cls):
        cls.server.shutdown()
        cls.server.server_close()

    def setUp(self):
        self.clipd._SUPPRESS.clear()
        self.clipd._SUPPRESS_IMAGE.clear()

    def _post(self, path, data, ctype):
        r = urllib.request.Request(self.base + path, data=data, method="POST",
                                   headers={"X-ClipBridge-Token": TOKEN, "Content-Type": ctype})
        with urllib.request.urlopen(r, timeout=10) as resp:
            return resp.status

    def _together(self, jobs):
        """jobs 를 스레드마다 하나씩 같은 순간에 시작한다. 예외는 모아서 돌려준다."""
        gate = threading.Barrier(len(jobs))
        errors = []

        def run(job):
            try:
                gate.wait(5)
                job()
            except Exception as e:   # noqa: BLE001
                errors.append(e)
        ts = [threading.Thread(target=run, args=(j,)) for j in jobs]
        for t in ts:
            t.start()
        for t in ts:
            t.join(15)
        return errors

    def test_suppressor_unit(self):
        now = [0.0]
        s = self.clipd.Suppressor(clock=lambda: now[0])
        s.add("a"); s.add("a"); s.add("b")
        self.assertTrue(s.take("a"))
        self.assertTrue(s.take("a"), "같은 값을 두 번 받았으면 두 번 거른다")
        self.assertFalse(s.take("a"))
        self.assertFalse(s.take("c"))
        now[0] = s.TTL + 1
        self.assertFalse(s.take("b"), "TTL 이 지나면 잊는다(맥에서 같은 글을 다시 복사하면 보낸다)")
        for i in range(s.MAX + 5):
            s.add(str(i))
        self.assertEqual(len(s.pending()), s.MAX)

    def test_parallel_clip_posts_all_suppressed(self):
        """폰이 거의 동시에 글 12개를 보내도 clipwatch 가 그 12개를 하나도 되쏘지 않는다."""
        texts = [f"동시 {i}" for i in range(12)]
        errors = self._together([lambda t=t: self.assertEqual(self._post("/clip", t.encode(), "text/plain"), 200)
                                 for t in texts])
        self.assertEqual(errors, [])
        self.assertEqual(sorted(self.clipd._SUPPRESS.pending()), sorted(texts))
        took = []
        errors = self._together([lambda t=t: took.append(self.clipd._SUPPRESS.take(t)) for t in texts])
        self.assertEqual(errors, [])
        self.assertEqual(took, [True] * len(texts))
        self.assertEqual(self.clipd._SUPPRESS.pending(), [])

    def test_parallel_add_and_take_no_lost_values(self):
        """add 와 take 가 섞여도 넣은 값마다 정확히 한 번 걸러진다(Lock 이 없으면 목록을 덮어써 값이 사라진다)."""
        s = self.clipd.Suppressor()
        s.MAX = 10_000
        n = 400
        for i in range(n):
            s.add(f"pre{i}")
        took = []
        jobs = []
        for w in range(8):
            def add_job(w=w):
                for i in range(n):
                    s.add(f"w{w}-{i}")
            def take_job(w=w):
                for i in range(w, n, 8):
                    took.append(s.take(f"pre{i}"))
            jobs += [add_job, take_job]
        self.assertEqual(self._together(jobs), [])
        self.assertEqual(took.count(True), n)
        left = s.pending()
        self.assertEqual(len(left), 8 * n)
        self.assertFalse(any(v.startswith("pre") for v in left))

    def test_parallel_image_posts_all_suppressed(self):
        """폰 클립보드 이미지를 동시에 여러 장 보내도 각 해시가 모두 기억된다."""
        import hashlib
        pngs = [self.clipd.PNG_MAGIC + f"img{i}".encode() for i in range(8)]
        errors = self._together([lambda p=p: self.assertEqual(self._post("/clip-image", p, "image/png"), 200)
                                 for p in pngs])
        self.assertEqual(errors, [])
        for p in pngs:
            self.assertTrue(self.clipd._SUPPRESS_IMAGE.take(hashlib.sha256(p).hexdigest()))

    def test_source_uses_lock(self):
        with open(CLIPD, encoding="utf-8") as f:
            src = f.read()
        body = src[src.index("class Suppressor"):src.index("_SUPPRESS = Suppressor()")]
        self.assertIn("threading.Lock()", body)
        self.assertEqual(body.count("with self._lock:"), 4)
        self.assertNotIn("global _suppress", src)
