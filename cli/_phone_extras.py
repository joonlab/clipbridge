"""phone-battery · phone-media · phone-ring · phone-call 이 쓰는 도우미. 요청 본문을 만들고 응답을 사람이 읽을 글로 바꾼다.

셸 스크립트가 `python3 _phone_extras.py <하위명령>` 으로 부르고, 응답 JSON 은 stdin 으로 넘긴다.
요청 본문의 모양은 protocol/fixtures 의 phone.media.post·phone.ring.post 와 같아야 한다
(server/tests/test_phone_extras.py 가 같은 fixture 로 검사한다).

하위 명령
  is-ok                                    응답 JSON 의 ok 가 true 면 종료 코드 0
  battery [--short] [--source phone|mac]   배터리 응답(폰 GET /battery 또는 맥 GET /battery)을 글로
  media                                    폰 GET /media 응답을 글로
  media-result                             폰 POST /media 응답을 글로
  media-body <action> [package]            POST /media 본문
  ring-body start [seconds] | stop         POST /ring 본문
  ring-result                              폰 POST·GET /ring 응답을 글로
  call                                     폰 GET /call 응답을 글로
  call-pick <action>                       폰 GET /call 응답에서 그 동작을 누를 수 있는 첫 통화의 key
  call-action-body <action> <key>          POST /call/action 본문(action: answer|decline|hangup)
  call-result                              폰 POST /call/action 응답을 글로
  dial-body <번호>                          POST /call/dial 본문(번호 규칙은 폰 Calls.dialNumber 와 같다)
  dial-result                              폰 POST /call/dial 응답을 글로
종료 코드: 응답이 실패면 1, 사용법이 틀리면 2.
"""
import json
import re
import sys

MEDIA_ACTIONS = ("play", "pause", "toggle", "next", "previous")
MEDIA_ALIASES = {"prev": "previous", "back": "previous", "skip": "next", "stop": "pause"}

PLUGGED = {"ac": "충전기", "usb": "USB", "wireless": "무선 충전", "dock": "거치대", "none": ""}
STATE = {"playing": "재생 중", "paused": "일시정지", "stopped": "멈춤", "other": "알 수 없음"}
ERRORS = {
    "no_access": "폰에서 ClipBridge 알림 접근이 꺼져 있어 미디어 정보를 읽을 수 없다(설정 → 알림 → 기기 및 앱 알림)",
    "no_session": "폰에서 재생 중인 미디어 앱이 없다",
    "unsupported": "지금 앱이 이 동작을 지원하지 않는다",
    "bad request": "요청 형식이 틀렸다",
    "forbidden": "토큰이 맞지 않는다(clipbridge-pair 로 다시 페어링)",
    "gone": "그 통화가 이미 끝났다",
    "no_listener": "폰에서 ClipBridge 알림 접근이 꺼져 있어 통화 알림을 읽을 수 없다",
    "bad number": "번호 형식이 틀렸다(숫자·*·#·, ·; 와 맨 앞 + 만, 숫자 2~20개)",
}
CALL_ACTIONS = ("answer", "decline", "hang_up")
CALL_ALIASES = {"hangup": "hang_up", "end": "hang_up", "accept": "answer", "reject": "decline",
                "받기": "answer", "거절": "decline", "끊기": "hang_up"}
CALL_WORDS = {"answer": "받기", "decline": "거절", "hang_up": "끊기"}
CALL_STATE = {"ringing": "전화 옴", "active": "통화 중", "ended": "끝남"}


# ── 요청 본문 ────────────────────────────────────────────────────────────

def media_action(word):
    """사람이 친 단어 → 프로토콜 action. 모르는 단어면 None."""
    w = (word or "").strip().lower()
    w = MEDIA_ALIASES.get(w, w)
    return w if w in MEDIA_ACTIONS else None


def media_body(action, package=None):
    body = {"action": action}
    if package:
        body["package"] = package
    return body


def ring_body(start, seconds=None):
    if not start:
        return {"action": "stop"}
    body = {"action": "start"}
    if seconds is not None:
        body["seconds"] = int(seconds)
    return body


def call_action(word):
    w = (word or "").strip().lower()
    w = CALL_ALIASES.get(w, w)
    return w if w in CALL_ACTIONS else None


def dial_number(raw):
    """폰 Calls.dialNumber 와 같은 규칙. 공백·하이픈·괄호·점은 지우고, 숫자·*·#·,·; 와 맨 앞 + 만, 숫자 2~20개."""
    s = (raw or "").strip()
    if not s or len(s) > 40:
        return None
    s = re.sub(r"[ \-().]", "", s)
    if not s or not re.fullmatch(r"\+?[0-9*#,;]+", s):
        return None
    if not 2 <= sum(ch.isdigit() for ch in s) <= 20:
        return None
    return s


