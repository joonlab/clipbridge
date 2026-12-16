"""폰 사진·통화 — 맥 CLI(phone-photos·phone-call)와 도우미(cli/_phone_photos.py·_phone_extras.py) 테스트.

실행: python3 -B -m unittest discover -s server/tests -v

- 셸 스크립트를 실제로 돌린다. 폰 대신 127.0.0.1 임의 포트의 가짜 폰 서버가 protocol/fixtures 의 응답(JSON·바이트)을
  돌려주고, 받은 요청(메서드·경로·헤더·본문)을 fixture 와 맞춘다.
- 원본 받기는 끊긴 .part 에서 Range 로 이어 받는지, 이름(X-Filename)을 풀어 저장하는지 본다.
- 번호 규칙(dial_number)이 폰 쪽 Calls.dialNumber 와 같은 fixture 를 통과하는지 본다.

진짜 폰·맥 clipd(8787/8788)·설정 파일은 건드리지 않는다. HOME 과 설정 폴더는 임시 폴더다.
"""
import base64
import http.server
import importlib.util
import json
import os
import shutil
import socket
import subprocess
import tempfile
import threading
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.dirname(os.path.dirname(HERE))
CLI = os.path.join(REPO, "cli")
FIXTURES = os.path.join(REPO, "protocol", "fixtures")
TOKEN = "p" * 48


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


def load(name):
    spec = importlib.util.spec_from_file_location(name, os.path.join(CLI, name + ".py"))
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def free_port():
    s = socket.socket()
    s.bind(("127.0.0.1", 0))
    port = s.getsockname()[1]
    s.close()
    return port


def response_of(fx):
    """fixture 응답 → (상태, 헤더, 본문 bytes)"""
    res = fx["response"]
    headers = dict(res.get("headers", {}))
    if "base64" in res:
        body = base64.b64decode(res["base64"])
    elif "text" in res:
        body = res["text"].encode("utf-8")
    else:
        body = json.dumps(res["json"], ensure_ascii=False).encode("utf-8")
        headers.setdefault("Content-Type", "application/json; charset=utf-8")
    headers["Content-Length"] = str(len(body))
    return res["status"], headers, body


class FakePhone:
    """폰 수신 서버 흉내. routes: (메서드, 경로) → fixture 또는 함수(요청 → fixture). 받은 요청을 적어 둔다."""

    def __init__(self, routes):
        self.routes = routes
        self.requests = []
        outer = self

        class H(http.server.BaseHTTPRequestHandler):
            def _do(self, method):
                n = int(self.headers.get("Content-Length", 0) or 0)
                body = self.rfile.read(n) if n else b""
                req = {"method": method, "path": self.path,
                       "headers": {k.lower(): v for k, v in self.headers.items()}, "body": body}
                outer.requests.append(req)
                fx = outer.routes.get((method, self.path))
                if callable(fx):
                    fx = fx(req)
                if self.headers.get("X-ClipBridge-Token") != TOKEN:
                    status, headers, out = 403, {}, b'{"ok":false,"error":"forbidden"}'
                elif fx is None:
                    status, headers, out = 404, {}, b'{"ok":false,"error":"not found"}'
                else:
                    status, headers, out = response_of(fx)
                self.send_response(status)
                for k, v in headers.items():
                    self.send_header(k, v)
                if "Content-Length" not in headers:
                    self.send_header("Content-Length", str(len(out)))
                self.end_headers()
                self.wfile.write(out)

            def do_GET(self):
                self._do("GET")

            def do_POST(self):
                self._do("POST")

            def log_message(self, *a):
                pass

        self.server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), H)
        self.port = self.server.server_address[1]
        threading.Thread(target=self.server.serve_forever, daemon=True).start()

    def close(self):
        self.server.shutdown()
        self.server.server_close()


