"""프로토콜 계약 테스트(맥 쪽). protocol/fixtures/*.json 을 읽어 clipd 가 같은 형식으로 주고받는지 본다.

실행: python3 -B -m unittest discover -s server/tests -v

폰 앱 쪽은 android/app/src/test/.../ProtocolFixtureTest.kt 가 같은 파일을 읽는다.
규칙은 protocol/PROTOCOL.md «fixture» 절.

- server=mac 인 fixture: 요청을 그대로 clipd 에 보내고, 응답(상태·JSON)과 효과(클립보드·받은 파일·알림)를 맞춘다.
- server=phone 이고 client=clipd 인 fixture: clipd 의 push_to_phone 이 보내는 요청이 fixture 와 같은지 가짜 폰으로 받아 본다.
  알림 답장·버튼·닫기(phone.notify-*)는 가짜 alerter 가 setup.alerter_output 을 내게 해서 clipd 가 보내는 요청을 맞춘다.
- 나머지 server=phone fixture: CLI 가 만드는 값(파일 이름 인코딩·문자 JSON)이 fixture 와 맞는지 본다.
- clipd.py 에 있는 경로마다 fixture 가 하나 이상 있어야 한다(새 엔드포인트를 넣으면 fixture 도 넣는다).

진짜 맥 클립보드·알림센터를 건드리지 않고(CLIPBRIDGE_FAKE_MAC=1), 127.0.0.1 임의 포트와 임시 폴더만 쓴다.
"""
import base64
import glob
import http.server
import importlib.util
import json
import os
import re
import shutil
import tempfile
import threading
import unittest
import urllib.error
import urllib.parse
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
SERVER = os.path.dirname(HERE)
REPO = os.path.dirname(SERVER)
CLIPD = os.path.join(SERVER, "clipd.py")
FIXTURES = os.path.join(REPO, "protocol", "fixtures")
TOKEN = "f" * 48

# APK 받기 페이지(HTML, Basic 인증)는 JSON 프로토콜이 아니라서 fixture 를 두지 않는다. test_clipd.py 가 본다.
NO_FIXTURE_ROUTES = {"/", "/apk", "/apk/"}


def load_fixtures():
    out = {}
    for path in sorted(glob.glob(os.path.join(FIXTURES, "*.json"))):
        with open(path, encoding="utf-8") as f:
            d = json.load(f)
        if "request" in d:
            out[d["id"]] = d
    return out


def subst(v, token):
    """{{TOKEN}} 자리를 시험 토큰으로 바꾼다(문자열·dict·list 안까지)."""
    if isinstance(v, str):
        return v.replace("{{TOKEN}}", token)
    if isinstance(v, dict):
        return {k: subst(x, token) for k, x in v.items()}
    if isinstance(v, list):
        return [subst(x, token) for x in v]
    return v


def match(expected, actual, where="$"):
    """fixture 응답과 실제 값을 비교한다. 틀린 곳 목록을 돌려준다.

    자리표시: "<string>" "<bool>" "<int>" "<bool|null>" "<object>" "<list>" — 값 대신 형식만 본다."""
    if expected == "<string>":
        return [] if isinstance(actual, str) else [f"{where}: 문자열이어야 한다 ({actual!r})"]
    if expected == "<bool>":
        return [] if isinstance(actual, bool) else [f"{where}: 참/거짓이어야 한다 ({actual!r})"]
    if expected == "<int>":
        ok = isinstance(actual, int) and not isinstance(actual, bool)
        return [] if ok else [f"{where}: 정수여야 한다 ({actual!r})"]
    if expected == "<bool|null>":
        return [] if actual is None or isinstance(actual, bool) else [f"{where}: 참/거짓/null ({actual!r})"]
    if expected == "<list>":
        return [] if isinstance(actual, list) else [f"{where}: 배열이어야 한다 ({actual!r})"]
    if expected == "<object>":
        return [] if isinstance(actual, dict) else [f"{where}: 객체여야 한다 ({actual!r})"]
    if isinstance(expected, dict):
        if not isinstance(actual, dict):
            return [f"{where}: 객체여야 한다 ({actual!r})"]
        probs = []
        if set(expected) != set(actual):
            probs.append(f"{where}: 키가 다르다 — 빠짐 {sorted(set(expected) - set(actual))}, "
                         f"남음 {sorted(set(actual) - set(expected))}")
        for k in expected:
            if k in actual:
                probs += match(expected[k], actual[k], f"{where}.{k}")
        return probs
    if isinstance(expected, list):
        if not isinstance(actual, list) or len(expected) != len(actual):
            return [f"{where}: 배열 길이가 다르다 ({actual!r})"]
        probs = []
        for i, (e, a) in enumerate(zip(expected, actual)):
            probs += match(e, a, f"{where}[{i}]")
        return probs
    # bool 과 정수(True == 1)를 섞지 않는다
    if type(expected) is not type(actual) and not (isinstance(expected, (int, float)) and
                                                   isinstance(actual, (int, float)) and
                                                   not isinstance(expected, bool) and not isinstance(actual, bool)):
        return [f"{where}: {expected!r} 이어야 하는데 {actual!r}"]
    return [] if expected == actual else [f"{where}: {expected!r} 이어야 하는데 {actual!r}"]


