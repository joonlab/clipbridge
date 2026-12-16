"""폰 배터리·미디어·벨 — 맥 CLI(phone-battery·phone-media·phone-ring)와 도우미(cli/_phone_extras.py) 테스트.

실행: python3 -B -m unittest discover -s server/tests -v

- 도우미가 만드는 요청 본문이 protocol/fixtures 의 phone.* 요청과 같은지 본다.
- 셸 스크립트를 실제로 돌린다. 폰 대신 127.0.0.1 임의 포트의 가짜 폰 서버가 fixture 응답을 돌려주고,
  받은 요청(메서드·경로·헤더·본문)을 fixture 와 맞춘다.
- phone-battery 가 폰에 닿지 않을 때 맥 clipd(시험 모드, 가짜 백엔드)의 마지막 보고로 넘어가는지 본다.

진짜 폰·맥 clipd(8787/8788)·설정 파일은 건드리지 않는다. HOME 과 설정 폴더는 임시 폴더다.
"""
import http.server
import importlib.util
import json
import os
import shutil
import socket
import subprocess
import sys
import tempfile
import threading
import unittest
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
SERVER = os.path.dirname(HERE)
REPO = os.path.dirname(SERVER)
CLI = os.path.join(REPO, "cli")
FIXTURES = os.path.join(REPO, "protocol", "fixtures")
TOKEN = "e" * 48


def fixture(fid):
    with open(os.path.join(FIXTURES, fid + ".json"), encoding="utf-8") as f:
        return json.load(f)


def subst(v):
    if isinstance(v, str):
        return v.replace("{{TOKEN}}", TOKEN)
    if isinstance(v, dict):
        return {k: subst(x) for k, x in v.items()}
    if isinstance(v, list):
        return [subst(x) for x in v]
    return v


def load_helper():
    spec = importlib.util.spec_from_file_location("phone_extras", os.path.join(CLI, "_phone_extras.py"))
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def free_port():
    """지금 아무도 듣지 않는 127.0.0.1 포트(닿지 않는 폰 흉내)."""
    s = socket.socket()
    s.bind(("127.0.0.1", 0))
    port = s.getsockname()[1]
    s.close()
    return port


class FakePhone:
    """폰 수신 서버 흉내. routes: (메서드, 경로) → (상태, JSON). 받은 요청을 적어 둔다."""

    def __init__(self, routes):
        self.routes = routes
        self.requests = []
        outer = self

        class H(http.server.BaseHTTPRequestHandler):
            def _do(self, method):
                n = int(self.headers.get("Content-Length", 0) or 0)
                body = self.rfile.read(n) if n else b""
                outer.requests.append({"method": method, "path": self.path,
                                       "headers": {k.lower(): v for k, v in self.headers.items()}, "body": body})
                status, payload = outer.routes.get((method, self.path), (404, {"ok": False, "error": "not found"}))
                if self.headers.get("X-ClipBridge-Token") != TOKEN:
                    status, payload = 403, {"ok": False, "error": "forbidden"}
                out = json.dumps(payload, ensure_ascii=False).encode()
                self.send_response(status)
                self.send_header("Content-Type", "application/json; charset=utf-8")
                self.send_header("Content-Length", str(len(out)))
                self.end_headers()
                self.wfile.write(out)

            def do_GET(self):
                self._do("GET")

            def do_POST(self):
                self._do("POST")

            def log_message(self, *a):
                pass

        self.server = http.server.HTTPServer(("127.0.0.1", 0), H)
        self.port = self.server.server_address[1]
        threading.Thread(target=self.server.serve_forever, daemon=True).start()

    def close(self):
        self.server.shutdown()
        self.server.server_close()