class CliCase(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="cb-photos-calls-")
        os.makedirs(os.path.join(self.tmp, "config"), mode=0o700)
        self.inbox = os.path.join(self.tmp, "inbox")
        self.phones = []

    def tearDown(self):
        for p in self.phones:
            p.close()
        shutil.rmtree(self.tmp, ignore_errors=True)

    def phone(self, routes):
        p = FakePhone(routes)
        self.phones.append(p)
        return p

    def run_cli(self, name, *args, phone_port=None):
        env = {
            "PATH": "/usr/bin:/bin:/usr/sbin:/sbin",
            "HOME": self.tmp,
            "LANG": "en_US.UTF-8",
            "CLIPBRIDGE_CONFIG": os.path.join(self.tmp, "config", "clipbridge.env"),   # 없는 파일
            "CLIPBRIDGE_TOKEN": TOKEN,
            "CLIPBRIDGE_PHONE_HOST": "127.0.0.1",
            "CLIPBRIDGE_PHONE_PORT": str(phone_port or free_port()),
            "CLIPBRIDGE_MAC_HOST": "",
            "CLIPBRIDGE_INBOX": self.inbox,
        }
        r = subprocess.run(["/bin/bash", os.path.join(CLI, name), *args], env=env,
                           capture_output=True, text=True, timeout=30)
        self.assertNotIn(TOKEN, r.stdout + r.stderr, "토큰이 출력에 찍혔다")
        return r

    def assert_sent(self, got, fx):
        """받은 요청 하나가 fixture 요청과 같은지(헤더는 fixture 에 적힌 것만)."""
        req = subst(fx["request"])
        self.assertEqual((got["method"], got["path"]), (req["method"], req["path"]))
        for k, v in req["headers"].items():
            self.assertEqual(got["headers"].get(k.lower()), v, f"헤더 {k}")
        if req["body"] is None:
            self.assertEqual(got["body"], b"")
        else:
            self.assertEqual(json.loads(got["body"].decode("utf-8")), req["body"]["json"])

    def route(self, fid):
        fx = fixture(fid)
        return {(fx["request"]["method"], fx["request"]["path"]): fx}


# ── 사진 ────────────────────────────────────────────────────────────────

class PhotosHelperTest(unittest.TestCase):
    def setUp(self):
        self.h = load("_phone_photos")

    def test_paths_match_fixtures(self):
        self.assertEqual(self.h.list_path("all", 2), fixture("phone.photos.list")["request"]["path"])
        self.assertEqual(self.h.list_path("all", 2, "1699999990.41"), fixture("phone.photos.list.next")["request"]["path"])
        self.assertEqual(self.h.list_path("-1739773001", 5), "/photos?album=-1739773001&limit=5")
        # 폰이 400 을 주는 요청(phone.photos.bad)은 맥 CLI 가 아예 만들지 않는다
        for bad in (("all", 999), ("all", 0), ("../x", 5), ("all", 5, "1.2.3"), ("all", 5, "a.b"),
                    ("all", 5, None, "audio")):
            with self.assertRaises(ValueError, msg=str(bad)):
                self.h.list_path(*bad)
        # 종류: all 이면 쿼리에 넣지 않는다(예전 앱도 받는 모양), 아니면 kind= 를 붙인다
        self.assertEqual(self.h.list_path("all", 2, None, "video"), fixture("phone.photos.list.video")["request"]["path"])
        self.assertEqual(self.h.list_path("all", 2, None, "all"), fixture("phone.photos.list")["request"]["path"])
        self.assertEqual(self.h.albums_path("all"), fixture("phone.photos.albums")["request"]["path"])
        self.assertEqual(self.h.albums_path("photo"), "/photos/albums?kind=photo")
        with self.assertRaises(ValueError):
            self.h.albums_path("gif")

    def test_texts(self):
        text, ok = self.h.albums_text(fixture("phone.photos.albums")["response"]["json"])
        self.assertTrue(ok)
        self.assertIn("Camera", text)
        self.assertIn("모든 사진", text)
        text, ok = self.h.list_text(fixture("phone.photos.list")["response"]["json"])
        self.assertTrue(ok)
        self.assertIn("4000x3000", text)
        self.assertIn("다음: 1699999990.41", text)
        lines = text.splitlines()
        self.assertIn("사진", lines[0])
        self.assertIn("동영상 0:13", lines[1])          # 12500ms → 0:13
        self.assertIn("1920x1080", lines[1])
        text, ok = self.h.list_text({"ok": True, "access": "none", "items": [], "next": None})
        self.assertFalse(ok)
        self.assertIn("사진·동영상 보기", text)
        # 동영상 권한만 없을 때 알려 준다
        resp = dict(fixture("phone.photos.list")["response"]["json"], readable=["photo"])
        self.assertIn("동영상 권한이 없어", self.h.list_text(resp)[0])
        # 예전 앱 응답(kind·readable 없음)도 읽는다
        old = {"ok": True, "access": "full", "next": None,
               "items": [{"id": "1", "name": "a.jpg", "taken_ms": 0, "size": 1, "width": 1, "height": 1}]}
        text, ok = self.h.list_text(old)
        self.assertTrue(ok)
        self.assertIn("사진", text)
        self.assertNotIn("권한이 없어", text)
        self.assertEqual(self.h._duration(3_725_000), "1:02:05")
        self.assertEqual(self.h._duration(None), "")
        text, ok = self.h.list_text(fixture("phone.photos.bad")["response"]["json"])
        self.assertFalse(ok)

    def test_safe_name(self):
        self.assertEqual(self.h._safe_name("..%2F..%2Fetc%2Fpasswd", "x"), "passwd")
        self.assertEqual(self.h._safe_name(".hidden", "x"), "hidden")
        self.assertEqual(self.h._safe_name("", "phone-photo-1.jpg"), "phone-photo-1.jpg")
        self.assertEqual(self.h._safe_name(fixture("phone.photos.original")["response"]["headers"]["X-Filename"], "x"),
                         fixture("phone.photos.original")["effect"]["photo_file"]["name"])


