"""페어링 테스트: URI 인코딩/디코딩(토큰 없음), 코드 만료, 잘못된 코드 거부, clipd 의 POST /pair, clipbridge-pair 출력.

실행: python3 -B -m unittest discover -s server/tests -v

진짜 설정 폴더(~/.config/clipbridge)는 건드리지 않는다. 모든 파일은 임시 폴더에 만든다.
"""
import importlib.util
import json
import os
import stat
import sys
import tempfile
import threading
import unittest
import urllib.error
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
SERVER = os.path.dirname(HERE)
sys.path.insert(0, SERVER)
import pairing  # noqa: E402

HOST = "100.101.102.103"       # 100.64.0.0/10 안의 예시 주소(실제 기기 주소 아님)
MAC_TOKEN = "m" * 48


class UriTest(unittest.TestCase):

    def test_roundtrip(self):
        code = pairing.new_code()
        uri = pairing.build_uri(HOST, 8787, code)
        self.assertTrue(uri.startswith("clipbridge://pair?v=1&"))
        self.assertNotIn("token", uri)
        self.assertEqual(pairing.parse_uri(uri), {"host": HOST, "port": 8787, "code": code})

    def test_roundtrip_magicdns_name(self):
        code = pairing.new_code()
        uri = pairing.build_uri("my-mac.tail1234.ts.net", 8787, code)
        self.assertEqual(pairing.parse_uri(uri)["host"], "my-mac.tail1234.ts.net")

    def test_build_has_no_token_argument(self):
        with self.assertRaises(TypeError):
            pairing.build_uri(HOST, 8787, pairing.new_code(), pairing.new_token())   # pylint: disable=too-many-function-args

    def test_parse_rejects_token_in_uri(self):
        """예전 형식(토큰이 QR 에 실린 URI)은 받지 않는다."""
        good = pairing.build_uri(HOST, 8787, pairing.new_code())
        for extra in (f"&token={pairing.new_token()}", "&token=", "&token=short"):
            with self.subTest(extra=extra):
                with self.assertRaises(ValueError):
                    pairing.parse_uri(good + extra)

    def test_parse_normalizes_code(self):
        code = pairing.new_code()
        uri = pairing.build_uri(HOST, 8787, code).replace(code, f"{code[:4].lower()}-{code[4:].lower()}")
        self.assertEqual(pairing.parse_uri(uri)["code"], code)

    def test_new_values_have_expected_shape(self):
        for _ in range(50):
            self.assertTrue(pairing.valid_code(pairing.new_code()))
            self.assertRegex(pairing.new_token(), pairing.TOKEN_RE)
        self.assertGreaterEqual(len(pairing.new_token()), 43)

    def test_parse_rejects_bad_input(self):
        code = pairing.new_code()
        good = pairing.build_uri(HOST, 8787, code)
        bad = [
            "",
            "https://pair?v=1",
            good.replace("clipbridge://pair", "clipbridge://other"),
            good.replace("v=1", "v=2"),
            good.replace(HOST, "8.8.8.8"),                  # tailnet 밖 IP
            good.replace(HOST, "192.168.0.10"),
            good.replace(HOST, "evil.com%2Fx"),             # 경로 문자
            good.replace("port=8787", "port=0"),
            good.replace("port=8787", "port=99999"),
            good.replace("port=8787", "port=abc"),
            good.replace(f"code={code}", "code=ABC"),        # 짧다
            good.replace(f"code={code}", "code=0000OOOO"),   # 알파벳 밖(0·O)
            good + "&host=100.64.0.1",                        # 같은 키 두 번
            good.replace(f"&code={code}", ""),                # 빠짐
        ]
        for uri in bad:
            with self.subTest(uri=uri):
                with self.assertRaises(ValueError):
                    pairing.parse_uri(uri)

    def test_build_rejects_non_tailnet_host(self):
        with self.assertRaises(ValueError):
            pairing.build_uri("1.2.3.4", 8787, pairing.new_code())


