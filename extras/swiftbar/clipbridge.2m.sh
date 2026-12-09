#!/usr/bin/env bash
# <xbar.title>ClipBridge 폰 배터리</xbar.title>
# <xbar.desc>메뉴바에 폰 배터리를 보여 준다. 메뉴에서 폰 벨·미디어를 다룬다.</xbar.desc>
# <xbar.dependencies>bash, curl, python3, ClipBridge cli(install.sh)</xbar.dependencies>
# <swiftbar.hideAbout>true</swiftbar.hideAbout>
# <swiftbar.hideRunInTerminal>true</swiftbar.hideRunInTerminal>
#
# SwiftBar 플러그인. 파일 이름의 2m 은 2분마다 새로 읽는다는 뜻이다.
# 설치 방법은 README «메뉴바에 폰 배터리(SwiftBar)» 절을 볼 것. 이 파일을 자동으로 설치하는 스크립트는 없다.
#
# ClipBridge 명령(phone-battery 등)을 찾는 폴더: CLIPBRIDGE_BIN, 없으면 ~/.local/bin(cli/install.sh 기본값).

BIN="${CLIPBRIDGE_BIN:-$HOME/.local/bin}"

if [ ! -x "$BIN/phone-battery" ]; then
  echo "📱 !"
  echo "---"
  echo "phone-battery 를 찾지 못했다: $BIN"
  echo "cli/install.sh 를 먼저 실행할 것"
  exit 0
fi

"$BIN/phone-battery" --short 2>/dev/null || true
echo "---"
"$BIN/phone-battery" 2>/dev/null | sed 's/|/¦/g' || echo "배터리를 읽지 못했다"
if [ -x "$BIN/phone-media" ]; then
  echo "---"
  "$BIN/phone-media" 2>/dev/null | head -n 3 | sed 's/|/¦/g'
  echo "재생/일시정지 | bash=$BIN/phone-media param1=toggle terminal=false refresh=true"
  echo "다음 곡 | bash=$BIN/phone-media param1=next terminal=false refresh=true"
  echo "이전 곡 | bash=$BIN/phone-media param1=previous terminal=false refresh=true"
fi
if [ -x "$BIN/phone-ring" ]; then
  echo "---"
  echo "폰 찾기(벨 울리기) | bash=$BIN/phone-ring terminal=false"
  echo "벨 끄기 | bash=$BIN/phone-ring param1=stop terminal=false"
fi
echo "---"
echo "새로 고침 | refresh=true"
