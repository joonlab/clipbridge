#!/usr/bin/env bash
# 크로스플랫폼 E2E. 두 부분으로 돈다.
#
# 1부(폰 → 맥): 시험용 clipd 를 띄우고, 폰 앱의 JVM 코드(MacApi·MacClient·PairUri)로
#   페어링 → 클립보드 왕복 → 파일(예전 방식·이어받기 업로드·이어받기 다운로드) → 클립보드 이미지 →
#   맥에서 열기 → 알림을 주고받은 뒤, 맥 쪽 결과를 직접 확인한다.
# 2부(맥 → 폰): 폰 수신 서버 코드(PhoneHttpCore, 앱과 같은 코드)를 JVM 에서 127.0.0.1 임의 포트로 띄우고
#   (PhoneCoreE2ETest), 두 번째 시험용 clipd 와 맥 CLI 가 그 폰으로 보낸다. 페어링 → 알림 답장·버튼·닫기 →
#   통화 받기·끊기(clipd 가 가짜 alerter 결과를 보냄) → clipd /push 클립보드 → clip2phone →
#   클립보드 이미지 → file2phone(첫 /fetch 를 폰이 700000 바이트에서 끊고, file2phone 이 다시 불러 이어 받음) →
#   틀린 토큰 403. 폰 쪽 결과(클립보드·받은 파일)는 가짜 백엔드가 남긴 파일로 확인한다.
#
#   scripts/e2e.sh                 # 그대로 실행
#   E2E_GRADLE_ARGS=--offline scripts/e2e.sh
#
# 진짜 맥 클립보드·알림센터와 실행 중인 clipd(8787)는 건드리지 않는다:
#   - clipd 는 CLIPBRIDGE_FAKE_MAC=1(클립보드·알림 대신 파일)과 CLIPBRIDGE_TEST_LISTEN=127.0.0.1:0(임의 포트)으로 띄운다
#   - HOME·설정·상태·받은 파일 폴더는 모두 임시 폴더다. 끝나면 지운다
#   - 2부의 폰 서버도 127.0.0.1 임의 포트다. clipd 는 CLIPBRIDGE_TEST_PHONE_PORT 로만 그 포트를 쓴다(시험 모드 + 루프백 폰 주소일 때만)
#   - 맥 알림은 alerter 대신 인자를 보고 바로 결과를 내는 가짜 스크립트(CLIPBRIDGE_ALERTER)다
# 형식과 순서는 protocol/PROTOCOL.md 9절.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
PY="$(python3 -c 'import sys; print(sys.executable)')"
WORK="$(mktemp -d "${TMPDIR:-/tmp}/clipbridge-e2e.XXXXXX")"
LOG="$WORK/clipd.out"
CLIPD_PID=""
CLIPD2_PID=""
GRADLE2_PID=""

stop_pid() {
  if [ -n "$1" ] && kill -0 "$1" 2>/dev/null; then
    kill "$1" 2>/dev/null || true
    wait "$1" 2>/dev/null || true
  fi
}

cleanup() {
  # 2부의 JVM 폰 서버가 기다리고 있으면 먼저 끝내게 한다(stop 파일)
  if [ -d "$WORK/p2/phone" ]; then : > "$WORK/p2/phone/stop"; fi
  stop_pid "$CLIPD_PID"
  stop_pid "$CLIPD2_PID"
  if [ -n "$GRADLE2_PID" ]; then
    for _ in $(seq 1 100); do kill -0 "$GRADLE2_PID" 2>/dev/null || break; sleep 0.1; done
    stop_pid "$GRADLE2_PID"
  fi
  rm -rf "$WORK"
}
trap cleanup EXIT

fail() {
  echo "❌ $*" >&2
  echo "── clipd 출력 ──" >&2
  cat "$LOG" >&2 2>/dev/null || true
  cat "$WORK/state/clipd.log" >&2 2>/dev/null || true
  if [ -d "$WORK/p2" ]; then
    echo "── 2부 clipd 출력 ──" >&2
    cat "$WORK/p2/clipd.out" "$WORK/p2/state/clipd.log" >&2 2>/dev/null || true
    echo "── 2부 gradle 출력 ──" >&2
    tail -40 "$WORK/p2/gradle.out" >&2 2>/dev/null || true
  fi
  exit 1
}

mkdir -p "$WORK/home" "$WORK/config" "$WORK/state" "$WORK/inbox" "$WORK/send" "$WORK/phone"
chmod 700 "$WORK/config"

