"""폰 알림을 맥 알림으로 띄우고, 맥에서 누른 결과(답장·버튼·닫기)를 돌려받는다.

alerter(https://github.com/vjeantet/alerter)는 알림 하나마다 프로세스 하나가 떠서,
사용자가 답장하거나 버튼을 누르거나 닫을 때까지 기다렸다가 결과를 stdout 으로 낸다.
그래서 알림마다 스레드 하나가 그 프로세스를 기다린다(AlertCenter).

- alerter 가 없으면 terminal-notifier 로, 그것도 없으면 osascript 로 띄운다. 이때는 답장·버튼이 없다.
- 같은 알림(key)이 다시 오면 앞의 것을 갈아끼운다. 앱(pkg)마다 떠 있는 알림은 PER_APP 개,
  모두 합쳐 MAX_LIVE 개까지 두고 오래된 것부터 맥에서만 치운다(폰 알림은 그대로 둔다).
- 폰에서 알림이 지워지면(remove) 맥 알림도 치운다. 이때와 갈아끼울 때는 결과를 폰에 보내지 않는다.
- 알림 본문을 누르면(click) 폰에서 그 알림을 연다(clipd 가 폰 POST /notify/open 으로 보낸다).

이 파일의 함수 중 build_args·parse_result·group_for 는 순수 함수라 server/tests/test_macnotify.py 가 바로 검사한다.
표준 라이브러리만 쓴다.
"""
import hashlib
import json
import os
import shutil
import subprocess
import threading
import time

ALERTER_CANDIDATES = ("/opt/homebrew/bin/alerter", "/usr/local/bin/alerter")
TN_CANDIDATES = ("/opt/homebrew/bin/terminal-notifier", "/usr/local/bin/terminal-notifier")

MAX_LIVE = 20     # 동시에 떠 있는 alerter 프로세스 상한
PER_APP = 3       # 앱 하나가 동시에 띄울 수 있는 알림 수
MAX_BODY = 400
REPLY_PLACEHOLDER = "폰으로 답장"
CLOSE_LABEL = "닫기"


def find_tool(name, candidates, override=""):
    """설정값이 있으면 그것, 없으면 PATH, 그다음 Homebrew 기본 위치. launchd 는 PATH 가 짧아서 위치도 본다."""
    if override:
        return override if os.path.exists(override) else None
    found = shutil.which(name)
    if found:
        return found
    for c in candidates:
        if os.path.exists(c):
            return c
    return None


def group_for(key):
    """알림 key 로 맥 알림 그룹 이름을 만든다. key 에는 패키지 이름이 들어 있어 그대로 쓰지 않고 해시로 줄인다."""
    return "clipbridge-" + hashlib.sha256(key.encode("utf-8")).hexdigest()[:16]


def _clean_label(s):
    """alerter --actions 는 쉼표로 버튼을 나눈다. 제목 안의 쉼표는 전각 쉼표로 바꾼다."""
    return " ".join(str(s).replace(",", "，").split())[:40]


def build_args(alerter, app, title, text, group, actions=(), reply=False):
    """alerter 명령 인자를 만든다. 값이 '-' 로 시작해도 옵션으로 읽히지 않게 --이름=값 꼴로 쓴다.

    actions: [{"index": 1, "title": "읽음"}, ...] — 폰이 보낸 버튼(최대 3개)
    reply: 답장 칸을 띄울지
    """
    body = (text or title or "")[:MAX_BODY]
    sub = title if text else ""
    args = [alerter, "--json",
            f"--title=📱 {app}",
            f"--message={body}",
            f"--group={group}",
            f"--close-label={CLOSE_LABEL}"]
    if sub:
        args.append(f"--subtitle={sub[:120]}")
    if reply:
        args.append(f"--reply={REPLY_PLACEHOLDER}")
    labels = [_clean_label(a["title"]) for a in actions][:3]
    if labels and not reply:
        # alerter 는 답장 칸과 버튼을 같이 보여 주지 못한다. 답장이 있으면 답장을 고른다.
        args.append("--actions=" + ",".join(labels))
    return args


