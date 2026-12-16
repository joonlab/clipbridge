"""server/macnotify.py 검사. 진짜 alerter 대신 임시 폴더의 가짜 스크립트를 쓴다(맥 알림센터를 건드리지 않는다).

실행: python3 -B -m unittest discover -s server/tests -v
"""
import json
import os
import shutil
import stat
import sys
import tempfile
import threading
import time
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.dirname(HERE))
import macnotify  # noqa: E402

ACTIONS = [{"index": 1, "title": "읽음"}, {"index": 2, "title": "알림 끄기"}]


def fake_alerter(folder, output="", sleep=0.0):
    """호출 인자를 calls.log 에 적고, --json 으로 불리면 output 을 낸다. sleep 초 동안 기다렸다가 낸다."""
    path = os.path.join(folder, "alerter")
    out_file = os.path.join(folder, "out.txt")
    with open(out_file, "w", encoding="utf-8") as f:
        f.write(output)
    with open(path, "w", encoding="utf-8") as f:
        f.write("#!/bin/sh\n"
                f'printf "%s\\n" "$*" >> "{folder}/calls.log"\n'
                'if [ "$1" = "--json" ]; then\n'
                f"  sleep {sleep}\n"
                f'  cat "{out_file}"\n'
                "fi\n")
    os.chmod(path, os.stat(path).st_mode | stat.S_IXUSR)
    return path


def calls(folder):
    try:
        with open(os.path.join(folder, "calls.log"), encoding="utf-8") as f:
            return f.read().splitlines()
    except FileNotFoundError:
        return []


class BuildArgsTest(unittest.TestCase):
    def test_reply_alert(self):
        a = macnotify.build_args("/x/alerter", "메신저", "대화방", "본문", "g1", ACTIONS, reply=True)
        self.assertEqual(a[:2], ["/x/alerter", "--json"])
        self.assertIn("--title=📱 메신저", a)
        self.assertIn("--subtitle=대화방", a)
        self.assertIn("--message=본문", a)
        self.assertIn("--group=g1", a)
        self.assertIn(f"--reply={macnotify.REPLY_PLACEHOLDER}", a)
        # 답장 칸이 있으면 버튼은 싣지 않는다(alerter 가 둘을 같이 보여 주지 못한다)
        self.assertFalse(any(x.startswith("--actions") for x in a))

    def test_buttons_and_commas(self):
        acts = [{"index": 0, "title": "예, 좋아요"}, {"index": 3, "title": "보관"}]
        a = macnotify.build_args("alerter", "앱", "", "본문", "g", acts)
        self.assertIn("--actions=예， 좋아요,보관", a)
        self.assertFalse(any(x.startswith("--subtitle") for x in a))

    def test_values_starting_with_dash_stay_values(self):
        a = macnotify.build_args("alerter", "-앱", "-제목", "-5도", "g")
        self.assertIn("--message=-5도", a)
        self.assertIn("--subtitle=-제목", a)

    def test_body_is_cut(self):
        a = macnotify.build_args("alerter", "앱", "", "가" * 1000, "g")
        msg = [x for x in a if x.startswith("--message=")][0]
        self.assertEqual(len(msg) - len("--message="), macnotify.MAX_BODY)

    def test_group_hides_key(self):
        g = macnotify.group_for("0|com.example.chat|7|null|10001")
        self.assertTrue(g.startswith("clipbridge-"))
        self.assertNotIn("example", g)
        self.assertEqual(g, macnotify.group_for("0|com.example.chat|7|null|10001"))


class ParseResultTest(unittest.TestCase):
    def p(self, out, reply=True):
        return macnotify.parse_result(out, ACTIONS, reply)

    def test_json(self):
        self.assertEqual(self.p(json.dumps({"activationType": "replied", "activationValue": "네 알겠어요"})),
                         {"kind": "reply", "text": "네 알겠어요"})
        self.assertIsNone(self.p(json.dumps({"activationType": "replied", "activationValue": "  "})))
        self.assertEqual(self.p(json.dumps({"activationType": "actionClicked", "activationValue": "알림 끄기",
                                            "activationValueIndex": "1"})),
                         {"kind": "action", "index": 2})
        # 위치가 없으면 버튼 이름으로 찾는다
        self.assertEqual(self.p(json.dumps({"activationType": "actionClicked", "activationValue": "읽음"})),
                         {"kind": "action", "index": 1})
        self.assertIsNone(self.p(json.dumps({"activationType": "actionClicked", "activationValue": "모름"})))
        self.assertEqual(self.p(json.dumps({"activationType": "closed", "activationValue": "닫기"})),
                         {"kind": "dismiss"})
        self.assertEqual(self.p(json.dumps({"activationType": "contentsClicked"})), {"kind": "click"})
        self.assertEqual(self.p(json.dumps({"activationType": "timeout"})), {"kind": "timeout"})

    def test_text_output(self):
        self.assertEqual(self.p("@CLOSED\n"), {"kind": "dismiss"})
        self.assertEqual(self.p("@CONTENTCLICKED"), {"kind": "click"})
        self.assertEqual(self.p("@TIMEOUT"), {"kind": "timeout"})
        self.assertEqual(self.p("알림 끄기"), {"kind": "action", "index": 2})
        self.assertEqual(self.p("@ACTIONCLICKED"), {"kind": "action", "index": 1})
        self.assertEqual(self.p("그냥 글", reply=True), {"kind": "reply", "text": "그냥 글"})
        self.assertIsNone(self.p("그냥 글", reply=False))

    def test_empty(self):
        self.assertIsNone(self.p(""))
        self.assertIsNone(self.p(None))


class AlertCenterTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="macnotify-")
        self.results = []
        self.done = threading.Event()

    def tearDown(self):
        shutil.rmtree(self.tmp, ignore_errors=True)

    def on_result(self, key, res):
        self.results.append((key, res))
        self.done.set()

    def center(self, output="", sleep=0.0, **kw):
        return macnotify.AlertCenter(fake_alerter(self.tmp, output, sleep), self.on_result, **kw)

    def wait_until(self, cond, limit=5.0):
        end = time.monotonic() + limit
        while time.monotonic() < end:
            if cond():
                return True
            time.sleep(0.02)
        return False

    def test_reply_goes_to_callback(self):
        c = self.center(json.dumps({"activationType": "replied", "activationValue": "합성 답장"}))
        self.assertTrue(c.show("k1", "com.example.chat", "앱", "제목", "본문", ACTIONS, reply=True))
        self.assertTrue(self.done.wait(5))
        self.assertEqual(self.results, [("k1", {"kind": "reply", "text": "합성 답장"})])
        self.assertTrue(self.wait_until(lambda: c.count() == 0))

    def test_click_goes_to_callback(self):
        """본문을 누르면 폰에서 그 알림을 열도록 결과를 넘긴다(clipd 가 POST /notify/open 으로 보낸다)."""
        c = self.center(json.dumps({"activationType": "contentsClicked"}))
        c.show("k1", "p", "앱", "", "본문")
        self.assertTrue(self.done.wait(5))
        self.assertEqual(self.results, [("k1", {"kind": "click"})])

    def test_timeout_is_not_sent(self):
        c = self.center(json.dumps({"activationType": "timeout"}))
        c.show("k1", "p", "앱", "", "본문")
        self.assertTrue(self.wait_until(lambda: c.count() == 0))
        time.sleep(0.1)
        self.assertEqual(self.results, [])

    def test_remove_is_quiet_and_clears_center(self):
        c = self.center(json.dumps({"activationType": "closed"}), sleep=5)
        c.show("k1", "p", "앱", "", "본문")
        self.assertEqual(c.count(), 1)
        self.assertTrue(c.remove("k1"))
        self.assertFalse(c.remove("k1"))
        self.assertEqual(c.count(), 0)
        time.sleep(0.2)
        self.assertEqual(self.results, [], "폰에서 지운 알림을 다시 폰에 닫으라고 보내면 안 된다")
        self.assertIn(f"--remove={macnotify.group_for('k1')}", calls(self.tmp))

    def test_same_key_replaces_without_result(self):
        c = self.center(json.dumps({"activationType": "closed"}), sleep=5)
        c.show("k1", "p", "앱", "", "하나")
        self.assertTrue(self.wait_until(lambda: len(calls(self.tmp)) == 1))
        c.show("k1", "p", "앱", "", "둘")
        self.assertEqual(c.count(), 1)
        self.assertTrue(self.wait_until(lambda: len(calls(self.tmp)) == 2))
        shows = [x for x in calls(self.tmp) if x.startswith("--json")]
        self.assertEqual(len(shows), 2)
        self.assertIn("--message=둘", shows[1])
        # 갈아끼울 때는 같은 그룹을 다시 쓰므로 --remove 를 부르지 않는다
        self.assertFalse(any(x.startswith("--remove") for x in calls(self.tmp)))
        c.remove("k1")
        time.sleep(0.2)
        self.assertEqual(self.results, [])

    def test_per_app_and_total_limits(self):
        c = self.center(json.dumps({"activationType": "closed"}), sleep=5, max_live=4, per_app=2)
        for i in range(3):
            c.show(f"a{i}", "app.a", "A", "", str(i))
        self.assertEqual(sorted(c.live), ["a1", "a2"])
        for i in range(3):
            c.show(f"b{i}", f"app.b{i}", "B", "", str(i))
        self.assertEqual(c.count(), 4)
        self.assertEqual(list(c.live), ["a2", "b0", "b1", "b2"])
        for k in list(c.live):
            c.remove(k)
        time.sleep(0.2)
        self.assertEqual(self.results, [])

    def test_find_tool_override(self):
        self.assertIsNone(macnotify.find_tool("alerter", (), os.path.join(self.tmp, "없음")))
        path = fake_alerter(self.tmp)
        self.assertEqual(macnotify.find_tool("alerter", (), path), path)


if __name__ == "__main__":
    unittest.main()