# 시험 토큰(맥 CLI 용). 명령 인자로 넘기지 않고 권한 600 설정 파일에 쓴다.
(umask 077; "$PY" -c 'import secrets; print("CLIPBRIDGE_TOKEN=" + secrets.token_hex(24))' > "$WORK/config/clipbridge.env")

# 맥 클립보드 시작값(가짜 클립보드 파일), 폰에서 보낼 글과 파일
MAC_TEXT="맥에서 복사해 둔 글 (E2E)"
TEXT=$'폰에서 보낸 글 ✓ "따옴표"\n둘째 줄 — E2E'
printf '%s' "$MAC_TEXT" > "$WORK/state/fake-clipboard.txt"
SEND_FILE="$WORK/send/e2e 파일 (폰).bin"
head -c 3145728 /dev/urandom > "$SEND_FILE"
UP_NAME="이어받은 파일 (폰).bin"

# 맥 → 폰으로 내보낼 파일(cli/file2phone 이 하는 것처럼 transfer.py offer 로 outbox 에 올린다)
DOWN_FILE="$WORK/send/맥에서 보낼 파일.bin"
head -c 2097152 /dev/urandom > "$DOWN_FILE"
DOWN_META="$(CLIPBRIDGE_STATE_DIR="$WORK/state" "$PY" -B "$ROOT/server/transfer.py" offer "$DOWN_FILE")"
DOWN_ID="$(printf '%s' "$DOWN_META" | "$PY" -c 'import json,sys; print(json.load(sys.stdin)["id"])')"
DOWN_SIZE="$(printf '%s' "$DOWN_META" | "$PY" -c 'import json,sys; print(json.load(sys.stdin)["size"])')"
DOWN_PART="$WORK/phone/$DOWN_ID.part"

# 폰 클립보드 이미지로 보낼 작은 PNG(2x2)
PNG_FILE="$WORK/send/clip.png"
"$PY" -B - "$PNG_FILE" <<'PNG'
import struct, sys, zlib
def chunk(t, d):
    return struct.pack(">I", len(d)) + t + d + struct.pack(">I", zlib.crc32(t + d) & 0xffffffff)
rows = b"".join(b"\x00" + bytes([200, 30, 30, 30, 200, 30]) for _ in range(2))
png = (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", 2, 2, 8, 2, 0, 0, 0))
       + chunk(b"IDAT", zlib.compress(rows)) + chunk(b"IEND", b""))
open(sys.argv[1], "wb").write(png)
PNG
OPEN_URL="https://example.com/e2e?from=phone&n=1"

# ── clipd 시작 ────────────────────────────────────────────────────────────
env -i \
  HOME="$WORK/home" PATH="/usr/bin:/bin:/usr/sbin:/sbin" LANG="en_US.UTF-8" \
  CLIPBRIDGE_CONFIG="$WORK/config/clipbridge.env" \
  CLIPBRIDGE_STATE_DIR="$WORK/state" \
  CLIPBRIDGE_INBOX="$WORK/inbox" \
  CLIPBRIDGE_PHONE_HOST="" \
  CLIPBRIDGE_FAKE_MAC=1 \
  CLIPBRIDGE_TEST_LISTEN="127.0.0.1:0" \
  "$PY" -B -u "$ROOT/server/clipd.py" >"$LOG" 2>&1 &
CLIPD_PID=$!

PORT=""
for _ in $(seq 1 100); do
  PORT="$(sed -n 's/^LISTENING \([0-9][0-9]*\)$/\1/p' "$LOG" | head -1)"
  [ -n "$PORT" ] && break
  kill -0 "$CLIPD_PID" 2>/dev/null || fail "clipd 가 시작하지 못했다"
  sleep 0.1
done
[ -n "$PORT" ] || fail "clipd 가 10초 안에 LISTENING 을 찍지 않았다"
[ "$PORT" != "8787" ] || fail "임의 포트가 아니라 8787 로 열렸다"
BASE="http://127.0.0.1:$PORT"
echo "clipd 시험 모드: $BASE (pid $CLIPD_PID)"