def parse_result(stdout, actions=(), reply=False):
    """alerter 출력 한 덩어리를 결과로 바꾼다.

    돌려주는 값(dict, 없으면 None):
      {"kind": "reply", "text": "..."}       답장 칸에 쓰고 보냄
      {"kind": "action", "index": <폰 쪽 위치>} 버튼을 누름
      {"kind": "dismiss"}                     닫기 버튼(@CLOSED)
      {"kind": "click"}                       알림 본문을 누름
      {"kind": "timeout"}                     시간이 지나 사라짐
    --json 출력(activationType·activationValue·activationValueIndex)과
    예전 텍스트 출력(@CLOSED, @CONTENTCLICKED, @TIMEOUT, @ACTIONCLICKED, 버튼 이름, 답장 글)을 둘 다 읽는다.
    """
    out = (stdout or "").strip()
    if not out:
        return None
    labels = [_clean_label(a["title"]) for a in actions][:3]

    def by_label(value, idx=None):
        if idx is not None:
            try:
                i = int(idx)
                if 0 <= i < len(labels):
                    return {"kind": "action", "index": actions[i]["index"]}
            except (TypeError, ValueError):
                pass
        if value in labels:
            return {"kind": "action", "index": actions[labels.index(value)]["index"]}
        return None

    try:
        j = json.loads(out)
    except json.JSONDecodeError:
        j = None
    if isinstance(j, dict):
        t = str(j.get("activationType", "")).lower()
        v = j.get("activationValue")
        if t == "replied":
            text = str(v or "")
            return {"kind": "reply", "text": text} if text.strip() else None
        if t == "actionclicked":
            return by_label(v, j.get("activationValueIndex"))
        if t == "closed":
            return {"kind": "dismiss"}
        if t in ("contentsclicked", "contentclicked"):
            return {"kind": "click"}
        if t == "timeout":
            return {"kind": "timeout"}
        return None

    # 예전 텍스트 출력
    if out == "@CLOSED":
        return {"kind": "dismiss"}
    if out == "@CONTENTCLICKED":
        return {"kind": "click"}
    if out == "@TIMEOUT":
        return {"kind": "timeout"}
    if out == "@ACTIONCLICKED":
        return by_label(labels[0]) if labels else None
    hit = by_label(out)
    if hit:
        return hit
    if reply:
        return {"kind": "reply", "text": out}
    return None


class _Live:
    __slots__ = ("key", "pkg", "group", "proc", "quiet", "started")

    def __init__(self, key, pkg, group, proc):
        self.key, self.pkg, self.group, self.proc = key, pkg, group, proc
        self.quiet = False      # True 면 끝나도 폰에 아무것도 보내지 않는다(갈아끼움·폰에서 지움·상한)
        self.started = time.monotonic()


class AlertCenter:
    """떠 있는 alerter 프로세스를 key 별로 관리한다.

    on_result(key, result) 는 사용자가 맥에서 무언가 했을 때 불린다(reply·action·dismiss·click).
    시간이 지나 사라진 것(timeout)은 부르지 않는다.
    log 는 한 줄 기록 함수. 알림 내용과 답장 글은 기록하지 않는다.
    """

    def __init__(self, alerter, on_result, log=lambda m: None, max_live=MAX_LIVE, per_app=PER_APP):
        self.alerter = alerter
        self.on_result = on_result
        self.log = log
        self.max_live = max_live
        self.per_app = per_app
        self.lock = threading.Lock()
        self.live = {}        # key → _Live (넣은 순서 = 오래된 순)

    def count(self):
        with self.lock:
            return len(self.live)

    def show(self, key, pkg, app, title, text, actions=(), reply=False):
        group = group_for(key or f"{pkg}|{title}")
        args = build_args(self.alerter, app, title, text, group, actions, reply)
        evict = []
        with self.lock:
            old = self.live.pop(key, None)
            if old:
                # 같은 알림이 다시 왔다. 앞의 프로세스를 먼저 끝내고 같은 그룹으로 새로 띄운다
                # (새 것을 먼저 띄우면 앞의 것이 끝나며 같은 그룹을 치울 수 있다).
                evict.append((old, False))
            same_app = [l for l in self.live.values() if l.pkg == pkg]
            while len(same_app) >= self.per_app:
                l = same_app.pop(0)
                self.live.pop(l.key, None)
                evict.append((l, True))
            while len(self.live) >= self.max_live:
                l = self.live.pop(next(iter(self.live)))
                evict.append((l, True))
        for l, remove in evict:
            self._stop(l, remove)
        try:
            proc = subprocess.Popen(args, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                                    stderr=subprocess.DEVNULL, text=True)
        except OSError as e:
            self.log(f"⚠️ alerter 실행 실패 ({type(e).__name__})")
            return False
        item = _Live(key, pkg, group, proc)
        with self.lock:
            self.live[key] = item
        threading.Thread(target=self._wait, args=(item, list(actions), reply), daemon=True).start()
        return True

    def remove(self, key):
        """폰에서 알림이 지워졌다. 맥 알림도 치운다. 떠 있던 것이 있으면 True."""
        with self.lock:
            l = self.live.pop(key, None)
        if l is None:
            return False
        self._stop(l, True)
        return True

    def _stop(self, l, remove_from_center):
        l.quiet = True
        try:
            if l.proc and l.proc.poll() is None:
                l.proc.terminate()
                l.proc.wait(timeout=2)
        except (OSError, subprocess.TimeoutExpired):
            pass
        if remove_from_center:
            try:
                subprocess.run([self.alerter, f"--remove={l.group}"], stdin=subprocess.DEVNULL,
                               capture_output=True, timeout=5)
            except (OSError, subprocess.SubprocessError):
                pass

    def _wait(self, item, actions, reply):
        try:
            out, _ = item.proc.communicate()
        except Exception:   # noqa: BLE001 — 기다리는 스레드가 죽어도 서버는 계속 돈다
            out = ""
        with self.lock:
            if self.live.get(item.key) is item:
                del self.live[item.key]
        if item.quiet:
            return
        res = parse_result(out, actions, reply)
        if res and res["kind"] in ("reply", "action", "dismiss", "click"):
            try:
                self.on_result(item.key, res)
            except Exception as e:   # noqa: BLE001
                self.log(f"⚠️ 알림 결과 처리 실패 ({type(e).__name__})")