class PhonePhotosCliTest(CliCase):
    def test_albums(self):
        phone = self.phone(self.route("phone.photos.albums"))
        r = self.run_cli("phone-photos", "albums", phone_port=phone.port)
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assert_sent(phone.requests[0], fixture("phone.photos.albums"))
        self.assertIn("Screenshots", r.stdout)

    def test_list_and_next_page(self):
        phone = self.phone({**self.route("phone.photos.list"), **self.route("phone.photos.list.next")})
        r = self.run_cli("phone-photos", "list", "--limit", "2", phone_port=phone.port)
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assert_sent(phone.requests[0], fixture("phone.photos.list"))
        cursor = r.stdout.strip().splitlines()[-1].split()[1]
        r = self.run_cli("phone-photos", "list", "all", "--limit", "2", "--cursor", cursor, phone_port=phone.port)
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assert_sent(phone.requests[1], fixture("phone.photos.list.next"))
        self.assertNotIn("다음:", r.stdout)

    def test_list_videos_only(self):
        fx = fixture("phone.photos.list.video")
        phone = self.phone(self.route("phone.photos.list.video"))
        r = self.run_cli("phone-photos", "list", "--kind", "video", "--limit", "2", phone_port=phone.port)
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assert_sent(phone.requests[0], fx)
        self.assertIn("동영상", r.stdout)
        self.assertIn("표본 동영상 2.mp4", r.stdout)

    def test_albums_kind(self):
        fx = fixture("phone.photos.albums")
        phone = self.phone({("GET", "/photos/albums?kind=photo"): dict(fx, response=dict(
            fx["response"], json=dict(fx["response"]["json"], albums=[{"id": "all", "name": "모든 사진", "count": 1, "cover": "42"}])))})
        r = self.run_cli("phone-photos", "albums", "--kind", "photo", phone_port=phone.port)
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertEqual(phone.requests[0]["path"], "/photos/albums?kind=photo")
        self.assertIn("모든 사진", r.stdout)

    def test_bad_list_not_sent(self):
        phone = self.phone({})
        for args in (("--limit", "999"), ("--limit", "x"), ("--cursor", "nope"), ("a/b",), ("--kind", "audio")):
            r = self.run_cli("phone-photos", "list", *args, phone_port=phone.port)
            self.assertEqual(r.returncode, 2, args)
        self.assertEqual(phone.requests, [])

    def test_get_original(self):
        fx = fixture("phone.photos.original")
        phone = self.phone(self.route("phone.photos.original"))
        r = self.run_cli("phone-photos", "get", "42", phone_port=phone.port)
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assert_sent(phone.requests[0], fx)
        self.assertNotIn("range", phone.requests[0]["headers"])
        want = fx["effect"]["photo_file"]
        path = os.path.join(self.inbox, want["name"])
        self.assertEqual(r.stdout.strip(), path)
        with open(path, encoding="utf-8") as f:
            self.assertEqual(f.read(), want["text"])
        self.assertEqual([n for n in os.listdir(self.inbox) if n.endswith(".part")], [])
        # 같은 이름이 있으면 번호를 붙인다
        r = self.run_cli("phone-photos", "get", "42", phone_port=phone.port)
        self.assertTrue(r.stdout.strip().endswith("표본 사진 1 (2).jpg"), r.stdout)

    def test_get_resumes_from_part(self):
        fx = fixture("phone.photos.original.range")
        os.makedirs(self.inbox)
        with open(os.path.join(self.inbox, ".phone-photo-42.part"), "w", encoding="utf-8") as f:
            f.write(fx["setup"]["photo_part"]["text"])
        phone = self.phone(self.route("phone.photos.original.range"))
        r = self.run_cli("phone-photos", "get", "42", "-o", self.inbox, phone_port=phone.port)
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assert_sent(phone.requests[0], fx)          # Range: bytes=N- 를 실었다
        want = fx["effect"]["photo_file"]
        with open(os.path.join(self.inbox, want["name"]), encoding="utf-8") as f:
            self.assertEqual(f.read(), want["text"])

    def test_get_gone(self):
        phone = self.phone(self.route("phone.photos.gone"))
        r = self.run_cli("phone-photos", "get", "99", phone_port=phone.port)
        self.assertEqual(r.returncode, 1)
        self.assertIn("그 사진(동영상)이 없거나", r.stderr)
        self.assertFalse(os.path.exists(os.path.join(self.inbox, ".phone-photo-99.part")) and
                         os.path.getsize(os.path.join(self.inbox, ".phone-photo-99.part")) > 0)

    def test_get_bad_id_not_sent(self):
        phone = self.phone({})
        r = self.run_cli("phone-photos", "get", "../42", phone_port=phone.port)
        self.assertEqual(r.returncode, 2)
        self.assertEqual(phone.requests, [])

    def test_thumb(self):
        fx = fixture("phone.photos.thumb")
        phone = self.phone(self.route("phone.photos.thumb"))
        out = os.path.join(self.tmp, "t.jpg")
        r = self.run_cli("phone-photos", "thumb", "42", "-o", out, phone_port=phone.port)
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assert_sent(phone.requests[0], fx)
        with open(out, "rb") as f:
            self.assertEqual(f.read(), base64.b64decode(fx["response"]["base64"]))

    def test_phone_unreachable(self):
        r = self.run_cli("phone-photos", "albums")
        self.assertEqual(r.returncode, 1)
        self.assertIn("못 닿는다", r.stderr)