# ── 페어링 대기 기록(clipbridge-pair 가 하는 일) ─────────────────────────────
# URI 의 host 는 형식 검사(PAIR 주소 규칙)를 통과하는 예시 이름이고, 실제 연결은 BASE 로 한다.
PAIR_URI="$(CLIPBRIDGE_CONFIG="$WORK/config/clipbridge.env" "$PY" -B - "$ROOT/server" "$PORT" <<'PY'
import sys
sys.path.insert(0, sys.argv[1])
import pairing
store = pairing.PairStore(pairing.config_dir())
code, _token, _ = store.start("e2e-mac.example.ts.net", int(sys.argv[2]))
print(pairing.build_uri("e2e-mac.example.ts.net", int(sys.argv[2]), code))
PY
)"
[ -n "$PAIR_URI" ] || fail "페어링 URI 를 못 만들었다"

# ── 폰 앱 JVM 코드로 주고받기 ─────────────────────────────────────────────
if [ -z "${ANDROID_HOME:-}" ] && [ ! -f "$ROOT/android/local.properties" ] && [ -d "$HOME/Library/Android/sdk" ]; then
  export ANDROID_HOME="$HOME/Library/Android/sdk"
fi
RESULT="$ROOT/android/app/build/test-results/testDebugUnitTest/TEST-kr.joonlab.clipbridge.CrossPlatformE2ETest.xml"
rm -f "$RESULT"
# shellcheck disable=SC2086
CLIPBRIDGE_E2E_BASE="$BASE" \
CLIPBRIDGE_E2E_PAIR_URI="$PAIR_URI" \
CLIPBRIDGE_E2E_MAC_TEXT="$MAC_TEXT" \
CLIPBRIDGE_E2E_TEXT="$TEXT" \
CLIPBRIDGE_E2E_FILE="$SEND_FILE" \
CLIPBRIDGE_E2E_UP_NAME="$UP_NAME" \
CLIPBRIDGE_E2E_DOWN_ID="$DOWN_ID" \
CLIPBRIDGE_E2E_DOWN_SIZE="$DOWN_SIZE" \
CLIPBRIDGE_E2E_DOWN_PART="$DOWN_PART" \
CLIPBRIDGE_E2E_PNG="$PNG_FILE" \
CLIPBRIDGE_E2E_OPEN_URL="공유한 글 제목
$OPEN_URL" \
  "$ROOT/android/gradlew" -p "$ROOT/android" -q ${E2E_GRADLE_ARGS:-} \
    :app:testDebugUnitTest --tests 'kr.joonlab.clipbridge.CrossPlatformE2ETest' --rerun \
  || fail "JVM E2E 테스트가 실패했다"

[ -f "$RESULT" ] || fail "JVM 테스트 결과 파일이 없다: $RESULT"
grep -q 'tests="1" skipped="0" failures="0" errors="0"' "$RESULT" || fail "JVM E2E 테스트가 건너뛰어졌거나 실패했다"
grep -q 'E2E-JVM-OK' "$RESULT" || fail "JVM E2E 테스트가 끝까지 돌지 않았다"

# ── 맥 쪽 결과 확인 ───────────────────────────────────────────────────────
printf '%s' "$TEXT" > "$WORK/expected-clip.txt"
cmp -s "$WORK/expected-clip.txt" "$WORK/state/fake-clipboard.txt" || fail "맥 (가짜) 클립보드가 폰에서 보낸 글과 다르다"

RECEIVED="$WORK/inbox/$(basename "$SEND_FILE")"
[ -f "$RECEIVED" ] || fail "맥이 파일을 받지 못했다: $(ls "$WORK/inbox")"
cmp -s "$SEND_FILE" "$RECEIVED" || fail "폰 → 맥 파일 바이트가 다르다"

# 이어받기 업로드: 끊긴 뒤 이어 보낸 파일이 원본과 같고, .part 가 남지 않았고, 한 번만 저장됐다
RESUMED="$WORK/inbox/$UP_NAME"
[ -f "$RESUMED" ] || fail "이어받기로 보낸 파일이 없다: $(ls "$WORK/inbox")"
cmp -s "$SEND_FILE" "$RESUMED" || fail "이어받기 업로드 바이트가 원본과 다르다"
[ -z "$(ls -A "$WORK/inbox/.clipbridge-parts" 2>/dev/null)" ] || fail "다 받은 뒤에도 .part 가 남았다"
[ ! -e "$WORK/inbox/다른 이름.bin" ] || fail "이미 받은 파일을 다시 저장했다"

# 이어받기 다운로드: 폰 쪽 .part 가 맥 원본과 같다
cmp -s "$DOWN_FILE" "$DOWN_PART" || fail "이어받기 다운로드 바이트가 원본과 다르다"

