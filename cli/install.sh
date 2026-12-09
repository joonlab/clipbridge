#!/bin/bash
# install.sh — cli/ 의 명령을 ~/.local/bin 에 심링크로 걸고, 설정 파일과 공유 토큰을 준비한다.
# (다시 돌려도 안전하다. 이미 있는 토큰은 바꾸지 않는다)
#
#   cli/install.sh             ~/.local/bin 에
#   cli/install.sh <디렉터리>   다른 곳에
set -euo pipefail
CB_DIR="$(cd "$(dirname "$(readlink -f "$0" 2>/dev/null || echo "$0")")" && pwd)"
DEST="${1:-$HOME/.local/bin}"
mkdir -p "$DEST"
for f in clip2phone file2phone link2phone phone-notify phone-sms clipbridge-deploy \
         phone phone-cam screen2 phone-home clipbridge-pair phone-battery phone-media phone-ring phone-photos phone-call; do
  chmod +x "$CB_DIR/$f"
  ln -sfn "$CB_DIR/$f" "$DEST/$f"
  echo "  $DEST/$f → cli/$f"
done
case ":$PATH:" in *":$DEST:"*) ;; *) echo "⚠️ $DEST 가 PATH 에 없다 — 셸 설정에 추가할 것";; esac

# 설정 파일과 토큰. 없으면 예시를 복사하고, 토큰이 비어 있으면 여기서 만든다.
# 토큰 값은 화면에 찍지 않는다. 파일 권한은 600 으로 둔다(토큰이 들어 있다).
CFG="${CLIPBRIDGE_CONFIG:-$HOME/.config/clipbridge/clipbridge.env}"
if [ ! -f "$CFG" ]; then
  mkdir -p "$(dirname "$CFG")"
  (umask 077; cp "$CB_DIR/../config.example.env" "$CFG")
  echo "  설정 파일을 만들었다: $CFG (맥·폰 주소는 직접 채울 것)"
fi
chmod 600 "$CFG"
python3 - "$CFG" <<'PY'
import os, re, secrets, sys
path = sys.argv[1]
with open(path, encoding="utf-8") as f:
    lines = f.read().splitlines(keepends=True)
pat = re.compile(r'^\s*(export\s+)?CLIPBRIDGE_TOKEN\s*=\s*["\']?([^"\'\s#]*)')
found = False
for i, line in enumerate(lines):
    m = pat.match(line)
    if not m:
        continue
    found = True
    if m.group(2):
        print("  토큰: 이미 있다(바꾸지 않음)")
        sys.exit(0)
    lines[i] = f"CLIPBRIDGE_TOKEN={secrets.token_hex(24)}\n"
    break
if not found:
    if lines and not lines[-1].endswith("\n"):
        lines[-1] += "\n"
    lines.append(f"CLIPBRIDGE_TOKEN={secrets.token_hex(24)}\n")
tmp = path + ".tmp"
fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
with os.fdopen(fd, "w", encoding="utf-8") as f:
    f.writelines(lines)
os.replace(tmp, path)
print("  토큰: 새로 만들었다(48자, 값은 출력하지 않음). 폰은 clipbridge-pair 로 페어링한다")
PY
