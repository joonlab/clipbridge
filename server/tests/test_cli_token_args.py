"""맥 CLI(cli/*)가 토큰을 명령 인자에 싣지 않는지 본다.

실행: python3 -B -m unittest discover -s server/tests -v

curl -H "X-ClipBridge-Token: $TOKEN" 처럼 쓰면 curl 이 도는 동안 같은 맥의 다른 사용자도 ps 로 토큰을 본다.
그래서 셸 스크립트는 curl -H @<(cb_phone_tok) 처럼 파일 디스크립터로 헤더를 넘기고(cli/clipbridge-env.sh),
파이썬 도우미는 프로세스 안에서 헤더를 만든다.

- 정적 검사: cli/ 의 모든 글 파일에서 토큰 변수를 헤더 문자열이나 주소에 끼워 넣는 줄을 찾는다.
- 실행 검사: clip2phone·link2phone·phone-sms·phone-notify 를 가짜 폰·가짜 clipd(127.0.0.1 임의 포트)에 대고
  돌려, 헤더는 도착하고 curl 의 명령 인자에는 토큰이 없는지 본다(curl 앞에 인자를 적는 감싸개를 둔다).

진짜 폰·맥 clipd·설정 파일은 건드리지 않는다. HOME 과 설정 폴더는 임시 폴더다.
"""
import http.server
import json
import os
import re
import shutil
import stat
import subprocess
import tempfile
import threading
import unittest

from test_phone_extras import TOKEN, fixture, subst   # 같은 폴더의 표본 도우미

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.dirname(os.path.dirname(HERE))
CLI = os.path.join(REPO, "cli")

# 토큰 변수를 문자열에 끼워 넣는 모양. 셸 변수($TOKEN·${PHONE_TOKEN} 등)와 파이썬 f-string 을 본다.
_VAR = r"(\$\{?\w*TOKEN\w*\}?|\{\s*\w*token\w*\s*\})"
BAD_PATTERNS = [
    ("헤더 문자열에 토큰 변수", re.compile(r"X-ClipBridge-Token:\s*" + _VAR, re.I)),
    ("주소 쿼리에 토큰 변수", re.compile(r"[?&]token=" + _VAR, re.I)),
    ("curl -u 로 토큰", re.compile(r"\s-u\s+[\"']?[^\s\"']*:" + _VAR, re.I)),
]


class FakeServer:
    """가짜 폰 수신 서버·가짜 clipd. 진짜 서버처럼 빈칸 없는 JSON 으로 답한다(스크립트가 '"ok":true' 로 판정)."""

    def __init__(self, routes):
        self.routes, self.requests = routes, []
        outer = self

        class H(http.server.BaseHTTPRequestHandler):
            def _do(self, method):
                n = int(self.headers.get("Content-Length", 0) or 0)
                body = self.rfile.read(n) if n else b""
                outer.requests.append({"method": method, "path": self.path, "body": body,
                                       "headers": {k.lower(): v for k, v in self.headers.items()}})
                status, payload = outer.routes.get((method, self.path), (404, {"ok": False, "error": "not found"}))
                if self.headers.get("X-ClipBridge-Token") != TOKEN:
                    status, payload = 403, {"ok": False, "error": "forbidden"}
                out = json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode()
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


def bad_lines(text):
    out = []
    for no, line in enumerate(text.splitlines(), 1):
        if line.lstrip().startswith("#"):
            continue
        for why, rx in BAD_PATTERNS:
            if rx.search(line):
                out.append((no, why, line.strip()))
    return out


def cli_text_files():
    for name in sorted(os.listdir(CLI)):
        path = os.path.join(CLI, name)
        if not os.path.isfile(path):
            continue
        with open(path, "rb") as f:
            raw = f.read()
        if b"\0" in raw:
            continue                      # 바이너리
        yield name, raw.decode("utf-8", errors="replace")


class StaticScanTest(unittest.TestCase):

    def test_patterns_catch_the_old_forms(self):
        """검사식이 실제로 잡는지(빈 검사가 통과하는 것을 막는다)."""
        for line in ['curl -s -H "X-ClipBridge-Token: $TOKEN" "http://$MAC:8787/watch"',
                     'curl -H "X-ClipBridge-Token: ${PHONE_TOKEN}" x',
                     'curl "http://$PHONE:8788/clip?token=$PHONE_TOKEN"',
                     'subprocess.run(["curl", "-H", f"X-ClipBridge-Token: {token}"])']:
            with self.subTest(line=line):
                self.assertTrue(bad_lines(line), line)
        for line in ["tok() { printf 'X-ClipBridge-Token: %s\\n' \"$PHONE_TOKEN\"; }",
                     'curl -s -H @<(cb_phone_tok) "http://$PHONE:$PHONE_PORT/clip"',
                     'h = {"X-ClipBridge-Token": token}']:
            with self.subTest(line=line):
                self.assertEqual(bad_lines(line), [], line)

    def test_no_token_in_command_arguments(self):
        files = list(cli_text_files())
        self.assertGreater(len(files), 10, "cli/ 파일을 못 읽었다")
        found = [(name, no, why, line) for name, text in files for no, why, line in bad_lines(text)]
        self.assertEqual(found, [], "토큰을 명령 인자에 싣는 줄 — curl -H @<(cb_phone_tok) 방식으로 바꿀 것")

    def test_shell_scripts_use_fd_helpers(self):
        """고친 다섯 명령이 공통 도우미를 쓰는지(다른 방식으로 바뀌면 이 테스트를 같이 고친다)."""
        for name in ("clip2phone", "link2phone", "phone-sms", "phone-notify", "clipbridge-deploy"):
            with open(os.path.join(CLI, name), encoding="utf-8") as f:
                text = f.read()
            with self.subTest(name=name):
                self.assertRegex(text, r"-H @<\(cb_(phone|mac)_tok\)")