# 클립보드 이미지·맥에서 열기
cmp -s "$PNG_FILE" "$WORK/state/fake-clipboard.png" || fail "맥 (가짜) 클립보드 이미지가 보낸 PNG 와 다르다"
"$PY" -B - "$WORK/state/fake-open.jsonl" "$OPEN_URL" <<'OPEN' || fail "맥에서 연 주소 기록이 다르다"
import json, sys
rows = [json.loads(l) for l in open(sys.argv[1], encoding="utf-8") if l.strip()]
assert rows == [{"url": sys.argv[2]}], rows
OPEN

"$PY" -B - "$WORK/state/fake-notify.jsonl" <<'PY' || fail "맥 (가짜) 알림 기록이 다르다"
import json, sys
rows = [json.loads(l) for l in open(sys.argv[1], encoding="utf-8") if l.strip()]
assert {"title": "E2E 앱", "body": "E2E 본문", "actions": ["읽음"], "reply": True} in rows, rows
PY

"$PY" -B - "$WORK/state/fake-notify.jsonl" "$WORK/state/phone-battery.json" <<'PY' || fail "배터리 보고·부족 알림이 다르다"
import json, sys
rows = [json.loads(l) for l in open(sys.argv[1], encoding="utf-8") if l.strip()]
low = [r for r in rows if r["title"].startswith("폰 배터리")]
assert low == [{"title": "폰 배터리 15%", "body": "충전기를 연결해 주세요"}], low
b = json.load(open(sys.argv[2], encoding="utf-8"))
assert (b["level"], b["charging"], b["plugged"], b["temp_c"]) == (14, False, "none", 30.5), b
PY

"$PY" -B - "$WORK/state/fake-notify.jsonl" <<'PY' || fail "통화 알림 기록이 다르다"
import json, sys
rows = [json.loads(l) for l in open(sys.argv[1], encoding="utf-8") if l.strip()]
calls = [r for r in rows if "call" in r]
assert calls == [
    {"title": "E2E 이름", "body": "전화가 왔어요", "actions": ["받기", "거절"], "call": "ringing"},
    {"title": "E2E 이름", "body": "통화 중", "actions": ["끊기"], "call": "active"},
], calls
PY
if grep -q 'E2E 이름' "$WORK/state/clipd.log" "$LOG" 2>/dev/null; then
  fail "통화 상대 이름이 clipd 로그에 남았다"
fi

"$PY" -B - "$WORK/config/devices.json" <<'PY' || fail "페어링한 기기가 devices.json 에 없다"
import json, sys
devs = json.load(open(sys.argv[1], encoding="utf-8"))["devices"]
assert [d["name"] for d in devs] == ["E2E Phone"], devs
PY
[ ! -e "$WORK/config/pairing-pending.json" ] || fail "확정 뒤에도 페어링 대기 기록이 남았다"

if grep -q 'Traceback' "$LOG" "$WORK/state/clipd.log" 2>/dev/null; then
  fail "clipd 에서 예외가 났다"
fi

echo "✅ e2e 1부 통과: 페어링 · 클립보드 왕복 · 파일 $(wc -c < "$SEND_FILE" | tr -d ' ')바이트(예전 방식, 1MB 뒤 이어 보내기) · 맥→폰 ${DOWN_SIZE}바이트(700000 뒤 이어 받기) · 클립보드 이미지 · 맥에서 열기 · 알림 · /watch · 배터리 보고 · 통화 상태 · 틀린 토큰 403"

# ════════════════════════════════════════════════════════════════════════
# 2부: 맥 → 폰. 폰 수신 서버(PhoneHttpCore)를 JVM 에 띄우고 진짜 clipd·CLI 가 그쪽으로 보낸다
# ════════════════════════════════════════════════════════════════════════
stop_pid "$CLIPD_PID"; CLIPD_PID=""
P2="$WORK/p2"
PD="$P2/phone"
mkdir -p "$P2/home" "$P2/config" "$P2/state" "$P2/inbox" "$P2/send" "$PD"
chmod 700 "$P2/config"
# 맥 토큰: 설정 파일과 clipd 에 보낼 헤더 파일(둘 다 600). 명령 인자로는 넘기지 않는다
(umask 077; "$PY" -B - "$P2/config/clipbridge.env" "$P2/mac-token.hdr" <<'TOK'
import secrets, sys
t = secrets.token_hex(24)
open(sys.argv[1], "w").write("CLIPBRIDGE_TOKEN=" + t + "\n")
open(sys.argv[2], "w").write("X-ClipBridge-Token: " + t + "\n")
TOK
)

