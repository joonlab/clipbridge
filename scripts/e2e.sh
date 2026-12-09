#!/usr/bin/env bash
# 크로스플랫폼 E2E: 시험용 clipd 를 띄우고, 폰 앱의 JVM 코드(MacApi·MacClient·PairUri)로
# 페어링 → 클립보드 왕복 → 파일 → 알림을 주고받은 뒤, 맥 쪽 결과를 직접 확인하고 서버를 끈다.
#
#   scripts/e2e.sh                 # 그대로 실행
#   E2E_GRADLE_ARGS=--offline scripts/e2e.sh
#
# 진짜 맥 클립보드·알림센터와 실행 중인 clipd(8787)는 건드리지 않는다:
#   - clipd 는 CLIPBRIDGE_FAKE_MAC=1(클립보드·알림 대신 파일)과 CLIPBRIDGE_TEST_LISTEN=127.0.0.1:0(임의 포트)으로 띄운다
#   - HOME·설정·상태·받은 파일 폴더는 모두 임시 폴더다. 끝나면 지운다
# 형식과 순서는 protocol/PROTOCOL.md 9절.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
PY="$(python3 -c 'import sys; print(sys.executable)')"
WORK="$(mktemp -d "${TMPDIR:-/tmp}/clipbridge-e2e.XXXXXX")"
LOG="$WORK/clipd.out"
CLIPD_PID=""

cleanup() {
  if [ -n "$CLIPD_PID" ] && kill -0 "$CLIPD_PID" 2>/dev/null; then
    kill "$CLIPD_PID" 2>/dev/null || true
    wait "$CLIPD_PID" 2>/dev/null || true
  fi
  rm -rf "$WORK"
}
trap cleanup EXIT

fail() {
  echo "❌ $*" >&2
  echo "── clipd 출력 ──" >&2
  cat "$LOG" >&2 2>/dev/null || true
  cat "$WORK/state/clipd.log" >&2 2>/dev/null || true
  exit 1
}

mkdir -p "$WORK/home" "$WORK/config" "$WORK/state" "$WORK/inbox" "$WORK/send"
chmod 700 "$WORK/config"

# 시험 토큰(맥 CLI 용). 명령 인자로 넘기지 않고 권한 600 설정 파일에 쓴다.
(umask 077; "$PY" -c 'import secrets; print("CLIPBRIDGE_TOKEN=" + secrets.token_hex(24))' > "$WORK/config/clipbridge.env")

# 맥 클립보드 시작값(가짜 클립보드 파일), 폰에서 보낼 글과 파일
MAC_TEXT="맥에서 복사해 둔 글 (E2E)"
TEXT=$'폰에서 보낸 글 ✓ "따옴표"\n둘째 줄 — E2E'
printf '%s' "$MAC_TEXT" > "$WORK/state/fake-clipboard.txt"
SEND_FILE="$WORK/send/e2e 파일 (폰).bin"
head -c 3145728 /dev/urandom > "$SEND_FILE"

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
code, token, _ = store.start("e2e-mac.example.ts.net", int(sys.argv[2]))
print(pairing.build_uri("e2e-mac.example.ts.net", int(sys.argv[2]), code, token))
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

"$PY" -B - "$WORK/state/fake-notify.jsonl" <<'PY' || fail "맥 (가짜) 알림 기록이 다르다"
import json, sys
rows = [json.loads(l) for l in open(sys.argv[1], encoding="utf-8") if l.strip()]
assert {"title": "E2E 앱", "body": "E2E 본문", "actions": ["읽음"], "reply": True} in rows, rows
PY

"$PY" -B - "$WORK/config/devices.json" <<'PY' || fail "페어링한 기기가 devices.json 에 없다"
import json, sys
devs = json.load(open(sys.argv[1], encoding="utf-8"))["devices"]
assert [d["name"] for d in devs] == ["E2E Phone"], devs
PY
[ ! -e "$WORK/config/pairing-pending.json" ] || fail "확정 뒤에도 페어링 대기 기록이 남았다"

if grep -q 'Traceback' "$LOG" "$WORK/state/clipd.log" 2>/dev/null; then
  fail "clipd 에서 예외가 났다"
fi

echo "✅ e2e 통과: 페어링 · 클립보드 왕복 · 파일 $(wc -c < "$SEND_FILE" | tr -d ' ')바이트 · 알림 · /watch · 틀린 토큰 403"