# ── 응답 → 글 ────────────────────────────────────────────────────────────

def _ago(sec):
    if sec is None:
        return ""
    if sec < 90:
        return "방금"
    if sec < 3600:
        return f"{sec // 60}분 전"
    if sec < 86400 * 2:
        return f"{sec // 3600}시간 전"
    return f"{sec // 86400}일 전"


def battery_line(resp, source="phone", short=False):
    """폰 GET /battery 응답 또는 맥 GET /battery 응답 → (글, 성공 여부)."""
    if not isinstance(resp, dict) or not resp.get("ok"):
        return "배터리를 읽지 못했다", False
    age = None
    if source == "mac":
        b = resp.get("battery")
        if not isinstance(b, dict):
            return ("📱 ?" if short else "폰 배터리 보고가 아직 없다"), False
        age = resp.get("age_s")
    else:
        b = resp
    level, charging = b.get("level"), b.get("charging")
    if not isinstance(level, int):
        return "배터리를 읽지 못했다", False
    bolt = "⚡" if charging else ""
    if short:
        stale = "?" if source == "mac" and isinstance(age, int) and age > 3600 else ""
        return f"📱 {level}%{bolt}{stale}", True
    parts = [f"폰 배터리 {level}%"]
    if charging:
        how = PLUGGED.get(b.get("plugged"), "")
        parts.append(f"충전 중({how})" if how else "충전 중")
    if isinstance(b.get("temp_c"), (int, float)) and not isinstance(b.get("temp_c"), bool):
        parts.append(f"{b['temp_c']:.1f}℃")
    if source == "mac":
        parts.append(f"폰이 {_ago(age)} 보고한 값")
    return " · ".join(parts), True


def media_text(resp):
    if not isinstance(resp, dict):
        return "응답을 읽지 못했다", False
    if not resp.get("ok"):
        return "실패: " + ERRORS.get(resp.get("error"), str(resp.get("error"))), False
    if not resp.get("access", True):
        return ERRORS["no_access"], False
    sessions = resp.get("sessions") or []
    if not sessions:
        return ERRORS["no_session"], True
    lines = []
    for i, s in enumerate(sessions):
        mark = "▶" if s.get("state") == "playing" else "·"
        who = s.get("artist") or ""
        title = s.get("title") or "(제목 없음)"
        song = f"{title} - {who}" if who else title
        lines.append(f"{mark} {s.get('app') or s.get('package')}: {song} [{STATE.get(s.get('state'), s.get('state'))}]")
        if i == 0:
            lines.append(f"  패키지 {s.get('package')}")
    return "\n".join(lines), True


def media_result_text(resp):
    if not isinstance(resp, dict):
        return "응답을 읽지 못했다", False
    if not resp.get("ok"):
        return "실패: " + ERRORS.get(resp.get("error"), str(resp.get("error"))), False
    words = {"play": "재생", "pause": "일시정지", "next": "다음 곡", "previous": "이전 곡"}
    return f"{words.get(resp.get('action'), resp.get('action'))} → {resp.get('package')}", True


def ring_text(resp):
    if not isinstance(resp, dict):
        return "응답을 읽지 못했다", False
    if not resp.get("ok"):
        return "실패: " + ERRORS.get(resp.get("error"), str(resp.get("error"))), False
    if resp.get("ringing"):
        return f"폰이 울리는 중(최대 {resp.get('seconds')}초). 끄기: phone-ring stop", True
    return "폰 벨을 껐다", True


def call_text(resp):
    if not isinstance(resp, dict):
        return "응답을 읽지 못했다", False
    if not resp.get("ok"):
        return "실패: " + ERRORS.get(resp.get("error"), str(resp.get("error"))), False
    if not resp.get("access", True):
        return ERRORS["no_listener"], False
    calls = resp.get("calls") or []
    if not calls:
        return "지금 통화가 없다", True
    lines = []
    for c in calls:
        who = c.get("name") or c.get("number") or "모르는 번호"
        acts = " · ".join(CALL_WORDS.get(a, a) for a in c.get("actions") or []) or "누를 수 있는 버튼 없음"
        lines.append(f"📞 {who} [{CALL_STATE.get(c.get('state'), c.get('state'))}] — {acts}")
    return "\n".join(lines), True


def call_pick(resp, action):
    """그 동작을 누를 수 있는 첫 통화의 key. 없으면 None."""
    if not isinstance(resp, dict) or not resp.get("ok"):
        return None
    for c in resp.get("calls") or []:
        if action in (c.get("actions") or []) and isinstance(c.get("key"), str):
            return c["key"]
    return None