# 가짜 alerter. 진짜 맥 알림을 띄우지 않고, 인자를 보고 바로 결과(JSON)를 낸다:
# 답장 칸(--reply)이 있으면 답장, 버튼(--actions)이 있으면 첫 버튼, 둘 다 없으면 닫기. --remove 는 할 일 없음.
# 부제목이 "E2E 닫을 전화"인 통화 알림은 버튼이 있어도 닫는다(수신 중 닫기 → 거절 확인용)
cat > "$P2/fake-alerter" <<'ALERTER'
#!/bin/bash
reply=""; actions=""; close=""
for a in "$@"; do
  case "$a" in
    --remove=*) exit 0 ;;
    --reply=*) reply=1 ;;
    --actions=*) actions="${a#--actions=}" ;;
    "--subtitle=E2E 닫을 전화") close=1 ;;
  esac
done
if [ -n "$close" ]; then
  printf '{"activationType":"closed"}\n'
elif [ -n "$reply" ]; then
  printf '{"activationType":"replied","activationValue":"E2E 답장"}\n'
elif [ -n "$actions" ]; then
  printf '{"activationType":"actionClicked","activationValue":"%s","activationValueIndex":"0"}\n' "${actions%%,*}"
else
  printf '{"activationType":"closed"}\n'
fi
ALERTER
chmod 755 "$P2/fake-alerter"

# 폰 서버(JVM)를 먼저 띄운다. 포트를 $PD/port 에 쓴다
RESULT2="$ROOT/android/app/build/test-results/testDebugUnitTest/TEST-kr.joonlab.clipbridge.PhoneCoreE2ETest.xml"
rm -f "$RESULT2"
# shellcheck disable=SC2086
CLIPBRIDGE_E2E_PHONE_DIR="$PD" \
  "$ROOT/android/gradlew" -p "$ROOT/android" -q ${E2E_GRADLE_ARGS:-} \
    :app:testDebugUnitTest --tests 'kr.joonlab.clipbridge.PhoneCoreE2ETest' --rerun >"$P2/gradle.out" 2>&1 &
GRADLE2_PID=$!

wait_file() {   # 파일, 초, 설명. 기다리는 동안 gradle 이 먼저 끝나면 실패
  local f="$1" n=$(( $2 * 10 ))
  for _ in $(seq 1 "$n"); do
    [ -e "$f" ] && return 0
    kill -0 "$GRADLE2_PID" 2>/dev/null || fail "$3 — JVM 폰 서버가 먼저 끝났다"
    sleep 0.1
  done
  fail "$3 — $2초 안에 $(basename "$f") 가 생기지 않았다"
}
wait_file "$PD/port" 600 "폰 서버 시작"
PPORT="$(cat "$PD/port")"
case "$PPORT" in ''|*[!0-9]*) fail "폰 서버 포트가 이상하다: $PPORT" ;; esac
[ "$PPORT" != "8788" ] || fail "폰 서버가 임의 포트가 아니라 8788 로 열렸다"
echo "폰 서버(JVM) 시험 모드: 127.0.0.1:$PPORT"

env -i \
  HOME="$P2/home" PATH="/usr/bin:/bin:/usr/sbin:/sbin" LANG="en_US.UTF-8" \
  CLIPBRIDGE_CONFIG="$P2/config/clipbridge.env" \
  CLIPBRIDGE_STATE_DIR="$P2/state" \
  CLIPBRIDGE_INBOX="$P2/inbox" \
  CLIPBRIDGE_PHONE_HOST="127.0.0.1" \
  CLIPBRIDGE_TEST_PHONE_PORT="$PPORT" \
  CLIPBRIDGE_ALERTER="$P2/fake-alerter" \
  CLIPBRIDGE_FAKE_MAC=1 \
  CLIPBRIDGE_TEST_LISTEN="127.0.0.1:0" \
  "$PY" -B -u "$ROOT/server/clipd.py" >"$P2/clipd.out" 2>&1 &
CLIPD2_PID=$!
PORT2=""
for _ in $(seq 1 100); do
  PORT2="$(sed -n 's/^LISTENING \([0-9][0-9]*\)$/\1/p' "$P2/clipd.out" | head -1)"
  [ -n "$PORT2" ] && break
  kill -0 "$CLIPD2_PID" 2>/dev/null || fail "2부 clipd 가 시작하지 못했다"
  sleep 0.1
