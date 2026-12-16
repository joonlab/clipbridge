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