# ── 통화 ────────────────────────────────────────────────────────────────

class CallHelperTest(unittest.TestCase):
    def setUp(self):
        self.h = load("_phone_extras")

    def test_dial_rule_matches_fixtures(self):
        good = fixture("phone.call-dial.post")["request"]["body"]["json"]["number"]
        bad = fixture("phone.call-dial.bad")["request"]["body"]["json"]["number"]
        self.assertEqual(self.h.dial_number(good), good)
        self.assertIsNone(self.h.dial_number(bad))
        # 폰 쪽 CallsTest.numbers 와 같은 경계값
        self.assertEqual(self.h.dial_number("02-1234-5678"), "0212345678")
        self.assertEqual(self.h.dial_number("+82 (10) 1234.5678"), "+821012345678")
        self.assertEqual(self.h.dial_number("*123#"), "*123#")
        for b in (None, "", "1", "12+34", "++12", "1" * 21, "12a3", "tel:123", "12345;rm"):
            self.assertIsNone(self.h.dial_number(b), b)

    def test_call_texts(self):
        resp = fixture("phone.call.get")["response"]["json"]
        text, ok = self.h.call_text(resp)
        self.assertTrue(ok)
        self.assertEqual(text, "📞 지어낸 이름 [전화 옴] — 받기 · 거절")
        self.assertEqual(self.h.call_pick(resp, "answer"), resp["calls"][0]["key"])
        self.assertIsNone(self.h.call_pick(resp, "hang_up"))
        self.assertEqual(self.h.call_text({"ok": True, "access": False, "calls": []})[1], False)
        self.assertEqual(self.h.call_action("hangup"), "hang_up")
        self.assertIsNone(self.h.call_action("mute"))