done
[ -n "$PORT2" ] || fail "2부 clipd 가 10초 안에 LISTENING 을 찍지 않았다"
BASE2="http://127.0.0.1:$PORT2"
echo "clipd 시험 모드(2부): $BASE2 → 폰 127.0.0.1:$PPORT"

# 페어링 대기 기록을 만들고, 폰 서버에 clipd 주소·페어링 URI·끊을 자리를 알려 준다
CUT=700000
CLIPBRIDGE_CONFIG="$P2/config/clipbridge.env" "$PY" -B - "$ROOT/server" "$PORT2" "$BASE2" "$CUT" "$PD/mac.json" <<'MACJSON'
import json, os, sys
sys.path.insert(0, sys.argv[1])
import pairing
port = int(sys.argv[2])
store = pairing.PairStore(pairing.config_dir())
code, _token, _ = store.start("e2e-mac.example.ts.net", port)
out = {"base": sys.argv[3], "pair_uri": pairing.build_uri("e2e-mac.example.ts.net", port, code),
       "cut": int(sys.argv[4])}
tmp = sys.argv[5] + ".tmp"
with open(tmp, "w", encoding="utf-8") as f:
    json.dump(out, f)
os.replace(tmp, sys.argv[5])
MACJSON
wait_file "$PD/ready" 120 "페어링·알림·통화 왕복"

# 맥 CLI 를 2부 설정으로 돌린다(폰 토큰은 clipbridge-env.sh 가 devices.json 에서 읽는다)
cli() {
  env HOME="$P2/home" CLIPBRIDGE_CONFIG="$P2/config/clipbridge.env" CLIPBRIDGE_STATE_DIR="$P2/state" \
    CLIPBRIDGE_PHONE_HOST=127.0.0.1 CLIPBRIDGE_PHONE_PORT="$PPORT" \
    CLIPBRIDGE_MAC_HOST=127.0.0.1 CLIPBRIDGE_MAC_PORT="$PORT2" "$@"
}

# (가) clipd 가 맥 (가짜) 클립보드를 폰으로: POST /push 본문 없이 → clipd 가 클립보드를 읽어 폰 /clip
MAC2_TEXT=$'맥 클립보드 → 폰 (E2E 2부) ✓\n둘째 줄'
printf '%s' "$MAC2_TEXT" > "$P2/state/fake-clipboard.txt"
PUSH="$(curl -s -m 10 -X POST -H @"$P2/mac-token.hdr" --data-binary '' "$BASE2/push")" || fail "clipd /push 에 못 닿았다"
case "$PUSH" in *'"ok": true'*|*'"ok":true'*) ;; *) fail "clipd /push 가 실패했다: $PUSH" ;; esac
printf '%s' "$MAC2_TEXT" > "$P2/expected.txt"
cmp -s "$P2/expected.txt" "$PD/clipboard.txt" || fail "clipd 가 보낸 클립보드가 폰에 그대로 들어가지 않았다"

# (나) clip2phone 이 폰에 바로
CLI_TEXT="clip2phone 으로 보낸 글 (E2E)"
cli "$ROOT/cli/clip2phone" "$CLI_TEXT" >"$P2/clip2phone.out" 2>&1 || fail "clip2phone 실패: $(cat "$P2/clip2phone.out")"
printf '%s' "$CLI_TEXT" > "$P2/expected.txt"
cmp -s "$P2/expected.txt" "$PD/clipboard.txt" || fail "clip2phone 글이 폰 클립보드와 다르다"

# (다) 클립보드 이미지(PNG) — 1부의 PNG 를 폰 /clip-image 로
cli bash -c '. "$1/cli/clipbridge-env.sh"
  curl -s -m 10 -X POST -H @<(cb_phone_tok) -H "Content-Type: image/png" --data-binary @"$2" \
    "http://$PHONE:$PHONE_PORT/clip-image"' _ "$ROOT" "$PNG_FILE" >"$P2/clip-image.out" \
  || fail "폰 /clip-image 에 못 닿았다"
grep -q '"ok":true' "$P2/clip-image.out" || fail "폰이 이미지를 받지 않았다: $(cat "$P2/clip-image.out")"
cmp -s "$PNG_FILE" "$PD/clipboard.png" || fail "폰 클립보드 이미지가 보낸 PNG 와 다르다"