def call_result_text(resp, action=None):
    if not isinstance(resp, dict):
        return "응답을 읽지 못했다", False
    if not resp.get("ok"):
        return "실패: " + ERRORS.get(resp.get("error"), str(resp.get("error"))), False
    return f"{CALL_WORDS.get(action, '눌렀다')} → 폰", True


def dial_result_text(resp):
    if not isinstance(resp, dict):
        return "응답을 읽지 못했다", False
    if not resp.get("ok"):
        return "실패: " + ERRORS.get(resp.get("error"), str(resp.get("error"))), False
    # mode: call = 폰이 바로 걸었다(«전화 걸기» 권한 있음), dial = 권한이 없어 다이얼러에 번호만 채웠다.
    # mode 가 없는 응답은 예전 앱(항상 다이얼러)이다.
    called = resp.get("mode") == "call"
    if resp.get("opened"):
        if called:
            return "폰에서 전화를 걸었다", True
        return ("폰 다이얼러에 번호를 채웠다. 폰에서 통화 버튼을 누를 것"
                + ("" if "mode" not in resp else
                   " (바로 걸려면 폰 ClipBridge 앱 권한 카드에서 «전화 걸기»를 허용)")), True
    if called:
        return "폰에 알림을 띄웠다. 알림을 누르면 바로 전화가 걸린다(«다른 앱 위에 표시»를 켜면 알림 없이 걸린다)", True
    return "폰에 알림을 띄웠다. 알림을 누르면 다이얼러에 번호가 채워진다(«다른 앱 위에 표시»를 켜면 바로 열린다)", True


# ── 진입점 ──────────────────────────────────────────────────────────────

def _read_stdin():
    try:
        return json.loads(sys.stdin.read())
    except (json.JSONDecodeError, UnicodeDecodeError):
        return None


def main(argv):
    if not argv:
        print(__doc__, file=sys.stderr)
        return 2
    cmd, rest = argv[0], argv[1:]
    if cmd == "is-ok":
        resp = _read_stdin()
        return 0 if isinstance(resp, dict) and resp.get("ok") is True else 1
    if cmd == "battery":
        source = "phone"
        if "--source" in rest:
            i = rest.index("--source")
            source = rest[i + 1] if i + 1 < len(rest) else "phone"
        text, ok = battery_line(_read_stdin(), source, "--short" in rest)
    elif cmd == "media":
        text, ok = media_text(_read_stdin())
    elif cmd == "media-result":
        text, ok = media_result_text(_read_stdin())
    elif cmd == "ring-result":
        text, ok = ring_text(_read_stdin())
    elif cmd == "call":
        text, ok = call_text(_read_stdin())
    elif cmd == "call-pick":
        action = call_action(rest[0]) if rest else None
        key = call_pick(_read_stdin(), action) if action else None
        if not key:
            return 1
        print(key)
        return 0
    elif cmd == "call-result":
        text, ok = call_result_text(_read_stdin(), call_action(rest[0]) if rest else None)
    elif cmd == "dial-result":
        text, ok = dial_result_text(_read_stdin())
    elif cmd == "call-action-body":
        action = call_action(rest[0]) if rest else None
        if not action or len(rest) < 2 or not rest[1]:
            print("call-action-body answer|decline|hangup <key>", file=sys.stderr)
            return 2
        print(json.dumps({"key": rest[1], "action": action}, ensure_ascii=False))
        return 0
    elif cmd == "dial-body":
        number = dial_number(rest[0]) if rest else None
        if not number:
            print(ERRORS["bad number"], file=sys.stderr)
            return 2
        print(json.dumps({"number": number}))
        return 0
    elif cmd == "media-body":
        action = media_action(rest[0]) if rest else None
        if not action:
            print(f"동작은 {', '.join(MEDIA_ACTIONS)} 중 하나", file=sys.stderr)
            return 2
        print(json.dumps(media_body(action, rest[1] if len(rest) > 1 else None), ensure_ascii=False))
        return 0
    elif cmd == "ring-body":
        if not rest or rest[0] not in ("start", "stop"):
            print("ring-body start [초] | stop", file=sys.stderr)
            return 2
        sec = None
        if rest[0] == "start" and len(rest) > 1:
            if not rest[1].isdigit():
                print("초는 숫자로", file=sys.stderr)
                return 2
            sec = int(rest[1])
        print(json.dumps(ring_body(rest[0] == "start", sec)))
        return 0
    else:
        print(__doc__, file=sys.stderr)
        return 2
    print(text)
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