class CrossLanguageTest(unittest.TestCase):
    """폰 앱 PairUriTest.kt 와 같은 예시 문자열. 한쪽 규칙만 바뀌면 둘 중 하나가 깨진다."""
    IP = "clipbridge://pair?v=1&host=100.101.102.103&port=8787&code=ABCD2345"
    NAME = "clipbridge://pair?v=1&host=my-mac.tail1234.ts.net&port=8787&code=ZZZZ9999"

    def test_same_strings_as_android(self):
        self.assertEqual(pairing.build_uri(HOST, 8787, "ABCD2345"), self.IP)
        self.assertEqual(pairing.build_uri("my-mac.tail1234.ts.net", 8787, "ZZZZ9999"), self.NAME)

    def test_host_rule_matches_android(self):
        for h, ok in [("100.64.0.0", True), ("100.127.255.255", True), ("mac", True),
                      ("100.63.255.255", False), ("100.128.0.1", False), ("1.2.3", False),
                      ("::1", False), ("a/b", False), ("", False)]:
            with self.subTest(host=h):
                self.assertEqual(pairing.valid_host(h), ok)


class StoreTest(unittest.TestCase):

    def setUp(self):
        self.dir = tempfile.mkdtemp(prefix="cb-pair-")
        self.store = pairing.PairStore(self.dir)
        self.now = 1_000_000.0
        self.code, self.token, self.expires = self.store.start(HOST, 8787, now=self.now)

    def test_files_are_private(self):
        mode = stat.S_IMODE(os.stat(self.store.pending_path).st_mode)
        self.assertEqual(mode, 0o600)
        with open(self.store.pending_path) as f:
            self.assertNotIn(self.code, f.read())          # 코드는 해시로만 남는다
        self.store.confirm(self.code, now=self.now + 1)
        self.assertEqual(stat.S_IMODE(os.stat(self.store.devices_path).st_mode), 0o600)

    def test_ok_returns_pending_token(self):
        status, dev = self.store.confirm(self.code, name="Fold", client_host=HOST, now=self.now + 5)
        self.assertEqual(status, "ok")
        self.assertEqual(dev["token"], self.token)
        self.assertIsNone(self.store.pending())             # 한 번 쓰면 끝
        self.assertEqual(self.store.find_by_token(self.token)["name"], "Fold")
        self.assertEqual(self.store.confirm(self.code, now=self.now + 6)[0], "no_pending")

    def test_ok_with_typed_dash_and_lowercase(self):
        typed = f"{self.code[:4].lower()} - {self.code[4:].lower()}"
        status, dev = self.store.confirm(typed, now=self.now + 5)
        self.assertEqual(status, "ok")
        self.assertEqual(dev["token"], self.token)

    def test_code_expires_after_ttl(self):
        self.assertEqual(self.expires, self.now + pairing.CODE_TTL)
        status, dev = self.store.confirm(self.code, now=self.now + pairing.CODE_TTL)
        self.assertEqual((status, dev), ("expired", None))
        self.assertIsNone(self.store.pending())
        self.assertIsNone(self.store.find_by_token(self.token))

    def test_just_before_expiry_still_ok(self):
        self.assertEqual(self.store.confirm(self.code, now=self.now + pairing.CODE_TTL - 0.5)[0], "ok")

    def test_wrong_code_rejected(self):
        wrong = "".join("A" if c != "A" else "B" for c in self.code)
        self.assertEqual(self.store.confirm(wrong, now=self.now + 1), ("bad_code", None))
        self.assertIsNone(self.store.find_by_token(self.token))
        # 틀린 뒤에도 남은 시도 안에서는 맞는 코드가 통한다
        self.assertEqual(self.store.confirm(self.code, now=self.now + 2)[0], "ok")

    def test_malformed_code_rejected(self):
        for c in ["", "123", "!!!!!!!!", self.code + "X"]:
            with self.subTest(code=c):
                self.assertEqual(self.store.confirm(c, now=self.now + 1)[0], "bad_code")

    def test_locks_after_max_attempts(self):
        wrong = "".join("A" if c != "A" else "B" for c in self.code)
        results = [self.store.confirm(wrong, now=self.now + 1)[0] for _ in range(pairing.MAX_ATTEMPTS)]
        self.assertEqual(results[-1], "locked")
        self.assertEqual(self.store.confirm(self.code, now=self.now + 2)[0], "no_pending")

    def test_new_start_replaces_old_code(self):
        old_code = self.code
        self.store.start(HOST, 8787, now=self.now + 1)
        self.assertEqual(self.store.confirm(old_code, now=self.now + 2)[0], "bad_code")

    def test_remove_and_phone_target(self):
        self.assertEqual(pairing.phone_target(self.store, "", "cfg"), ("", "cfg"))
        _, dev = self.store.confirm(self.code, client_host=HOST, now=self.now + 1)
        self.assertEqual(pairing.phone_target(self.store, "", "cfg"), (HOST, self.token))
        self.assertEqual(pairing.phone_target(self.store, "100.64.0.9", "cfg"), ("100.64.0.9", self.token))
        self.assertTrue(self.store.remove(dev["id"]))
        self.assertIsNone(self.store.find_by_token(self.token))
        self.assertFalse(self.store.remove(dev["id"]))