def body_bytes(body):
    if body is None:
        return None
    if "text" in body:
        return body["text"].encode("utf-8")
    if "json" in body:
        return json.dumps(body["json"], ensure_ascii=False).encode("utf-8")
    if "base64" in body:
        return base64.b64decode(body["base64"])
    raise ValueError(f"모르는 body 형식: {body}")


def _load_clipd(tmp):
    os.environ.update({
        "CLIPBRIDGE_CONFIG": os.path.join(tmp, "config", "clipbridge.env"),   # 없는 파일 — 진짜 설정을 읽지 않는다
        "CLIPBRIDGE_TOKEN": TOKEN,
        "CLIPBRIDGE_STATE_DIR": tmp,
        "CLIPBRIDGE_INBOX": os.path.join(tmp, "inbox"),
        "CLIPBRIDGE_PHONE_HOST": "",
        "CLIPBRIDGE_FAKE_MAC": "1",
    })
    os.makedirs(os.path.join(tmp, "config"), exist_ok=True)
    spec = importlib.util.spec_from_file_location("clipd_fixture_test", CLIPD)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


class FakePhone:
    """폰 수신 서버 대신 요청을 받아 적고 phone.clip.post 응답을 돌려준다(127.0.0.1 임의 포트)."""

    def __init__(self, responses=None):
        self.requests = []
        self.responses = responses or {}      # 경로 → (상태, JSON). 없으면 /clip 응답 모양
        outer = self

        class H(http.server.BaseHTTPRequestHandler):
            def do_POST(self):
                n = int(self.headers.get("Content-Length", 0))
                body = self.rfile.read(n)
                outer.requests.append({"method": "POST", "path": self.path,
                                       "headers": dict(self.headers.items()), "body": body})
                text = body.decode("utf-8", "replace")
                status, payload = outer.responses.get(
                    self.path, (200, {"ok": True, "chars": len(text.encode("utf-16-le")) // 2}))
                out = json.dumps(payload, ensure_ascii=False).encode()
                self.send_response(status)
                self.send_header("Content-Type", "application/json; charset=utf-8")
                self.send_header("Content-Length", str(len(out)))
                self.end_headers()
                self.wfile.write(out)

            def log_message(self, *a):
                pass

        self.server = http.server.HTTPServer(("127.0.0.1", 0), H)
        self.port = self.server.server_address[1]
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()

    def close(self):
        self.server.shutdown()
        self.server.server_close()


class MacFixtureTest(unittest.TestCase):
    """server=mac fixture 를 clipd 에 그대로 보낸다."""

    @classmethod
    def setUpClass(cls):
        cls.fixtures = load_fixtures()
        cls.tmp = tempfile.mkdtemp(prefix="clipd-fixture-")
        cls.clipd = _load_clipd(cls.tmp)
        assert cls.clipd.FAKE_MAC, "가짜 백엔드가 켜지지 않았다"
        cls.server = cls.clipd.QuietHTTPServer(("127.0.0.1", 0), cls.clipd.Handler)
        cls.base = f"http://127.0.0.1:{cls.server.server_address[1]}"
        threading.Thread(target=cls.server.serve_forever, daemon=True).start()

    @classmethod
    def tearDownClass(cls):
        cls.server.shutdown()
        cls.server.server_close()
        shutil.rmtree(cls.tmp, ignore_errors=True)

    # ── 준비 ──────────────────────────────────────────────────────────────

    def _reset(self):
        c = self.clipd
        c._call_buttons.clear()
        c._call_state.clear()
        c.OPEN_SCHEMES = ()
        for p in (c.FAKE_CLIPBOARD, c.FAKE_NOTIFY, c.WATCH_STATE, c.NOTIFY_FILTER, c.NOTIFY_STATS,
                  c.PAIRS.pending_path, c.PAIRS.devices_path):
            try:
                os.remove(p)
            except FileNotFoundError:
                pass
        shutil.rmtree(c.INBOX, ignore_errors=True)
        for p in (c.FAKE_CLIPBOARD_IMAGE, c.FAKE_OPEN, c.UPLOADS.received_path, c.BATTERY_STATE):
            try:
                os.remove(p)
            except FileNotFoundError:
                pass
        shutil.rmtree(c.transfer.outbox_dir(c.STATE_DIR), ignore_errors=True)
        shutil.rmtree(os.path.join(self.tmp, "offered"), ignore_errors=True)
        c.PHONE_HOST = ""
        c.PHONE_PORT = 8788

    def _setup(self, fx):
        c = self.clipd
        s = fx.get("setup", {})
        if "mac_clipboard" in s:
            c.mac_copy(s["mac_clipboard"])
        if "watch" in s:
            c.set_watch(s["watch"] == "on")
        if "open_schemes" in s:
            # 설정 CLIPBRIDGE_OPEN_SCHEMES 를 이 값으로 둔 것과 같게
            c.OPEN_SCHEMES = c.parse_open_schemes(s["open_schemes"])[0]
        phone = None
        if s.get("phone") == "fake":
            phone = FakePhone()
            c.PHONE_HOST, c.PHONE_PORT = "127.0.0.1", phone.port
        if "upload_part" in s:
            # 폰이 앞서 보내다 끊긴 조각
            part = c.UPLOADS.part_path(s["upload_part"]["id"])
            os.makedirs(os.path.dirname(part), exist_ok=True)
            with open(part, "wb") as f:
                f.write(s["upload_part"]["text"].encode("utf-8"))
        if "offer" in s:
            # cli/file2phone 이 내보낼 목록에 올린 파일
            folder = os.path.join(self.tmp, "offered")
            os.makedirs(folder, exist_ok=True)
            path = os.path.join(folder, s["offer"]["name"])
            with open(path, "w", encoding="utf-8") as f:
                f.write(s["offer"]["text"])
            c.transfer.offer(c.STATE_DIR, path)
        if "battery" in s:
            # 폰이 앞서 보고한 배터리
            with open(c.BATTERY_STATE, "w", encoding="utf-8") as f:
                json.dump(dict(s["battery"], received_at=int(__import__("time").time())), f)
        if "pairing" in s:
            p = s["pairing"]
            pairing = c.pairing
            old = pairing.new_code, pairing.new_token
            pairing.new_code, pairing.new_token = (lambda: p["code"]), (lambda: p["token"])
            try:
                c.PAIRS.start("100.101.102.103", 8787)
            finally:
                pairing.new_code, pairing.new_token = old
        return phone

    def _send(self, req):
        data = body_bytes(req["body"])
        headers = subst(req["headers"], TOKEN)
        r = urllib.request.Request(self.base + req["path"], data=data, method=req["method"], headers=headers)
        try:
            with urllib.request.urlopen(r, timeout=5) as resp:
                return resp.status, resp.read().decode("utf-8"), dict(resp.headers.items())
        except urllib.error.HTTPError as e:
            return e.code, e.read().decode("utf-8"), dict(e.headers.items())

    # ── 효과 ──────────────────────────────────────────────────────────────

    def _check_effect(self, fx, phone):
        c = self.clipd
        for k, v in fx.get("effect", {}).items():
            if k == "mac_clipboard":
                if v is None:
                    self.assertFalse(os.path.exists(c.FAKE_CLIPBOARD), "거절된 요청이 클립보드를 썼다")
                else:
                    self.assertEqual(c.mac_paste(), v)
            elif k == "watch":
                self.assertEqual(c.watch_enabled(), v)
            elif k == "inbox_file":
                with open(os.path.join(c.INBOX, v["name"]), encoding="utf-8") as f:
                    self.assertEqual(f.read(), v["text"])
            elif k == "mac_notification":
                with open(c.FAKE_NOTIFY, encoding="utf-8") as f:
                    last = json.loads(f.read().strip().splitlines()[-1])
                self.assertEqual(last, v)
            elif k == "phone_clip":
                self.assertIsNotNone(phone)
                self.assertEqual([r["body"].decode("utf-8") for r in phone.requests], [v])
            elif k == "upload_offset":
                self.assertEqual(c.UPLOADS.offset(v["id"]), v["offset"], "받는 중인 .part 크기")
            elif k == "mac_clipboard_image":
                if v is None:
                    self.assertFalse(os.path.exists(c.FAKE_CLIPBOARD_IMAGE), "거절된 요청이 클립보드 이미지를 썼다")
                else:
                    with open(c.FAKE_CLIPBOARD_IMAGE, "rb") as f:
                        self.assertEqual(f.read(), base64.b64decode(v))
            elif k == "mac_opened":
                if v is None:
                    self.assertFalse(os.path.exists(c.FAKE_OPEN), "거절된 주소를 열었다")
                else:
                    with open(c.FAKE_OPEN, encoding="utf-8") as f:
                        self.assertEqual(json.loads(f.read().strip().splitlines()[-1]), {"url": v})
            elif k == "mac_battery":
                got = c.read_battery()
                self.assertIsNotNone(got, "배터리가 저장되지 않았다")
                got.pop("received_at")
                self.assertEqual(match(v, got), [], "저장된 배터리")
            elif k == "device_token":
                self.assertIsNotNone(c.PAIRS.find_by_token(v), "페어링한 기기가 저장되지 않았다")
            else:
                self.fail(f"모르는 effect: {k}")

    # ── 테스트 ────────────────────────────────────────────────────────────

    def test_mac_fixtures(self):
        mac = [fx for fx in self.fixtures.values() if fx["server"] == "mac"]
        self.assertGreater(len(mac), 10)
        for fx in mac:
            with self.subTest(fx["id"]):
                self._reset()
                phone = self._setup(fx)
                try:
                    status, text, headers = self._send(fx["request"])
                    want = fx["response"]
                    self.assertEqual(status, want["status"], text)
                    if want.get("json") is not None:
                        probs = match(subst(want["json"], TOKEN), json.loads(text))
                        self.assertEqual(probs, [], f"{fx['id']} 응답이 fixture 와 다르다")
                    elif "text" in want:
                        self.assertEqual(text, want["text"])
                    else:
                        self.assertEqual(text, "", "본문이 없어야 한다")
                    got_h = {k.lower(): v for k, v in headers.items()}
                    for k, v in want.get("headers", {}).items():
                        self.assertEqual(got_h.get(k.lower()), v, f"응답 헤더 {k}")
                    self._check_effect(fx, phone)
                finally:
                    if phone:
                        phone.close()
        self._reset()

    def test_push_to_phone_matches_phone_clip_fixture(self):
        """clipd → 폰 POST /clip 의 모양이 phone.clip.post 와 같다(폰 앱이 같은 fixture 로 읽는다)."""
        fx = self.fixtures["phone.clip.post"]
        req = fx["request"]
        self._reset()
        phone = FakePhone()
        c = self.clipd
        c.PHONE_HOST, c.PHONE_PORT = "127.0.0.1", phone.port
        try:
            ok, msg = c.push_to_phone(req["body"]["text"])
            self.assertTrue(ok, msg)
            self.assertEqual(len(phone.requests), 1)
            got = phone.requests[0]
            self.assertEqual(got["method"], req["method"])
            self.assertEqual(got["path"], req["path"])
            self.assertEqual(got["body"], body_bytes(req["body"]))
            sent = {k.lower(): v for k, v in got["headers"].items()}
            for k, v in subst(req["headers"], TOKEN).items():
                self.assertEqual(sent.get(k.lower()), v, f"헤더 {k}")
        finally:
            phone.close()
            self._reset()

    def test_push_image_matches_phone_clip_image_fixture(self):
        """clipd → 폰 POST /clip-image 의 모양이 phone.clip-image.post 와 같다."""
        fx = self.fixtures["phone.clip-image.post"]
        req = fx["request"]
        self._reset()
        phone = FakePhone({"/clip-image": (200, {"ok": True, "bytes": len(body_bytes(req["body"]))})})
        c = self.clipd
        c.PHONE_HOST, c.PHONE_PORT = "127.0.0.1", phone.port
        try:
            ok, msg = c.push_image_to_phone(body_bytes(req["body"]))
            self.assertTrue(ok, msg)
            got = phone.requests[0]
            self.assertEqual((got["method"], got["path"], got["body"]),
                             (req["method"], req["path"], body_bytes(req["body"])))
            sent = {k.lower(): v for k, v in got["headers"].items()}
            for k, v in subst(req["headers"], TOKEN).items():
                self.assertEqual(sent.get(k.lower()), v, f"헤더 {k}")
            # PNG 가 아니거나 상한을 넘으면 보내지 않는다
            self.assertFalse(c.push_image_to_phone(b"GIF89a....")[0])
            self.assertFalse(c.push_image_to_phone(c.PNG_MAGIC + b"\0" * c.MAX_CLIP_IMAGE_BYTES)[0])
            self.assertEqual(len(phone.requests), 1)
        finally:
            phone.close()
            self._reset()

    def test_alerter_results_match_phone_notify_fixtures(self):
        """맥 알림에서 답장·버튼·닫기를 하면 clipd 가 폰에 보내는 요청이 phone.notify-* 와 같다.

        알림은 mac.notify.post.actions 를 그대로 /notify 로 보내 띄우고, 가짜 alerter 가 setup.alerter_output 을 낸다."""
        import macnotify
        show = self.fixtures["mac.notify.post.actions"]["request"]
        ids = sorted(i for i, fx in self.fixtures.items()
                     if fx["server"] == "phone" and fx["client"] == "clipd" and "alerter_output" in fx.get("setup", {}))
        self.assertGreaterEqual(len(ids), 4)
        c = self.clipd
        for fid in ids:
            fx = self.fixtures[fid]
            req = fx["request"]
            with self.subTest(fid):
                self._reset()
                folder = tempfile.mkdtemp(prefix="fake-alerter-", dir=self.tmp)
                alerter = os.path.join(folder, "alerter")
                with open(os.path.join(folder, "out.json"), "w", encoding="utf-8") as f:
                    json.dump(fx["setup"]["alerter_output"], f, ensure_ascii=False)
                with open(alerter, "w", encoding="utf-8") as f:
                    f.write(f'#!/bin/sh\n[ "$1" = "--json" ] && cat "{folder}/out.json"\nexit 0\n')
                os.chmod(alerter, 0o700)
                got = []
                done = threading.Event()

                def on_result(key, res):
                    got.append(c.send_alert_result(key, res))
                    done.set()

                phone = FakePhone({req["path"]: (fx["response"]["status"], fx["response"]["json"])})
                c.PHONE_HOST, c.PHONE_PORT = "127.0.0.1", phone.port
                c.ALERTS = macnotify.AlertCenter(alerter, on_result, c.log)
                try:
                    status, text, _ = self._send(show)
                    self.assertEqual(status, 200, text)
                    self.assertTrue(done.wait(5), "alerter 결과가 폰으로 가지 않았다")
                    self.assertEqual(len(phone.requests), 1)
                    sent = phone.requests[0]
                    self.assertEqual(sent["method"], req["method"])
                    self.assertEqual(sent["path"], req["path"])
                    self.assertEqual(json.loads(sent["body"].decode("utf-8")), req["body"]["json"])
                    hdr = {k.lower(): v for k, v in sent["headers"].items()}
                    for k, v in subst(req["headers"], TOKEN).items():
                        self.assertEqual(hdr.get(k.lower()), v, f"헤더 {k}")
                    ok = fx["response"]["status"] == 200
                    self.assertEqual(got, [(ok, None if ok else fx["response"]["json"]["error"])])
                    if req["path"] == "/notify/open":
                        # 화면이 안 보일 수 있으면(잠김·열 화면 없음) 맥에 한 줄 안내를 띄운다
                        with open(c.FAKE_NOTIFY, encoding="utf-8") as f:
                            shown = [json.loads(x) for x in f.read().splitlines()]
                        hints = [x["body"] for x in shown if x["title"] == "폰 알림 열기"]
                        want = {"phone.notify-open.post": [], "phone.notify-open.locked": ["잠금을 풀어야"],
                                "phone.notify-open.no-intent": ["열 화면이 없는"]}[fid]
                        self.assertEqual(len(hints), len(want), hints)
                        for h, w in zip(hints, want):
                            self.assertIn(w, h)
                finally:
                    c.ALERTS = None
                    phone.close()
        self._reset()

    def test_notify_removed_closes_live_alert(self):
        """폰에서 지운 알림(mac.notify-removed.post)은 맥에 떠 있던 알림을 치우고 closed=true 를 준다."""
        import macnotify
        c = self.clipd
        self._reset()
        folder = tempfile.mkdtemp(prefix="fake-alerter-", dir=self.tmp)
        alerter = os.path.join(folder, "alerter")
        with open(alerter, "w", encoding="utf-8") as f:
            f.write(f'#!/bin/sh\nprintf "%s\\n" "$1" >> "{folder}/calls.log"\n'
                    '[ "$1" = "--json" ] && sleep 5\nexit 0\n')
        os.chmod(alerter, 0o700)
        results = []
        c.ALERTS = macnotify.AlertCenter(alerter, lambda k, r: results.append(r), c.log)
        try:
            status, _, _ = self._send(self.fixtures["mac.notify.post.actions"]["request"])
            self.assertEqual(status, 200)
            self.assertEqual(c.ALERTS.count(), 1)
            status, text, _ = self._send(self.fixtures["mac.notify-removed.post"]["request"])
            self.assertEqual((status, json.loads(text)), (200, {"ok": True, "closed": True}))
            self.assertEqual(c.ALERTS.count(), 0)
            with open(os.path.join(folder, "calls.log"), encoding="utf-8") as f:
                self.assertTrue(any(x.startswith("--remove=") for x in f.read().splitlines()))
            self.assertEqual(results, [])
        finally:
            c.ALERTS = None
            self._reset()

    def test_old_phone_app_notify_without_actions(self):
        """actions·reply 를 보내지 않는 예전 폰 앱의 /notify 도 받는다(버튼 없는 알림)."""
        fx = self.fixtures["mac.notify.post"]
        req = json.loads(json.dumps(fx["request"]))
        for k in ("actions", "reply"):
            req["body"]["json"].pop(k)
        self._reset()
        status, text, _ = self._send(req)
        self.assertEqual((status, json.loads(text)), (200, {"ok": True, "shown": True}))
        with open(self.clipd.FAKE_NOTIFY, encoding="utf-8") as f:
            last = json.loads(f.read().strip().splitlines()[-1])
        self.assertEqual((last["actions"], last["reply"]), ([], False))
        # 이상한 actions 는 버린다
        req["body"]["json"]["actions"] = [{"index": "1", "title": "x"}, {"index": True, "title": "y"},
                                          {"index": 4, "title": "  "}, "z", {"index": 5, "title": "남김"}]
        req["body"]["json"]["reply"] = "yes"
        self._send(req)
        with open(self.clipd.FAKE_NOTIFY, encoding="utf-8") as f:
            last = json.loads(f.read().strip().splitlines()[-1])
        self.assertEqual((last["actions"], last["reply"]), (["남김"], False))
        self._reset()

    def _fake_alerter(self, output=None, sleep=0):
        """가짜 alerter: --json 으로 불리면 output 을 내거나 sleep 초 기다린다. 받은 첫 인자를 calls.log 에 적는다."""
        folder = tempfile.mkdtemp(prefix="fake-alerter-", dir=self.tmp)
        alerter = os.path.join(folder, "alerter")
        if output is not None:
            with open(os.path.join(folder, "out.json"), "w", encoding="utf-8") as f:
                json.dump(output, f, ensure_ascii=False)
        body = f'cat "{folder}/out.json"' if output is not None else f"sleep {sleep}"
        with open(alerter, "w", encoding="utf-8") as f:
            f.write(f'#!/bin/sh\nprintf "%s\\n" "$@" >> "{folder}/calls.log"\n[ "$1" = "--json" ] && {body}\nexit 0\n')
        os.chmod(alerter, 0o700)
        return alerter, folder

    def test_call_alert_button_sends_phone_call_action(self):
        """맥 통화 알림의 «받기»를 누르면 clipd 가 phone.call-action.post 와 같은 요청을 폰에 보낸다."""
        import macnotify
        fx = self.fixtures["phone.call-action.post"]
        req = fx["request"]
        c = self.clipd
        self._reset()
        alerter, folder = self._fake_alerter(fx["setup"]["call_alerter_output"])
        got, done = [], threading.Event()

        def on_result(key, res):
            got.append(c.send_call_result(key, res))
            done.set()

        phone = FakePhone({req["path"]: (fx["response"]["status"], fx["response"]["json"])})
        c.PHONE_HOST, c.PHONE_PORT = "127.0.0.1", phone.port
        c.CALL_ALERTS = macnotify.AlertCenter(alerter, on_result, c.log)
        try:
            status, text, _ = self._send(self.fixtures["mac.call.post.ringing"]["request"])
            self.assertEqual((status, json.loads(text)), (200, {"ok": True, "shown": True}))
            self.assertTrue(done.wait(5), "통화 알림 결과가 폰으로 가지 않았다")
            self.assertEqual(len(phone.requests), 1)
            sent = phone.requests[0]
            self.assertEqual((sent["method"], sent["path"]), (req["method"], req["path"]))
            self.assertEqual(json.loads(sent["body"].decode("utf-8")), req["body"]["json"])
            hdr = {k.lower(): v for k, v in sent["headers"].items()}
            self.assertEqual(hdr.get("x-clipbridge-token"), TOKEN)
            self.assertEqual(got, [(True, None)])
            with open(os.path.join(folder, "calls.log"), encoding="utf-8") as f:
                args = f.read().splitlines()
            self.assertIn("--actions=받기,거절", args)
            self.assertFalse(any(a.startswith("--reply") for a in args), "통화 알림에 답장 칸은 없다")
        finally:
            c.CALL_ALERTS = None
            phone.close()
            self._reset()

    def test_call_alert_close_while_ringing_declines(self):
        """수신 중인 맥 통화 알림을 닫으면 clipd 가 phone.call-action.close 와 같은 거절 요청을 폰에 보낸다."""
        import macnotify
        fx = self.fixtures["phone.call-action.close"]
        req = fx["request"]
        c = self.clipd
        self._reset()
        alerter, _ = self._fake_alerter(fx["setup"]["call_alerter_output"])
        got, done = [], threading.Event()

        def on_result(key, res):
            got.append(c.send_call_result(key, res))
            done.set()

        phone = FakePhone({req["path"]: (fx["response"]["status"], fx["response"]["json"])})
        c.PHONE_HOST, c.PHONE_PORT = "127.0.0.1", phone.port
        c.CALL_ALERTS = macnotify.AlertCenter(alerter, on_result, c.log)
        try:
            status, _, _ = self._send(self.fixtures["mac.call.post.ringing"]["request"])
            self.assertEqual(status, 200)
            self.assertTrue(done.wait(5), "닫기 결과가 폰으로 가지 않았다")
            self.assertEqual(len(phone.requests), 1)
            sent = phone.requests[0]
            self.assertEqual((sent["method"], sent["path"]), (req["method"], req["path"]))
            self.assertEqual(json.loads(sent["body"].decode("utf-8")), req["body"]["json"])
            self.assertEqual(got, [(True, None)])
        finally:
            c.CALL_ALERTS = None
            phone.close()
            self._reset()

    def test_call_alert_close_rules(self):
        """닫기는 수신 중일 때만 거절이다. 통화 중·끝난 통화·거절 버튼이 없는 알림에서 닫기와 본문 누르기 등은 아무것도 안 보낸다."""
        c = self.clipd
        ring = {"kind": "dismiss"}
        try:
            c._call_buttons["k"], c._call_state["k"] = ["answer", "decline"], "ringing"
            self.assertEqual(c.call_action_request("k", {"kind": "action", "index": 1}), {"key": "k", "action": "decline"})
            self.assertEqual(c.call_action_request("k", ring), {"key": "k", "action": "decline", "by": "close"})
            for kind in ("click", "timeout", "reply"):
                self.assertIsNone(c.call_action_request("k", {"kind": kind, "index": 0}), kind)
            self.assertIsNone(c.call_action_request("k", {"kind": "action", "index": 2}))
            # 폰 알림에 거절이 없으면 닫기로도 보내지 않는다
            c._call_buttons["k"] = ["answer"]
            self.assertIsNone(c.call_action_request("k", ring))
            # 통화 중: 닫기가 끊기로 읽히면 안 된다
            c._call_buttons["k"], c._call_state["k"] = ["hang_up"], "active"
            self.assertIsNone(c.call_action_request("k", ring))
            self.assertEqual(c.send_call_result("k", ring), (False, "nothing"))
        finally:
            c._call_buttons.pop("k", None)
            c._call_state.pop("k", None)
        # 끝난 통화(기록이 지워짐)·모르는 key
        self.assertIsNone(c.call_action_request("k", ring))
        self.assertIsNone(c.call_action_request("모르는 key", {"kind": "action", "index": 0}))

    def test_call_state_follows_posts(self):
        """POST /call 의 상태가 닫기 판단에 쓰인다: ringing → active 로 바뀌면 닫기는 아무것도 안 보내고, ended 는 기록을 지운다."""
        c = self.clipd
        self._reset()
        key = self.fixtures["mac.call.post.ringing"]["request"]["body"]["json"]["key"]
        try:
            self._send(self.fixtures["mac.call.post.ringing"]["request"])
            self.assertEqual(c.call_action_request(key, {"kind": "dismiss"})["action"], "decline")
            self._send(self.fixtures["mac.call.post.active"]["request"])
            self.assertIsNone(c.call_action_request(key, {"kind": "dismiss"}))
            self._send(self.fixtures["mac.call.post.ended"]["request"])
            self.assertNotIn(key, c._call_state)
            self.assertIsNone(c.call_action_request(key, {"kind": "dismiss"}))
        finally:
            self._reset()

    def test_call_ended_removes_live_alert(self):
        """수신 중 → 통화 중은 같은 알림을 갈아끼우고, ended 는 떠 있던 통화 알림을 치운다(결과는 보내지 않는다)."""
        import macnotify
        c = self.clipd
        self._reset()
        alerter, folder = self._fake_alerter(sleep=5)
        results = []
        c.CALL_ALERTS = macnotify.AlertCenter(alerter, lambda k, r: results.append(r), c.log)
        try:
            for fid in ("mac.call.post.ringing", "mac.call.post.active"):
                status, _, _ = self._send(self.fixtures[fid]["request"])
                self.assertEqual(status, 200)
                self.assertEqual(c.CALL_ALERTS.count(), 1)
            status, text, _ = self._send(self.fixtures["mac.call.post.ended"]["request"])
            self.assertEqual((status, json.loads(text)), (200, {"ok": True, "shown": False}))
            self.assertEqual(c.CALL_ALERTS.count(), 0)
            with open(os.path.join(folder, "calls.log"), encoding="utf-8") as f:
                self.assertTrue(any(x.startswith("--remove=") for x in f.read().splitlines()))
            self.assertEqual(results, [])
        finally:
            c.CALL_ALERTS = None
            self._reset()

    def test_clean_call(self):
        c = self.clipd
        good = self.fixtures["mac.call.post.ringing"]["request"]["body"]["json"]
        self.assertEqual(c.clean_call(good)["actions"], ["answer", "decline"])
        # 상태에 맞지 않는 동작은 버린다(수신 중에 끊기, 통화 중에 받기)
        self.assertEqual(c.clean_call(dict(good, actions=["hang_up", "answer"]))["actions"], ["answer"])
        self.assertEqual(c.clean_call(dict(good, state="active", actions=["answer", "hang_up"]))["actions"], ["hang_up"])
        self.assertEqual(c.clean_call(dict(good, name="  "))["name"], None)
        for bad in (None, [], dict(good, key=""), dict(good, key=1), dict(good, state="missed"),
                    dict(good, actions=["mute"]), dict(good, actions="answer"), dict(good, name="x" * 81),
                    dict(good, number=12345), dict(good, pkg=None)):
            self.assertIsNone(c.clean_call(bad), bad)
        self.assertEqual(c.call_alert(c.clean_call(dict(good, name=None, number=None)))[0], "모르는 번호")

    def test_every_clipd_route_has_a_fixture(self):
        """clipd.py 에서 처리하는 경로마다 fixture 가 있어야 한다."""
        with open(CLIPD, encoding="utf-8") as f:
            src = f.read()
        routes = set(re.findall(r'(?:route|self\.path)\s*==\s*"(/[^"]*)"', src))
        routes |= set(re.findall(r'(?:route|self\.path)\.startswith\("(/[^"]*)"\)', src))
        routes -= NO_FIXTURE_ROUTES
        covered = {urllib.parse.urlsplit(fx["request"]["path"]).path
                   for fx in self.fixtures.values() if fx["server"] == "mac"}
        missing = sorted(r for r in routes if not any(p == r or p.startswith(r) for p in covered))
        self.assertGreaterEqual(len(routes), 8)
        self.assertEqual(missing, [], "fixture 가 없는 clipd 경로 — protocol/fixtures 에 추가할 것")


class PhoneFixtureShapeTest(unittest.TestCase):
    """server=phone fixture 중 맥 CLI 가 만드는 값이 fixture 와 같은지(실제 처리는 Kotlin 테스트가 본다)."""

    @classmethod
    def setUpClass(cls):
        cls.fixtures = load_fixtures()

    def test_fixture_files_are_well_formed(self):
        allowed_client = {"phone-app", "mac-cli", "clipd"}
        for fx in self.fixtures.values():
            with self.subTest(fx["id"]):
                self.assertIn(fx["server"], {"mac", "phone"})
                self.assertIn(fx["client"], allowed_client)
                self.assertTrue(fx["id"].startswith(fx["server"] + "."), "id 는 server 이름으로 시작한다")
                self.assertTrue(os.path.exists(os.path.join(FIXTURES, fx["id"] + ".json")), "파일 이름 = id")
                self.assertIn(fx["request"]["method"], {"GET", "POST", "HEAD", "PUT"})
                self.assertTrue(fx["request"]["path"].startswith("/"))
                res = fx["response"]
                self.assertIsInstance(res["status"], int)
                if fx["request"]["method"] == "HEAD":
                    self.assertIsNone(res["json"], "HEAD 응답에는 본문이 없다")
                elif "text" in res or "base64" in res:
                    self.assertNotIn("json", res, "본문은 json·text·base64 중 하나")
                    self.assertFalse("text" in res and "base64" in res, "본문은 json·text·base64 중 하나")
                else:
                    self.assertIsInstance(res["json"], dict)
                    self.assertIn("ok", res["json"])
                self.assertIsInstance(res.get("headers", {}), dict)

    def test_file2phone_name_encoding(self):
        """cli/file2phone 은 quote_plus 로 이름을 싣는다. 폰은 URLDecoder 로 푼다."""
        fx = self.fixtures["phone.file.post"]
        name = fx["effect"]["phone_file_name"]
        self.assertEqual(fx["request"]["headers"]["X-Filename"], urllib.parse.quote_plus(name))

    def test_file2phone_fetch_body(self):
        """cli/file2phone 은 `transfer.py offer` 가 찍은 JSON 한 줄을 그대로 폰 POST /fetch 본문으로 보낸다."""
        import subprocess
        import sys
        fx = self.fixtures["phone.fetch.post"]
        want = fx["request"]["body"]["json"]
        with tempfile.TemporaryDirectory() as tmp:
            src = os.path.join(tmp, "src.bin")
            with open(src, "wb") as f:
                f.write(self.fixtures["mac.files.get.range"]["setup"]["offer"]["text"].encode("utf-8"))
            env = dict(os.environ, CLIPBRIDGE_STATE_DIR=os.path.join(tmp, "state"))
            out = subprocess.run([sys.executable, "-B", os.path.join(SERVER, "transfer.py"), "offer", src,
                                  want["name"], want["mime"]], env=env, capture_output=True, text=True, check=True)
            self.assertEqual(json.loads(out.stdout), want)
            self.assertEqual(fx["effect"]["phone_fetch"], want)
            meta = os.path.join(tmp, "state", "outbox", want["id"] + ".json")
            self.assertEqual(os.stat(meta).st_mode & 0o777, 0o600)

    def test_phone_sms_body(self):
        """cli/phone-sms 는 json.dumps({"to", "text"}) 를 보낸다."""
        fx = self.fixtures["phone.sms.post"]
        sent = json.loads(json.dumps({"to": fx["effect"]["sms"]["to"], "text": fx["effect"]["sms"]["text"]}))
        self.assertEqual(sent, fx["request"]["body"]["json"])


class PairingUriFixtureTest(unittest.TestCase):
    """protocol/fixtures/pairing-uri.json — 폰 앱 PairUri 도 같은 파일로 검사한다."""

    @classmethod
    def setUpClass(cls):
        import sys
        sys.path.insert(0, SERVER)
        import pairing
        cls.pairing = pairing
        with open(os.path.join(FIXTURES, "pairing-uri.json"), encoding="utf-8") as f:
            cls.fx = json.load(f)

    def test_build_and_parse(self):
        for case in self.fx["cases"]:
            with self.subTest(case["uri"]):
                self.assertEqual(self.pairing.build_uri(case["host"], case["port"], case["code"]),
                                 case["uri"])
                self.assertEqual(self.pairing.parse_uri(case["uri"]),
                                 {k: case[k] for k in ("host", "port", "code")})

    def test_invalid(self):
        for uri in self.fx["invalid"]:
            with self.subTest(uri):
                with self.assertRaises(ValueError):
                    self.pairing.parse_uri(uri)


class GenFixturesTest(unittest.TestCase):
    """protocol/gen_fixtures.py 를 돌린 결과가 커밋된 표본과 글자 그대로 같은지."""

    GEN = os.path.join(os.path.dirname(FIXTURES), "gen_fixtures.py")

    def run_gen(self, *args):
        import subprocess
        import sys
        return subprocess.run([sys.executable, "-B", self.GEN, *args], capture_output=True, text=True, timeout=60)

    def test_committed_fixtures_match_script(self):
        r = self.run_gen("--check")
        self.assertEqual(r.returncode, 0, "표본 파일이 gen_fixtures.py 와 다르다 — 스크립트를 고치고 다시 돌릴 것\n" + r.stderr)

    def test_check_catches_hand_edits_and_strays(self):
        """--check 가 실제로 다른 것을 잡는지(빈 비교가 통과하는 것을 막는다). 임시 폴더에서 본다."""
        import shutil
        with tempfile.TemporaryDirectory() as tmp:
            out = os.path.join(tmp, "fixtures")
            self.assertEqual(self.run_gen("--out", out).returncode, 0)
            self.assertEqual(self.run_gen("--check", "--out", out).returncode, 0)
            path = os.path.join(out, "mac.clip.get.json")
            with open(path, encoding="utf-8") as f:
                text = f.read()
            with open(path, "w", encoding="utf-8") as f:
                f.write(text.replace('"ok": true', '"ok": false', 1))
            r = self.run_gen("--check", "--out", out)
            self.assertEqual(r.returncode, 1)
            self.assertIn("mac.clip.get.json", r.stderr)
            with open(path, "w", encoding="utf-8") as f:
                f.write(text)
            shutil.copy(path, os.path.join(out, "mac.stray.json"))
            r = self.run_gen("--check", "--out", out)
            self.assertEqual(r.returncode, 1)
            self.assertIn("mac.stray.json", r.stderr)


if __name__ == "__main__":
    unittest.main()