class CliCase(unittest.TestCase):
    """임시 HOME 에서 cli 스크립트를 돌리는 공통 부분."""

    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="cb-extras-")
        os.makedirs(os.path.join(self.tmp, "config"), mode=0o700)
        self.phones = []

    def tearDown(self):
        for p in self.phones:
            p.close()
        shutil.rmtree(self.tmp, ignore_errors=True)

    def phone(self, routes):
        p = FakePhone(routes)
        self.phones.append(p)
        return p

    def run_cli(self, name, *args, phone_port=None, mac_port=None, stdin=""):
        env = {
            "PATH": "/usr/bin:/bin:/usr/sbin:/sbin",
            "HOME": self.tmp,
            "LANG": "en_US.UTF-8",
            "CLIPBRIDGE_CONFIG": os.path.join(self.tmp, "config", "clipbridge.env"),   # 없는 파일
            "CLIPBRIDGE_TOKEN": TOKEN,
            "CLIPBRIDGE_PHONE_HOST": "127.0.0.1",
            "CLIPBRIDGE_PHONE_PORT": str(phone_port or free_port()),
            "CLIPBRIDGE_MAC_HOST": "127.0.0.1" if mac_port else "",
            "CLIPBRIDGE_MAC_PORT": str(mac_port or 0),
        }
        return subprocess.run(["/bin/bash", os.path.join(CLI, name), *args], env=env, input=stdin,
                              capture_output=True, text=True, timeout=30)

    def assert_sent(self, phone, fx):
        """가짜 폰이 받은 요청이 fixture 요청과 같은지(헤더는 fixture 에 적힌 것만)."""
        req = subst(fx["request"])
        self.assertEqual(len(phone.requests), 1, phone.requests)
        got = phone.requests[0]
        self.assertEqual((got["method"], got["path"]), (req["method"], req["path"]))
        for k, v in req["headers"].items():
            self.assertEqual(got["headers"].get(k.lower()), v, f"헤더 {k}")
        if req["body"] is None:
            self.assertEqual(got["body"], b"")
        else:
            self.assertEqual(json.loads(got["body"].decode("utf-8")), req["body"]["json"])


class BatteryHelperTest(unittest.TestCase):
    def setUp(self):
        self.h = load_helper()

    def test_phone_battery_text(self):
        res = fixture("phone.battery.get")["response"]["json"]
        self.assertEqual(self.h.battery_line(res, "phone", short=True), ("📱 57%", True))
        text, ok = self.h.battery_line(res, "phone")
        self.assertTrue(ok)
        self.assertEqual(text, "폰 배터리 57% · 31.5℃")
        charging = dict(res, charging=True, plugged="usb", temp_c=None)
        self.assertEqual(self.h.battery_line(charging, "phone"), ("폰 배터리 57% · 충전 중(USB)", True))
        self.assertEqual(self.h.battery_line(charging, "phone", short=True), ("📱 57%⚡", True))

    def test_mac_battery_text(self):
        res = dict(fixture("mac.battery.get")["response"]["json"])
        res["battery"] = dict(res["battery"], received_at=1765000000)
        res["age_s"] = 300
        text, ok = self.h.battery_line(res, "mac")
        self.assertTrue(ok)
        self.assertIn("폰 배터리 80%", text)
        self.assertIn("5분 전 보고한 값", text)
        res["age_s"] = 7200
        self.assertEqual(self.h.battery_line(res, "mac", short=True), ("📱 80%⚡?", True), "오래된 값은 ? 를 붙인다")
        none = fixture("mac.battery.get.none")["response"]["json"]
        self.assertEqual(self.h.battery_line(none, "mac", short=True), ("📱 ?", False))
        self.assertFalse(self.h.battery_line({"ok": False, "error": "x"}, "phone")[1])