class PhoneCallCliTest(CliCase):
    def test_status(self):
        phone = self.phone(self.route("phone.call.get"))
        r = self.run_cli("phone-call", "status", phone_port=phone.port)
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertIn("전화 옴", r.stdout)
        self.assert_sent(phone.requests[0], fixture("phone.call.get"))

    def test_answer_picks_ringing_call(self):
        phone = self.phone({**self.route("phone.call.get"), **self.route("phone.call-action.post")})
        r = self.run_cli("phone-call", "answer", phone_port=phone.port)
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertEqual(len(phone.requests), 2)
        self.assert_sent(phone.requests[1], fixture("phone.call-action.post"))
        self.assertIn("받기", r.stdout)

    def test_decline_gone(self):
        fx = fixture("phone.call-action.gone")
        key = fx["request"]["body"]["json"]["key"]
        phone = self.phone(self.route("phone.call-action.gone"))
        r = self.run_cli("phone-call", "decline", "--key", key, phone_port=phone.port)
        self.assertEqual(r.returncode, 1)
        self.assert_sent(phone.requests[0], fx)
        self.assertIn("이미 끝났다", r.stdout)

    def test_hangup_without_call_sends_nothing(self):
        phone = self.phone(self.route("phone.call.get"))      # 수신 중이라 끊기 버튼이 없다
        r = self.run_cli("phone-call", "hangup", phone_port=phone.port)
        self.assertEqual(r.returncode, 1)
        self.assertEqual([q["method"] for q in phone.requests], ["GET"])
        self.assertIn("누를 통화가 없다", r.stderr)

    def _dial(self, fid, opened):
        fx = fixture(fid)
        body = dict(fx["response"]["json"], opened=opened, note="표본")
        phone = self.phone({("POST", "/call/dial"): lambda req: dict(fx, response={"status": 200, "json": body})})
        r = self.run_cli("phone-call", "12-345", phone_port=phone.port)
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assert_sent(phone.requests[0], fx)
        return r.stdout

    def test_dial_calls_directly(self):
        """«전화 걸기» 권한이 있으면 폰이 바로 건다(mode=call)."""
        self.assertIn("전화를 걸었다", self._dial("phone.call-dial.post", True))
        self.assertIn("바로 전화가 걸린다", self._dial("phone.call-dial.post", False))

    def test_dial_fallback_says_why(self):
        """권한이 없으면 다이얼러로 폴백하고, 맥 CLI 는 그 사실과 켜는 곳을 알려 준다."""
        out = self._dial("phone.call-dial.fallback", True)
        self.assertIn("다이얼러에 번호를 채웠다", out)
        self.assertIn("전화 걸기", out)
        self.assertIn("다이얼러에 번호가 채워진다", self._dial("phone.call-dial.fallback", False))

    def test_dial_old_app_reply(self):
        """mode 가 없는 예전 앱 응답도 읽는다(늘 다이얼러)."""
        text, ok = load("_phone_extras").dial_result_text({"ok": True, "opened": True, "note": "x"})
        self.assertTrue(ok)
        self.assertEqual(text, "폰 다이얼러에 번호를 채웠다. 폰에서 통화 버튼을 누를 것")

    def test_bad_number_not_sent(self):
        phone = self.phone({})
        r = self.run_cli("phone-call", "call me", phone_port=phone.port)
        self.assertEqual(r.returncode, 2)
        self.assertEqual(phone.requests, [])


if __name__ == "__main__":
    unittest.main()