class RuntimeTest(unittest.TestCase):
    """curl 을 감싸 명령 인자를 적어 두고, 가짜 서버가 받은 헤더와 함께 본다."""

    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="cb-tokargs-")
        os.makedirs(os.path.join(self.tmp, "config"), mode=0o700)
        self.bin = os.path.join(self.tmp, "bin")
        os.makedirs(self.bin)
        self.argv_log = os.path.join(self.tmp, "curl-argv.log")
        real = shutil.which("curl", path="/usr/bin:/bin")
        if not real:
            self.skipTest("curl 이 없다")
        wrapper = os.path.join(self.bin, "curl")
        with open(wrapper, "w", encoding="utf-8") as f:
            f.write("#!/bin/bash\nprintf '%s\\n' \"$@\" >> \"$CB_ARGV_LOG\"\nexec " + real + ' "$@"\n')
        os.chmod(wrapper, stat.S_IRWXU)
        self.servers = []

    def tearDown(self):
        for s in self.servers:
            s.close()
        shutil.rmtree(self.tmp, ignore_errors=True)

    def server(self, routes):
        s = FakeServer(routes)
        self.servers.append(s)
        return s

    def run_cli(self, name, *args, phone_port=0, mac_port=0, stdin=""):
        env = {
            "PATH": f"{self.bin}:/usr/bin:/bin:/usr/sbin:/sbin",
            "HOME": self.tmp,
            "LANG": "en_US.UTF-8",
            "CB_ARGV_LOG": self.argv_log,
            "CLIPBRIDGE_CONFIG": os.path.join(self.tmp, "config", "clipbridge.env"),   # 없는 파일
            "CLIPBRIDGE_TOKEN": TOKEN,
            "CLIPBRIDGE_PHONE_HOST": "127.0.0.1",
            "CLIPBRIDGE_PHONE_PORT": str(phone_port),
            "CLIPBRIDGE_MAC_HOST": "127.0.0.1",
            "CLIPBRIDGE_MAC_PORT": str(mac_port),
        }
        return subprocess.run(["/bin/bash", os.path.join(CLI, name), *args], env=env, input=stdin,
                              capture_output=True, text=True, timeout=30)

    def assert_argv_clean(self):
        if not os.path.exists(self.argv_log):
            # clipbridge-env.sh 가 PATH 앞에 /opt/homebrew/bin 을 붙이므로 그쪽 curl 이 먼저 잡힐 수 있다
            self.skipTest("curl 감싸개를 거치지 않았다(다른 curl 이 PATH 앞에 있음)")
        with open(self.argv_log, encoding="utf-8") as f:
            argv = f.read()
        self.assertIn("-H", argv)
        self.assertNotIn(TOKEN, argv, "curl 명령 인자에 토큰이 보인다")

    def assert_header(self, srv, method, path):
        self.assertTrue(srv.requests, "요청이 오지 않았다")
        got = srv.requests[-1]
        self.assertEqual((got["method"], got["path"]), (method, path))
        self.assertEqual(got["headers"].get("x-clipbridge-token"), TOKEN)

    def test_clip2phone(self):
        fx = fixture("phone.clip.post")
        res = subst(fx["response"]["json"])
        phone = self.server({("POST", "/clip"): (200, res)})
        r = self.run_cli("clip2phone", "-", phone_port=phone.port, stdin=fx["request"]["body"]["text"])
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assert_header(phone, "POST", "/clip")
        self.assertEqual(phone.requests[-1]["body"].decode("utf-8"), fx["request"]["body"]["text"])
        self.assert_argv_clean()

    def test_clip2phone_status_uses_both_tokens(self):
        mac = self.server({("GET", "/watch"): (200, {"ok": True, "watch": True})})
        phone = self.server({("GET", "/health"): (200, {"ok": True})})
        r = self.run_cli("clip2phone", "status", phone_port=phone.port, mac_port=mac.port)
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assert_header(mac, "GET", "/watch")
        self.assert_header(phone, "GET", "/health")
        self.assert_argv_clean()

    def test_link2phone(self):
        fx = fixture("phone.open.post")
        phone = self.server({("POST", "/open"): (200, {"ok": True, "opened": True, "note": "x"})})
        url = fx["request"]["body"]["text"]
        r = self.run_cli("link2phone", url, phone_port=phone.port)
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assert_header(phone, "POST", "/open")
        self.assertEqual(phone.requests[-1]["body"].decode("utf-8"), url)
        self.assert_argv_clean()

    def test_phone_sms_list(self):
        res = subst(fixture("phone.sms.get")["response"]["json"])
        phone = self.server({("GET", "/sms?limit=20"): (200, res)})
        r = self.run_cli("phone-sms", "list", phone_port=phone.port)
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assert_header(phone, "GET", "/sms?limit=20")
        self.assert_argv_clean()

    def test_phone_notify_status(self):
        mac = self.server({("GET", "/notify-filter"): (200, {"ok": True, "filter": {
            "enabled": True, "mode": "deny", "apps": ["com.example.app"]}})})
        r = self.run_cli("phone-notify", "status", mac_port=mac.port)
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertIn("com.example.app", r.stdout)
        self.assert_header(mac, "GET", "/notify-filter")
        self.assert_argv_clean()


if __name__ == "__main__":
    unittest.main()
