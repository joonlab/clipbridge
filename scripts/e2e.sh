#!/usr/bin/env bash
# 크로스플랫폼 E2E: 시험용 clipd 를 띄우고, 폰 앱의 JVM 코드(MacApi·MacClient·PairUri)로
# 페어링 → 클립보드 왕복 → 파일(예전 방식·이어받기 업로드·이어받기 다운로드) → 클립보드 이미지 →
# 맥에서 열기 → 알림을 주고받은 뒤, 맥 쪽 결과를 직접 확인하고 서버를 끈다.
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

echo "✅ e2e 통과: 페어링 · 클립보드 왕복 · 파일 $(wc -c < "$SEND_FILE" | tr -d ' ')바이트(예전 방식, 1MB 뒤 이어 보내기) · 맥→폰 ${DOWN_SIZE}바이트(700000 뒤 이어 받기) · 클립보드 이미지 · 맥에서 열기 · 알림 · /watch · 배터리 보고 · 통화 상태 · 틀린 토큰 403"