class ClipdPairEndpointTest(unittest.TestCase):
    """clipd 를 127.0.0.1 임의 포트로 띄워 POST /pair 와 기기 토큰 인증을 확인한다."""

    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.mkdtemp(prefix="clipd-pair-test-")
        os.environ.update({
            "CLIPBRIDGE_CONFIG": os.path.join(cls.tmp, "none.env"),
            "CLIPBRIDGE_TOKEN": MAC_TOKEN,
            "CLIPBRIDGE_STATE_DIR": cls.tmp,
            "CLIPBRIDGE_INBOX": os.path.join(cls.tmp, "inbox"),
            "CLIPBRIDGE_PHONE_HOST": "",
            "CLIPBRIDGE_FAKE_MAC": "1",
        })
        spec = importlib.util.spec_from_file_location("clipd_pair_under_test", os.path.join(SERVER, "clipd.py"))
        cls.clipd = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(cls.clipd)
        assert cls.clipd.PAIRS.dir == cls.tmp, "페어링 저장 폴더가 임시 폴더가 아니다"
        cls.server = cls.clipd.QuietHTTPServer(("127.0.0.1", 0), cls.clipd.Handler)
        cls.base = f"http://127.0.0.1:{cls.server.server_address[1]}"
        threading.Thread(target=cls.server.serve_forever, daemon=True).start()

    @classmethod
    def tearDownClass(cls):
        cls.server.shutdown()
        cls.server.server_close()

    def req(self, path, method="GET", body=None, headers=None):
        data = json.dumps(body).encode() if body is not None else None
        h = {"Content-Type": "application/json", **(headers or {})}
        r = urllib.request.Request(self.base + path, data=data, method=method, headers=h)
        try:
            with urllib.request.urlopen(r, timeout=5) as resp:
                return resp.status, json.loads(resp.read() or b"{}")
        except urllib.error.HTTPError as e:
            return e.code, json.loads(e.read() or b"{}")

    def test_pair_returns_token_then_token_works(self):
        code, token, _ = self.clipd.PAIRS.start(HOST, 8787)
        self.assertEqual(self.req("/watch", headers={"X-ClipBridge-Token": token})[0], 403)   # 확정 전에는 안 통한다
        st, out = self.req("/pair", "POST", {"code": code, "name": "Test phone"})
        self.assertEqual((st, out.get("ok")), (200, True))
        self.assertEqual(out["token"], token)                  # 토큰은 이 응답으로만 건넨다
        self.assertEqual(self.req("/watch", headers={"X-ClipBridge-Token": token})[0], 200)
        self.assertEqual(self.req("/health", headers={"X-ClipBridge-Token": token})[1].get("ok"), True)

    def test_pair_by_typed_code_returns_token(self):
        code, token, _ = self.clipd.PAIRS.start(HOST, 8787)
        st, out = self.req("/pair", "POST", {"code": code.lower(), "name": "typed"})
        self.assertEqual(st, 200)
        self.assertEqual(out["token"], token)

    def test_pair_ignores_token_header(self):
        """예전 앱이 헤더에 무엇을 실어 보내도 판단은 코드로만 한다."""
        code, token, _ = self.clipd.PAIRS.start(HOST, 8787)
        st, out = self.req("/pair", "POST", {"code": code}, {"X-ClipBridge-Token": pairing.new_token()})
        self.assertEqual((st, out.get("token")), (200, token))

    def test_pair_wrong_code_rejected(self):
        code, token, _ = self.clipd.PAIRS.start(HOST, 8787)
        wrong = "".join("A" if c != "A" else "B" for c in code)
        st, out = self.req("/pair", "POST", {"code": wrong})
        self.assertEqual((st, out["error"]), (403, "bad_code"))
        self.assertNotIn("token", out)
        self.assertEqual(self.req("/watch", headers={"X-ClipBridge-Token": token})[0], 403)

    def test_pair_expired_code_rejected(self):
        code, token, _ = self.clipd.PAIRS.start(HOST, 8787, now=0)   # 1970년에 만든 코드 = 이미 만료
        st, out = self.req("/pair", "POST", {"code": code})
        self.assertEqual((st, out["error"]), (403, "expired"))
        self.assertNotIn("token", out)
        self.assertEqual(self.req("/watch", headers={"X-ClipBridge-Token": token})[0], 403)

    def test_pair_without_pending(self):
        self.clipd.PAIRS.cancel()
        st, out = self.req("/pair", "POST", {"code": "ABCDEFGH"})
        self.assertEqual((st, out["error"]), (403, "no_pending"))

    def test_pair_bad_body(self):
        self.clipd.PAIRS.start(HOST, 8787)
        r = urllib.request.Request(self.base + "/pair", data=b"not json", method="POST")
        with self.assertRaises(urllib.error.HTTPError) as cm:
            urllib.request.urlopen(r, timeout=5)
        self.assertEqual(cm.exception.code, 400)

    def test_mac_token_still_works(self):
        self.assertEqual(self.req("/watch", headers={"X-ClipBridge-Token": MAC_TOKEN})[0], 200)

    def test_random_token_rejected(self):
        self.assertEqual(self.req("/watch", headers={"X-ClipBridge-Token": pairing.new_token()})[0], 403)