# (라) file2phone: 폰이 첫 /fetch 를 $CUT 바이트에서 끊고(504), file2phone 이 다시 불러 이어 받는다
DOWN2_FILE="$P2/send/맥에서 폰으로 (2부).bin"
head -c 3145728 /dev/urandom > "$DOWN2_FILE"
cli "$ROOT/cli/file2phone" "$DOWN2_FILE" >"$P2/file2phone.out" 2>&1 || fail "file2phone 실패: $(cat "$P2/file2phone.out")"
grep -q '끊긴 자리부터 이어 받음' "$P2/file2phone.out" || fail "file2phone 이 이어 받지 않았다: $(cat "$P2/file2phone.out")"
GOT="$PD/downloads/$(basename "$DOWN2_FILE")"
[ -f "$GOT" ] || fail "폰 「다운로드」에 파일이 없다: $(ls "$PD/downloads")"
cmp -s "$DOWN2_FILE" "$GOT" || fail "맥 → 폰 파일 바이트가 다르다"
[ -z "$(ls -A "$PD/parts" 2>/dev/null)" ] || fail "다 받은 뒤에도 폰에 .part 가 남았다"

# (마) 틀린 토큰은 폰이 403
CODE="$(curl -s -m 5 -o /dev/null -w '%{http_code}' -X POST -H 'X-ClipBridge-Token: wrong-token-e2e' \
  --data-binary '막혀야 함' "http://127.0.0.1:$PPORT/clip")"
[ "$CODE" = "403" ] || fail "틀린 토큰에 폰이 $CODE 로 답했다"

# 끝: 폰 서버를 닫고 JVM 쪽 결과를 본다
: > "$PD/stop"
wait "$GRADLE2_PID" || fail "JVM 폰 서버 E2E 테스트가 실패했다"
GRADLE2_PID=""
[ -f "$RESULT2" ] || fail "JVM 테스트 결과 파일이 없다: $RESULT2"
grep -q 'tests="1" skipped="0" failures="0" errors="0"' "$RESULT2" || fail "JVM 폰 서버 E2E 테스트가 건너뛰어졌거나 실패했다"
grep -q 'E2E-PHONE-OK' "$RESULT2" || fail "JVM 폰 서버 E2E 테스트가 끝까지 돌지 않았다"

# 폰이 받은 순서·이어받기 기록
"$PY" -B - "$PD/events.jsonl" "$CUT" <<'EVENTS' || fail "폰 쪽 기록이 다르다"
import json, sys
rows = [json.loads(l) for l in open(sys.argv[1], encoding="utf-8") if l.strip()]
notify = [(r["key"], r["do"]) for r in rows if r["kind"] == "notify"]
assert notify == [("e2e-reply", "reply"), ("e2e-action", "action"), ("e2e-dismiss", "dismiss")], notify
assert [r["text"] for r in rows if r["kind"] == "notify" and r["do"] == "reply"] == ["E2E 답장"]
assert [r["index"] for r in rows if r["kind"] == "notify" and r["do"] == "action"] == [2]
calls = [r["action"] for r in rows if r["kind"] == "call"]
assert calls == ["answer", "hang_up", "decline"], calls
fetch = [r.get("budget") for r in rows if r["kind"] == "fetch"]
assert fetch == [int(sys.argv[2]), None], fetch
assert [r["name"] for r in rows if r["kind"] == "saved"] == ["맥에서 폰으로 (2부).bin"]
EVENTS
if grep -q 'E2E 답장\|E2E 이름\|E2E 닫을 전화' "$P2/state/clipd.log" "$P2/clipd.out" 2>/dev/null; then
  fail "답장 글이나 통화 상대 이름이 clipd 로그에 남았다"
fi
if grep -q 'Traceback' "$P2/clipd.out" "$P2/state/clipd.log" 2>/dev/null; then
  fail "2부 clipd 에서 예외가 났다"
fi

echo "✅ e2e 2부 통과(맥 → JVM 폰 서버): 페어링 · 알림 답장·버튼·닫기 · 통화 받기·끊기·수신 중 닫기=거절 · clipd /push 클립보드 · clip2phone · 클립보드 이미지 · file2phone $(wc -c < "$DOWN2_FILE" | tr -d ' ')바이트(${CUT} 에서 끊긴 뒤 이어 받기) · 틀린 토큰 403"