class PhoneBatteryCliTest(CliCase):
    def test_reads_phone_directly(self):
        fx = fixture("phone.battery.get")
        phone = self.phone({("GET", "/battery"): (200, fx["response"]["json"])})
        r = self.run_cli("phone-battery", phone_port=phone.port)
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertEqual(r.stdout.strip(), "폰 배터리 57% · 31.5℃")
        self.assert_sent(phone, fx)
        self.assertNotIn(TOKEN, r.stdout + r.stderr)

        r = self.run_cli("phone-battery", "--short", phone_port=phone.port)
        self.assertEqual(r.stdout.strip(), "📱 57%")
        r = self.run_cli("phone-battery", "--json", phone_port=phone.port)
        self.assertEqual(json.loads(r.stdout)["level"], 57)

    def test_falls_back_to_mac_clipd(self):
        """폰이 닿지 않으면 맥 clipd 의 마지막 보고. clipd 는 시험 모드(가짜 백엔드, 127.0.0.1 임의 포트)."""
        state = os.path.join(self.tmp, "state")
        env = {
            "PATH": "/usr/bin:/bin",
            "HOME": self.tmp,
            "CLIPBRIDGE_CONFIG": os.path.join(self.tmp, "config", "clipbridge.env"),
            "CLIPBRIDGE_TOKEN": TOKEN,
            "CLIPBRIDGE_STATE_DIR": state,
            "CLIPBRIDGE_INBOX": os.path.join(self.tmp, "inbox"),
            "CLIPBRIDGE_FAKE_MAC": "1",
            "CLIPBRIDGE_TEST_LISTEN": "127.0.0.1:0",
        }
        proc = subprocess.Popen([sys.executable, "-B", os.path.join(SERVER, "clipd.py")], env=env,
                                stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
        try:
            line = ""
            for _ in range(20):          # 앞에 로그 줄이 먼저 나온다
                line = proc.stdout.readline()
                if not line or line.startswith("LISTENING "):
                    break
            self.assertTrue(line.startswith("LISTENING "), line or proc.stderr.read())
            port = int(line.split()[1])
            base = f"http://127.0.0.1:{port}"

            # 보고 전: 빈 값이고, 짧은 표시는 «?»
            r = self.run_cli("phone-battery", "--short", mac_port=port)
            self.assertEqual((r.returncode, r.stdout.strip()), (1, "📱 ?"))

            # 폰 앱이 보내는 요청(mac.battery.post)을 그대로 보낸다
            req = subst(fixture("mac.battery.post")["request"])
            body = json.dumps(req["body"]["json"]).encode()
            with urllib.request.urlopen(urllib.request.Request(base + "/battery", data=body, method="POST",
                                                               headers=req["headers"]), timeout=5) as resp:
                self.assertEqual(json.load(resp), {"ok": True, "low": False})

            r = self.run_cli("phone-battery", mac_port=port)
            self.assertEqual(r.returncode, 0, r.stderr)
            self.assertEqual(r.stdout.strip(), "폰 배터리 57% · 31.5℃ · 폰이 방금 보고한 값")
            r = self.run_cli("phone-battery", "--short", mac_port=port)
            self.assertEqual(r.stdout.strip(), "📱 57%")
        finally:
            proc.terminate()
            proc.wait(timeout=5)
            proc.stdout.close()
            proc.stderr.close()

    def test_nothing_reachable(self):
        r = self.run_cli("phone-battery")
        self.assertEqual(r.returncode, 1)
        self.assertIn("닿지 않았다", r.stderr)


class MediaHelperTest(unittest.TestCase):
    def setUp(self):
        self.h = load_helper()

    def test_bodies_match_fixtures(self):
        self.assertEqual(self.h.media_body(self.h.media_action("toggle")),
                         fixture("phone.media.post")["request"]["body"]["json"])
        self.assertEqual(self.h.media_body(self.h.media_action("next"), "com.example.podcast"),
                         fixture("phone.media.post.package")["request"]["body"]["json"])
        self.assertEqual(self.h.media_body(self.h.media_action("prev")),
                         fixture("phone.media.no-session")["request"]["body"]["json"])
        self.assertIsNone(self.h.media_action("rewind"), "모르는 단어는 보내지 않는다")

    def test_texts(self):
        text, ok = self.h.media_text(fixture("phone.media.get")["response"]["json"])
        self.assertTrue(ok)
        self.assertEqual(text.splitlines(), [
            "▶ 표본 플레이어: 지어낸 곡 - 지어낸 가수 [재생 중]",
            "  패키지 com.example.player",
            "· 표본 팟캐스트: 지어낸 회차 [일시정지]",
        ])
        self.assertEqual(self.h.media_text({"ok": True, "access": False, "sessions": []})[1], False)
        self.assertEqual(self.h.media_result_text(fixture("phone.media.post")["response"]["json"]),
                         ("일시정지 → com.example.player", True))
        text, ok = self.h.media_result_text(fixture("phone.media.no-access")["response"]["json"])
        self.assertFalse(ok)
        self.assertIn("알림 접근", text)


class PhoneMediaCliTest(CliCase):
    def run_fixture(self, fid, *args):
        fx = fixture(fid)
        req = fx["request"]
        phone = self.phone({(req["method"], req["path"]): (fx["response"]["status"], fx["response"]["json"])})
        r = self.run_cli("phone-media", *args, phone_port=phone.port)
        self.assert_sent(phone, fx)
        self.assertNotIn(TOKEN, r.stdout + r.stderr)
        return r

    def test_status(self):
        r = self.run_fixture("phone.media.get")
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertIn("▶ 표본 플레이어: 지어낸 곡", r.stdout)

    def test_commands(self):
        r = self.run_fixture("phone.media.post", "toggle")
        self.assertEqual((r.returncode, r.stdout.strip()), (0, "일시정지 → com.example.player"))
        r = self.run_fixture("phone.media.post.package", "next", "--app", "com.example.podcast")
        self.assertEqual(r.returncode, 1)
        self.assertIn("지원하지 않는다", r.stdout)
        r = self.run_fixture("phone.media.no-session", "prev")
        self.assertEqual(r.returncode, 1)
        self.assertIn("재생 중인 미디어 앱이 없다", r.stdout)

    def test_bad_action_is_not_sent(self):
        phone = self.phone({})
        r = self.run_cli("phone-media", "rewind", phone_port=phone.port)
        self.assertEqual(r.returncode, 2)
        self.assertEqual(phone.requests, [])

    def test_phone_unreachable(self):
        r = self.run_cli("phone-media")
        self.assertEqual(r.returncode, 1)
        self.assertIn("못 닿는다", r.stderr)


class PhoneRingCliTest(CliCase):
    def test_bodies_match_fixtures(self):
        h = load_helper()
        self.assertEqual(h.ring_body(True, 20), fixture("phone.ring.post")["request"]["body"]["json"])
        self.assertEqual(h.ring_body(True, 600), fixture("phone.ring.post.long")["request"]["body"]["json"])
        self.assertEqual(h.ring_body(False), fixture("phone.ring.stop")["request"]["body"]["json"])
        self.assertEqual(h.ring_body(True), {"action": "start"}, "초를 안 주면 폰 기본값(30초)")

    def run_fixture(self, fid, *args):
        fx = fixture(fid)
        req = fx["request"]
        res = dict(fx["response"]["json"])
        if res.get("seconds") == "<int>":
            res["seconds"] = 17
        phone = self.phone({(req["method"], req["path"]): (fx["response"]["status"], res)})
        r = self.run_cli("phone-ring", *args, phone_port=phone.port)
        self.assert_sent(phone, fx)
        self.assertNotIn(TOKEN, r.stdout + r.stderr)
        return r

    def test_start_stop_status(self):
        r = self.run_fixture("phone.ring.post", "-s", "20")
        self.assertEqual((r.returncode, r.stdout.strip()), (0, "폰이 울리는 중(최대 20초). 끄기: phone-ring stop"))
        r = self.run_fixture("phone.ring.post.long", "--seconds", "600")
        self.assertIn("최대 120초", r.stdout)
        r = self.run_fixture("phone.ring.stop", "stop")
        self.assertEqual((r.returncode, r.stdout.strip()), (0, "폰 벨을 껐다"))
        r = self.run_fixture("phone.ring.get", "status")
        self.assertEqual(r.returncode, 0)
        self.assertIn("최대 17초", r.stdout)

    def test_bad_seconds_not_sent(self):
        phone = self.phone({})
        r = self.run_cli("phone-ring", "-s", "열", phone_port=phone.port)
        self.assertEqual(r.returncode, 2)
        self.assertEqual(phone.requests, [])

    def test_phone_unreachable(self):
        r = self.run_cli("phone-ring")
        self.assertEqual(r.returncode, 1)
        self.assertIn("못 닿는다", r.stderr)


class ClipdBatteryTest(unittest.TestCase):
    """clipd 의 배터리 검사와 «부족» 알림 규칙(내려올 때 한 번)."""

    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.mkdtemp(prefix="clipd-battery-")
        os.environ.update({
            "CLIPBRIDGE_CONFIG": os.path.join(cls.tmp, "config", "clipbridge.env"),
            "CLIPBRIDGE_TOKEN": TOKEN,
            "CLIPBRIDGE_STATE_DIR": cls.tmp,
            "CLIPBRIDGE_INBOX": os.path.join(cls.tmp, "inbox"),
            "CLIPBRIDGE_PHONE_HOST": "",
            "CLIPBRIDGE_FAKE_MAC": "1",
        })
        spec = importlib.util.spec_from_file_location("clipd_battery_test", os.path.join(SERVER, "clipd.py"))
        cls.c = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(cls.c)

    @classmethod
    def tearDownClass(cls):
        shutil.rmtree(cls.tmp, ignore_errors=True)

    def setUp(self):
        for p in (self.c.BATTERY_STATE, self.c.FAKE_NOTIFY):
            try:
                os.remove(p)
            except FileNotFoundError:
                pass

    def notes(self):
        try:
            with open(self.c.FAKE_NOTIFY, encoding="utf-8") as f:
                return [json.loads(x) for x in f.read().splitlines() if x]
        except FileNotFoundError:
            return []

    def test_clean_battery(self):
        ok = {"level": 50, "charging": True, "plugged": "ac", "temp_c": 30}
        self.assertEqual(self.c.clean_battery(ok), dict(ok, temp_c=30.0))
        self.assertEqual(self.c.clean_battery(dict(ok, temp_c=None))["temp_c"], None)
        for bad in (None, [], {}, dict(ok, level=101), dict(ok, level=-1), dict(ok, level="50"),
                    dict(ok, level=True), dict(ok, charging="yes"), dict(ok, plugged="solar"),
                    dict(ok, temp_c="hot"), dict(ok, temp_c=True), dict(ok, temp_c=500)):
            self.assertIsNone(self.c.clean_battery(bad), bad)

    def test_low_alert_once_on_the_way_down(self):
        s = {"charging": False, "plugged": "none", "temp_c": None}
        self.assertFalse(self.c.record_battery(dict(s, level=16)))
        self.assertTrue(self.c.record_battery(dict(s, level=15)))
        self.assertFalse(self.c.record_battery(dict(s, level=14)), "이미 낮던 값에서 더 내려가면 다시 알리지 않는다")
        self.assertFalse(self.c.record_battery(dict(s, level=14, charging=True, plugged="ac")), "충전 중이면 알리지 않는다")
        self.assertTrue(self.c.record_battery(dict(s, level=13)), "충전을 멈췄는데 여전히 낮으면 다시 알린다")
        self.assertFalse(self.c.record_battery(dict(s, level=40)))
        self.assertTrue(self.c.record_battery(dict(s, level=5)), "충분했다가 다시 내려오면 알린다")
        self.assertEqual([n["title"] for n in self.notes()], ["폰 배터리 15%", "폰 배터리 13%", "폰 배터리 5%"])


if __name__ == "__main__":
    unittest.main()