class PairCliOutputTest(unittest.TestCase):
    """cli/clipbridge-pair 의 출력(QR·URI·안내문)에 토큰이 나오지 않는다. 맥 화면·스크롤 기록에 남지 않게."""

    def test_output_has_no_token(self):
        import subprocess
        tmp = tempfile.mkdtemp(prefix="cb-pair-cli-")
        env = {k: v for k, v in os.environ.items() if not k.startswith("CLIPBRIDGE_")}
        env.update({"CLIPBRIDGE_CONFIG": os.path.join(tmp, "clipbridge.env"), "CLIPBRIDGE_MAC_HOST": HOST,
                    "HOME": tmp, "PATH": "/usr/bin:/bin"})        # qrencode 가 없으면 QR 없이 안내만 찍는다
        cli = os.path.join(os.path.dirname(SERVER), "cli", "clipbridge-pair")
        r = subprocess.run([sys.executable, "-B", cli, "--no-wait", "--show-uri"], env=env,
                           capture_output=True, text=True, timeout=20)
        self.assertEqual(r.returncode, 0, r.stderr)
        pending = pairing.PairStore(tmp).pending()
        self.assertIsNotNone(pending)
        out = r.stdout + r.stderr
        self.assertNotIn(pending["token"], out)
        self.assertNotIn("token=", out)
        self.assertIn("clipbridge://pair?v=1&host=", out)       # --show-uri 로 찍은 URI 는 있다


if __name__ == "__main__":
    unittest.main()
