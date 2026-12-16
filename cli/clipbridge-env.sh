# clipbridge-env.sh — cli/ 의 모든 명령이 source 하는 공통 설정.
#
# 값은 ~/.config/clipbridge/clipbridge.env (또는 $CLIPBRIDGE_CONFIG) 에서 읽는다.
# 이미 환경변수로 넘어온 값이 있으면 그쪽이 이긴다.

CLIPBRIDGE_CONFIG="${CLIPBRIDGE_CONFIG:-$HOME/.config/clipbridge/clipbridge.env}"
if [ -f "$CLIPBRIDGE_CONFIG" ]; then
  # 이미 설정된 환경변수를 덮지 않도록, 비어 있는 것만 채운다
  while IFS='=' read -r _k _v; do
    case "$_k" in ''|\#*) continue ;; esac
    _k="${_k#export }"; _k="${_k//[[:space:]]/}"
    [ -n "${!_k-}" ] && continue
    _v="${_v%\"}"; _v="${_v#\"}"; _v="${_v%\'}"; _v="${_v#\'}"
    _v="${_v//\$HOME/$HOME}"
    export "$_k=$_v"
  done < "$CLIPBRIDGE_CONFIG"
  unset _k _v
fi

ANDROID_SDK_ROOT="${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}"
export PATH="/opt/homebrew/bin:/usr/local/bin:$ANDROID_SDK_ROOT/platform-tools:$PATH"

MAC="${CLIPBRIDGE_MAC_HOST-}"
PHONE="${CLIPBRIDGE_PHONE_HOST-}"
TOKEN="${CLIPBRIDGE_TOKEN-}"
# 포트. 평소에는 바꿀 일이 없다(시험에서 127.0.0.1 임의 포트로 돌릴 때 쓴다)
PHONE_PORT="${CLIPBRIDGE_PHONE_PORT:-8788}"
MAC_PORT="${CLIPBRIDGE_MAC_PORT:-8787}"

# 폰으로 보낼 때 쓰는 토큰과 주소. 페어링(clipbridge-pair)한 기기가 있으면 그 기기 토큰을 쓰고,
# 폰 주소가 설정에 없으면 페어링 때 본 주소를 쓴다. 페어링 전이면 예전처럼 CLIPBRIDGE_TOKEN.
_cb_srv="$(cd "$(dirname "${BASH_SOURCE[0]}")/../server" 2>/dev/null && pwd)"
PHONE_TOKEN="$TOKEN"
if [ -n "$_cb_srv" ] && [ -f "$_cb_srv/pairing.py" ]; then
  { IFS= read -r _pt; IFS= read -r _ph; } < <(python3 -I "$_cb_srv/pairing.py" phone-env 2>/dev/null || true)
  [ -n "${_pt-}" ] && PHONE_TOKEN="$_pt"
  [ -z "$PHONE" ] && [ -n "${_ph-}" ] && PHONE="$_ph"
  unset _pt _ph
fi
unset _cb_srv

# 토큰 헤더는 명령 인자로 싣지 않는다. curl -H @<(cb_phone_tok) 처럼 파일 디스크립터로 넘긴다.
# -H "X-ClipBridge-Token: $TOKEN" 으로 쓰면 curl 이 도는 동안 ps 로 토큰이 보인다.
# printf 는 bash 내장 명령이라 새 프로세스를 만들지 않는다(server/tests/test_cli_token_args.py 가 검사).
cb_phone_tok() { printf 'X-ClipBridge-Token: %s\n' "$PHONE_TOKEN"; }
cb_mac_tok()   { printf 'X-ClipBridge-Token: %s\n' "$TOKEN"; }

# 설정이 빠졌을 때 조용히 엉뚱한 곳으로 보내지 않게, 쓰기 전에 확인한다.
cb_need() {
  local miss=()
  for v in "$@"; do
    case "$v" in
      mac)   [ -n "$MAC" ]   || miss+=(CLIPBRIDGE_MAC_HOST) ;;
      phone) [ -n "$PHONE" ] || miss+=(CLIPBRIDGE_PHONE_HOST) ;;
      token) [ -n "$TOKEN" ] || miss+=(CLIPBRIDGE_TOKEN) ;;
    esac
  done
  if [ ${#miss[@]} -gt 0 ]; then
    printf '설정이 비어 있다: %s\n  → %s 를 채울 것 (config.example.env 참고)\n' \
      "${miss[*]}" "$CLIPBRIDGE_CONFIG" >&2
    exit 1
  fi
}
