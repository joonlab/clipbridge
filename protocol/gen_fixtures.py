#!/usr/bin/env python3
"""protocol/fixtures/*.json(맥·폰 계약 표본)을 만드는 스크립트. 표본의 원본은 이 파일이다.

  python3 protocol/gen_fixtures.py          표본 파일을 모두 다시 쓴다
  python3 protocol/gen_fixtures.py --check  쓰지 않고 비교만 한다(다르면 이유를 찍고 종료 코드 1)

표본을 고치거나 더할 때는 JSON 파일을 손으로 고치지 않고 아래 add(...) 를 고친 뒤 이 스크립트를 돌린다.
server/tests/test_protocol_fixtures.py 가 --check 와 같은 비교를 하므로, 스크립트와 파일이 어긋나면 테스트가 실패한다.

규칙(protocol/PROTOCOL.md 7절)
- 값은 모두 지어낸 것이다. 실제 tailnet 주소·기기 이름·토큰·전화번호·대화·알림 내용은 넣지 않는다.
- 헤더의 토큰 자리는 TOKEN("{{TOKEN}}")이고, 테스트가 자기 토큰으로 바꾼다.
- 해시·바이트 수·Content-Range 처럼 다른 값에서 나오는 값은 손으로 적지 않고 계산한다.
- 파일은 json.dumps(ensure_ascii=False, indent=2) 와 끝 줄바꿈 하나로 쓴다. 최상위 키 순서는 KEY_ORDER 를 따른다.

표준 라이브러리만 쓴다.
"""
import argparse
import base64
import hashlib
import json
import os
import sys
import urllib.parse

HERE = os.path.dirname(os.path.abspath(__file__))
OUT_DIR = os.path.join(HERE, "fixtures")
KEY_ORDER = ("id", "about", "server", "client", "setup", "request", "response", "effect")

# ── 공통 값 ─────────────────────────────────────────────────────────────────
TOKEN = "{{TOKEN}}"
JSON = "application/json"
JSON_UTF8 = "application/json; charset=utf-8"
TEXT_UTF8 = "text/plain; charset=utf-8"
OCTET = "application/octet-stream"
PNG = "image/png"

# 페어링 표본의 대기 기록 토큰(지어낸 값)
PAIR_TOKEN = "fixtureOnlyPairToken_0123456789abcdefABCDEF"

# 1x1 PNG(클립보드 이미지 표본)
PNG_1PX_B64 = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGMwTpsJAAICATNWh+JUAAAAAElFTkSuQmCC"


def nbytes(text):
    """UTF-8 바이트 수"""
    return len(text.encode("utf-8"))


def sha256_hex(text):
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def b64(raw):
    return base64.b64encode(raw).decode("ascii")


def fn(name):
    """X-Filename 헤더 값. 폰 URLEncoder·맥 quote_plus 와 같다(공백은 +)."""
    return urllib.parse.quote_plus(name)


# 폰 → 맥 이어받기(/files/<id> PUT·HEAD) 표본 파일. 앞 UPLOAD_PART 바이트까지 받다 끊긴 상황을 쓴다.
UPLOAD_TEXT = "resume-fixture 0123456789\n이어받기 표본 파일\n"
UPLOAD_ID = sha256_hex(UPLOAD_TEXT)
UPLOAD_SIZE = nbytes(UPLOAD_TEXT)
UPLOAD_PART = 15
# 내용의 해시와 다른 id(해시 불일치·없는 파일 표본). 64자 16진수면 무엇이든 된다.
BAD_HASH_ID = "9d9d56051b7344b869e54a8ecebf1b39f21fe2449222bbdd135e9a608b216738"

# 맥 → 폰 내려받기(cli/file2phone → /fetch → GET /files/<id>) 표본 파일
OFFER_TEXT = "mac-offer 0123456789\n맥에서 보낸 표본\n"
OFFER_ID = sha256_hex(OFFER_TEXT)
OFFER_SIZE = nbytes(OFFER_TEXT)

# 사진 원본·썸네일. 바이트는 지어낸 값이다(썸네일은 JPEG 앞뒤 표식만 맞춘다).
PHOTO_TEXT = "지어낸 사진 바이트"
PHOTO_RANGE_FROM = 10
THUMB_JPEG = b"\xff\xd8\xff\xe0" + "표본 썸네일".encode("utf-8") + b"\xff\xd9"

FIXTURES = {}


def req(method, path, headers, body=None):
    return {"method": method, "path": path, "headers": headers, "body": body}


def add(fid, about, server, client, request, response, setup=None, effect=None):
    if fid in FIXTURES:
        raise SystemExit(f"표본 id 가 두 번 나온다: {fid}")
    if not fid.startswith(server + "."):
        raise SystemExit(f"{fid}: id 는 server 이름({server}.)으로 시작해야 한다")
    obj = {"id": fid, "about": about, "server": server, "client": client,
           "setup": setup, "request": request, "response": response, "effect": effect}
    FIXTURES[fid] = {k: obj[k] for k in KEY_ORDER if obj[k] is not None}


# ── 표본 ────────────────────────────────────────────────────────────────────
# 파일 이름 순. 맥 clipd 가 받는 것(mac.*) 다음에 폰 수신 서버가 받는 것(phone.*).

add('mac.battery.get',
    about='폰이 마지막으로 보고한 배터리(cli/phone-battery 가 폰에 직접 못 닿을 때). age_s 는 받은 뒤 지난 초',
    server='mac', client='mac-cli',
    setup={'battery': {'level': 80, 'charging': True, 'plugged': 'usb', 'temp_c': 30.0}},
    request=req('GET', '/battery', {'X-ClipBridge-Token': TOKEN}),
    response={'status': 200,
              'json': {'ok': True,
                       'battery': {'level': 80,
                                   'charging': True,
                                   'plugged': 'usb',
                                   'temp_c': 30.0,
                                   'received_at': '<int>'},
                       'age_s': '<int>'}},
)

add('mac.battery.get.none',
    about='아직 보고가 없으면 battery·age_s 가 null',
    server='mac', client='mac-cli',
    request=req('GET', '/battery', {'X-ClipBridge-Token': TOKEN}),
    response={'status': 200, 'json': {'ok': True, 'battery': None, 'age_s': None}},
)

add('mac.battery.post',
    about='폰 배터리가 바뀌었다(앱 BatteryWatch). 퍼센트·충전 상태가 바뀔 때와 30분마다 보낸다. low 는 이번 값으로 «배터리 부족» 알림을 띄웠는지',
    server='mac', client='phone-app',
    request=req('POST', '/battery', {'Content-Type': JSON_UTF8, 'X-ClipBridge-Token': TOKEN}, body={'json': {'level': 57, 'charging': False, 'plugged': 'none', 'temp_c': 31.5}}),
    response={'status': 200, 'json': {'ok': True, 'low': False}},
    effect={'mac_battery': {'level': 57, 'charging': False, 'plugged': 'none', 'temp_c': 31.5}},
)

add('mac.battery.post.low',
    about='충전 중이 아닌데 기준(기본 15%) 이하로 내려왔다. 맥 알림을 한 번 띄운다. 이미 낮던 값에서 더 내려가면 다시 띄우지 않는다',
    server='mac', client='phone-app',
    setup={'battery': {'level': 16, 'charging': False, 'plugged': 'none', 'temp_c': None}},
    request=req('POST', '/battery', {'Content-Type': JSON_UTF8, 'X-ClipBridge-Token': TOKEN}, body={'json': {'level': 15, 'charging': False, 'plugged': 'none', 'temp_c': None}}),
    response={'status': 200, 'json': {'ok': True, 'low': True}},
    effect={'mac_battery': {'level': 15, 'charging': False, 'plugged': 'none', 'temp_c': None},
            'mac_notification': {'title': '폰 배터리 15%', 'body': '충전기를 연결해 주세요'}},
)

add('mac.call.post.active',
    about='통화 중. 이름이 없으면 번호를 제목으로 쓴다. 버튼은 끊기 하나',
    server='mac', client='phone-app',
    request=req('POST', '/call', {'Content-Type': JSON_UTF8, 'X-ClipBridge-Token': TOKEN}, body={'json': {'key': '0|com.example.dialer|1|null|10002',
                       'pkg': 'com.example.dialer',
                       'state': 'active',
                       'name': None,
                       'number': '12345',
                       'actions': ['hang_up']}}),
    response={'status': 200, 'json': {'ok': True, 'shown': True}},
    effect={'mac_notification': {'title': '12345', 'body': '통화 중', 'actions': ['끊기'], 'call': 'active'}},
)

add('mac.call.post.bad',
    about='state 가 ringing·active·ended 가 아니면 400',
    server='mac', client='phone-app',
    request=req('POST', '/call', {'Content-Type': JSON_UTF8, 'X-ClipBridge-Token': TOKEN}, body={'json': {'key': '0|com.example.dialer|1|null|10002',
                       'pkg': 'com.example.dialer',
                       'state': 'missed',
                       'name': None,
                       'number': None,
                       'actions': []}}),
    response={'status': 400, 'json': {'ok': False, 'error': 'bad call'}},
)

add('mac.call.post.ended',
    about='통화 알림이 사라졌다(끊김·거절·부재중). 맥에 떠 있던 통화 알림을 치운다. shown 은 false',
    server='mac', client='phone-app',
    request=req('POST', '/call', {'Content-Type': JSON_UTF8, 'X-ClipBridge-Token': TOKEN}, body={'json': {'key': '0|com.example.dialer|1|null|10002',
                       'pkg': 'com.example.dialer',
                       'state': 'ended',
                       'name': '지어낸 이름',
                       'number': '12345',
                       'actions': []}}),
    response={'status': 200, 'json': {'ok': True, 'shown': False}},
)

add('mac.call.post.ringing',
    about='전화가 왔다. 폰 앱이 통화 알림(CallStyle 또는 CATEGORY_CALL)을 읽어 보낸다. 맥은 받기·거절 버튼이 있는 알림을 띄우고, 누르면 폰 POST /call/action 으로 돌려보낸다. 이름·번호는 로그에 남기지 않는다',
    server='mac', client='phone-app',
    request=req('POST', '/call', {'Content-Type': JSON_UTF8, 'X-ClipBridge-Token': TOKEN}, body={'json': {'key': '0|com.example.dialer|1|null|10002',
                       'pkg': 'com.example.dialer',
                       'state': 'ringing',
                       'name': '지어낸 이름',
                       'number': '12345',
                       'actions': ['answer', 'decline']}}),
    response={'status': 200, 'json': {'ok': True, 'shown': True}},
    effect={'mac_notification': {'title': '지어낸 이름',
                                 'body': '전화가 왔어요',
                                 'actions': ['받기', '거절'],
                                 'call': 'ringing'}},
)

add('mac.clip-image.not-png',
    about='PNG 서명으로 시작하지 않으면 415',
    server='mac', client='phone-app',
    request=req('POST', '/clip-image', {'Content-Type': PNG, 'X-ClipBridge-Token': TOKEN}, body={'text': 'not a png'}),
    response={'status': 415, 'json': {'ok': False, 'error': 'not png'}},
    effect={'mac_clipboard_image': None},
)

add('mac.clip-image.post',
    about='폰 클립보드의 이미지(PNG)를 맥 클립보드로',
    server='mac', client='phone-app',
    request=req('POST', '/clip-image', {'Content-Type': PNG, 'X-ClipBridge-Token': TOKEN}, body={'base64': PNG_1PX_B64}),
    response={'status': 200, 'json': {'ok': True, 'bytes': 69}},
    effect={'mac_clipboard_image': PNG_1PX_B64},
)

add('mac.clip.get',
    about='지금 맥 클립보드를 읽는다',
    server='mac', client='phone-app',
    setup={'mac_clipboard': '맥에서 복사한 글 ✓'},
    request=req('GET', '/clip', {'X-ClipBridge-Token': TOKEN}),
    response={'status': 200, 'json': {'ok': True, 'text': '맥에서 복사한 글 ✓'}},
)

add('mac.clip.post.json',
    about='Content-Type 이 application/json 이면 {"text": ...} 로도 받는다',
    server='mac', client='mac-cli',
    request=req('POST', '/clip', {'Content-Type': JSON_UTF8, 'X-ClipBridge-Token': TOKEN}, body={'json': {'text': 'JSON 으로 보낸 글'}}),
    response={'status': 200, 'json': {'ok': True, 'chars': 12}},
    effect={'mac_clipboard': 'JSON 으로 보낸 글'},
)

add('mac.clip.post.text',
    about='폰 클립보드를 맥으로(평문 본문). chars 는 유니코드 코드포인트 수',
    server='mac', client='phone-app',
    request=req('POST', '/clip', {'Content-Type': TEXT_UTF8, 'X-ClipBridge-Token': TOKEN}, body={'text': '클립보드 시험 문장 ✓ "따옴표"\n둘째 줄\t탭'}),
    response={'status': 200, 'json': {'ok': True, 'chars': 25}},
    effect={'mac_clipboard': '클립보드 시험 문장 ✓ "따옴표"\n둘째 줄\t탭'},
)

add('mac.error.forbidden',
    about='토큰이 없으면 403. 클립보드는 바뀌지 않는다',
    server='mac', client='phone-app',
    request=req('POST', '/clip', {'Content-Type': TEXT_UTF8}, body={'text': '막혀야 하는 글'}),
    response={'status': 403, 'json': {'ok': False, 'error': 'forbidden'}},
    effect={'mac_clipboard': None},
)

add('mac.error.not-found',
    about='없는 경로',
    server='mac', client='mac-cli',
    request=req('GET', '/nope', {'X-ClipBridge-Token': TOKEN}),
    response={'status': 404, 'json': {'ok': False, 'error': 'not found'}},
)

add('mac.error.query-token',
    about='토큰을 URL 쿼리에 실으면 이유를 담아 403',
    server='mac', client='mac-cli',
    request=req('GET', '/watch?token=not-a-real-token', {}),
    response={'status': 403,
              'json': {'ok': False, 'error': 'token must be sent in X-ClipBridge-Token header, not in the URL'}},
)

add('mac.file.post',
    about='폰에서 맥으로 파일. 이름은 URL 인코딩(공백은 +), 본문은 파일 바이트',
    server='mac', client='phone-app',
    request=req('POST', '/file', {'Content-Type': OCTET, 'X-Filename': fn('회의 메모 (초안).txt'), 'X-ClipBridge-Token': TOKEN}, body={'text': '합성 파일 내용\n두 번째 줄\n'}),
    response={'status': 200, 'json': {'ok': True, 'saved': '회의 메모 (초안).txt', 'bytes': 36}},
    effect={'inbox_file': {'name': '회의 메모 (초안).txt', 'text': '합성 파일 내용\n두 번째 줄\n'}},
)

add('mac.files.get.missing',
    about='내보낸 목록에 없는 파일',
    server='mac', client='phone-app',
    request=req('GET', f'/files/{BAD_HASH_ID}', {'X-ClipBridge-Token': TOKEN}),
    response={'status': 404, 'json': {'ok': False, 'error': 'not found'}},
)

add('mac.files.get.range',
    about='맥이 내보낸 파일(cli/file2phone)을 폰이 10바이트 뒤부터 이어 받는다',
    server='mac', client='phone-app',
    setup={'offer': {'name': '맥에서 보낸 표본.txt', 'text': OFFER_TEXT}},
    request=req('GET', f'/files/{OFFER_ID}', {'Range': 'bytes=10-', 'X-ClipBridge-Token': TOKEN}),
    response={'status': 206,
              'text': '0123456789\n맥에서 보낸 표본\n',
              'headers': {'Content-Range': f'bytes 10-{OFFER_SIZE - 1}/{OFFER_SIZE}', 'X-File-Sha256': OFFER_ID}},
)

add('mac.files.head',
    about='이어 보내기 전에 맥이 가진 바이트 수를 묻는다(Upload-Offset)',
    server='mac', client='phone-app',
    setup={'upload_part': {'id': UPLOAD_ID, 'text': UPLOAD_TEXT[:UPLOAD_PART]}},
    request=req('HEAD', f'/files/{UPLOAD_ID}', {'X-ClipBridge-Token': TOKEN}),
    response={'status': 200, 'json': None, 'headers': {'Upload-Offset': str(UPLOAD_PART)}},
)

add('mac.files.head.none',
    about='받은 적 없는 파일이면 404(처음부터 보낸다)',
    server='mac', client='phone-app',
    request=req('HEAD', f'/files/{UPLOAD_ID}', {'X-ClipBridge-Token': TOKEN}),
    response={'status': 404, 'json': None, 'headers': {}},
)

add('mac.files.put.bad-hash',
    about='다 받았는데 내용의 SHA-256 이 id 와 다르면 버리고 422',
    server='mac', client='phone-app',
    request=req('PUT', f'/files/{BAD_HASH_ID}', {'Content-Type': OCTET,
         'Content-Range': f'bytes 0-{UPLOAD_SIZE - 1}/{UPLOAD_SIZE}',
         'X-Filename': fn('이어받기 표본.txt'),
         'X-ClipBridge-Token': TOKEN}, body={'text': UPLOAD_TEXT}),
    response={'status': 422, 'json': {'ok': False, 'error': 'sha256 mismatch'}},
    effect={'upload_offset': {'id': BAD_HASH_ID,
                              'offset': None}},
)

add('mac.files.put.done',
    about='남은 조각. 다 받으면 SHA-256 이 id 와 같은지 보고 받은 파일 폴더로 옮긴다',
    server='mac', client='phone-app',
    setup={'upload_part': {'id': UPLOAD_ID, 'text': UPLOAD_TEXT[:UPLOAD_PART]}},
    request=req('PUT', f'/files/{UPLOAD_ID}', {'Content-Type': OCTET,
         'Content-Range': f'bytes {UPLOAD_PART}-{UPLOAD_SIZE - 1}/{UPLOAD_SIZE}',
         'X-Filename': fn('이어받기 표본.txt'),
         'X-ClipBridge-Token': TOKEN}, body={'text': UPLOAD_TEXT[UPLOAD_PART:]}),
    response={'status': 200,
              'json': {'ok': True, 'done': True, 'offset': UPLOAD_SIZE, 'saved': '이어받기 표본.txt', 'sha256': UPLOAD_ID}},
    effect={'inbox_file': {'name': '이어받기 표본.txt', 'text': UPLOAD_TEXT},
            'upload_offset': {'id': UPLOAD_ID, 'offset': None}},
)

add('mac.files.put.offset',
    about='시작 위치가 맥이 가진 바이트 수보다 뒤면(빈 곳이 생기므로) 409 와 지금 위치',
    server='mac', client='phone-app',
    setup={'upload_part': {'id': UPLOAD_ID, 'text': UPLOAD_TEXT[:UPLOAD_PART]}},
    request=req('PUT', f'/files/{UPLOAD_ID}', {'Content-Type': OCTET,
         'Content-Range': f'bytes 20-{UPLOAD_SIZE - 1}/{UPLOAD_SIZE}',
         'X-Filename': fn('이어받기 표본.txt'),
         'X-ClipBridge-Token': TOKEN}, body={'text': UPLOAD_TEXT[20:]}),
    response={'status': 409,
              'json': {'ok': False, 'error': 'offset mismatch', 'offset': UPLOAD_PART},
              'headers': {'Upload-Offset': str(UPLOAD_PART)}},
    effect={'upload_offset': {'id': UPLOAD_ID, 'offset': UPLOAD_PART}},
)

add('mac.files.put.part',
    about='첫 조각. 아직 다 오지 않았으면 done=false 와 지금 위치를 준다',
    server='mac', client='phone-app',
    request=req('PUT', f'/files/{UPLOAD_ID}', {'Content-Type': OCTET,
         'Content-Range': f'bytes 0-{UPLOAD_PART - 1}/{UPLOAD_SIZE}',
         'X-Filename': fn('이어받기 표본.txt'),
         'X-ClipBridge-Token': TOKEN}, body={'text': UPLOAD_TEXT[:UPLOAD_PART]}),
    response={'status': 200, 'json': {'ok': True, 'done': False, 'offset': UPLOAD_PART, 'saved': '', 'sha256': ''}},
    effect={'upload_offset': {'id': UPLOAD_ID, 'offset': UPLOAD_PART}},
)

add('mac.health.anon',
    about='토큰 없이 부르는 /health 는 살아 있다는 것만 알려 준다',
    server='mac', client='phone-app',
    request=req('GET', '/health', {}),
    response={'status': 200, 'json': {'ok': True}},
)

add('mac.health.auth',
    about='토큰이 맞으면 맥 이름(host)도 준다',
    server='mac', client='phone-app',
    request=req('GET', '/health', {'X-ClipBridge-Token': TOKEN}),
    response={'status': 200, 'json': {'ok': True, 'host': '<string>'}},
)

add('mac.notify-filter.get',
    about='지금 알림 필터(phone-notify)',
    server='mac', client='mac-cli',
    request=req('GET', '/notify-filter', {'X-ClipBridge-Token': TOKEN}),
    response={'status': 200,
              'json': {'ok': True, 'filter': {'enabled': True, 'mode': 'deny', 'apps': '<list>'}}},
)

add('mac.notify-filter.post',
    about='알림 필터에 앱 하나를 막는다(phone-notify deny)',
    server='mac', client='mac-cli',
    request=req('POST', '/notify-filter', {'Content-Type': JSON_UTF8, 'X-ClipBridge-Token': TOKEN}, body={'json': {'action': 'deny', 'pkg': 'com.example.noisy'}}),
    response={'status': 200, 'json': {'ok': True, 'filter': '<object>'}},
)

add('mac.notify-removed.post',
    about='폰에서 알림이 지워졌다. 맥에 떠 있는 같은 알림(key)을 치운다. closed 는 떠 있던 것이 있었는지',
    server='mac', client='phone-app',
    request=req('POST', '/notify-removed', {'Content-Type': JSON_UTF8, 'X-ClipBridge-Token': TOKEN}, body={'json': {'key': '0|com.example.chat|7|null|10001'}}),
    response={'status': 200, 'json': {'ok': True, 'closed': '<bool>'}},
)

add('mac.notify-stats.get',
    about='앱별 알림 수(phone-notify stats). 기록이 없으면 빈 객체',
    server='mac', client='mac-cli',
    request=req('GET', '/notify-stats', {'X-ClipBridge-Token': TOKEN}),
    response={'status': 200, 'json': {'ok': True, 'stats': {}}},
)

add('mac.notify.post.actions',
    about='답장 칸과 버튼이 있는 폰 알림. actions 의 index 는 폰 Notification.actions 에서의 위치(답장 action 은 버튼에 넣지 않는다)',
    server='mac', client='phone-app',
    request=req('POST', '/notify', {'Content-Type': JSON_UTF8, 'X-ClipBridge-Token': TOKEN}, body={'json': {'pkg': 'com.example.chat',
                       'app': '예시 메신저',
                       'title': '지어낸 대화방',
                       'text': '합성 데이터로 만든 메시지입니다',
                       'category': 'msg',
                       'when': 1765000000000,
                       'key': '0|com.example.chat|7|null|10001',
                       'actions': [{'index': 1, 'title': '읽음'}, {'index': 2, 'title': '알림 끄기'}],
                       'reply': True}}),
    response={'status': 200, 'json': {'ok': True, 'shown': True}},
    effect={'mac_notification': {'title': '예시 메신저',
                                 'body': '합성 데이터로 만든 메시지입니다',
                                 'actions': ['읽음', '알림 끄기'],
                                 'reply': True}},
)

add('mac.notify.post',
    about='폰 알림 한 건을 맥 알림으로. 버튼과 답장 칸이 없는 알림',
    server='mac', client='phone-app',
    request=req('POST', '/notify', {'Content-Type': JSON_UTF8, 'X-ClipBridge-Token': TOKEN}, body={'json': {'pkg': 'com.example.chat',
                       'app': '예시 메신저',
                       'title': '시험 알림',
                       'text': '합성 데이터로 만든 알림입니다',
                       'category': 'msg',
                       'when': 1765000000000,
                       'key': '0|com.example.chat|1|null|10001',
                       'actions': [],
                       'reply': False}}),
    response={'status': 200, 'json': {'ok': True, 'shown': True}},
    effect={'mac_notification': {'title': '예시 메신저', 'body': '합성 데이터로 만든 알림입니다', 'actions': [], 'reply': False}},
)

add('mac.open.app-scheme',
    about='설정 CLIPBRIDGE_OPEN_SCHEMES 에 넣은 앱 스킴(예: zoommtg)은 맥에서 그 앱으로 연다. 스킴 뒤에 내용이 있어야 한다',
    server='mac', client='phone-app',
    setup={'open_schemes': 'zoommtg,slack'},
    request=req('POST', '/open', {'Content-Type': TEXT_UTF8, 'X-ClipBridge-Token': TOKEN}, body={'text': 'zoommtg://zoom.us/join?confno=1234567890'}),
    response={'status': 200, 'json': {'ok': True, 'opened': True}},
    effect={'mac_opened': 'zoommtg://zoom.us/join?confno=1234567890'},
)

add('mac.open.bad-scheme',
    about='file:·javascript:·vscode: 처럼 맥에서 파일을 열거나 코드를 돌리는 스킴은 설정에 넣어도 열지 않는다(blocked scheme)',
    server='mac', client='phone-app',
    setup={'open_schemes': 'file,zoommtg'},
    request=req('POST', '/open', {'Content-Type': TEXT_UTF8, 'X-ClipBridge-Token': TOKEN}, body={'text': 'file:///etc/hosts'}),
    response={'status': 400, 'json': {'ok': False, 'error': 'blocked scheme'}},
    effect={'mac_opened': None},
)

add('mac.open.scheme-not-allowed',
    about='http·https 도 아니고 설정 CLIPBRIDGE_OPEN_SCHEMES 에도 없는 스킴은 열지 않는다',
    server='mac', client='phone-app',
    request=req('POST', '/open', {'Content-Type': TEXT_UTF8, 'X-ClipBridge-Token': TOKEN}, body={'text': 'vnd.example://open'}),
    response={'status': 400, 'json': {'ok': False, 'error': 'scheme not allowed'}},
    effect={'mac_opened': None},
)

add('mac.open.post',
    about='폰 공유 시트 «맥에서 열기». 맥 기본 브라우저로 연다',
    server='mac', client='phone-app',
    request=req('POST', '/open', {'Content-Type': TEXT_UTF8, 'X-ClipBridge-Token': TOKEN}, body={'text': 'https://example.com/clipbridge-open?q=1&r=2'}),
    response={'status': 200, 'json': {'ok': True, 'opened': True}},
    effect={'mac_opened': 'https://example.com/clipbridge-open?q=1&r=2'},
)

add('mac.pair.bad-code',
    about='코드가 틀리면 403 과 상태 이름(server/pairing.py)',
    server='mac', client='phone-app',
    setup={'pairing': {'code': 'ABCD2345', 'token': PAIR_TOKEN}},
    request=req('POST', '/pair', {'Content-Type': JSON_UTF8}, body={'json': {'code': 'ZZZZ9999', 'name': 'Fixture Phone'}}),
    response={'status': 403, 'json': {'ok': False, 'error': 'bad_code'}},
)

add('mac.pair.code',
    about='페어링 확정(QR 이든 코드 직접 입력이든 같은 요청). 토큰 헤더 없이 보내고, 맥이 응답 본문으로 기기 토큰을 준다',
    server='mac', client='phone-app',
    setup={'pairing': {'code': 'ABCD2345', 'token': PAIR_TOKEN}},
    request=req('POST', '/pair', {'Content-Type': JSON_UTF8}, body={'json': {'code': 'ABCD2345', 'name': 'Fixture Phone'}}),
    response={'status': 200,
              'json': {'ok': True,
                       'device_id': '<string>',
                       'token': PAIR_TOKEN}},
    effect={'device_token': PAIR_TOKEN},
)

add('mac.push.post',
    about='맥 클립보드(또는 본문)를 폰으로 보내라고 clipd 에 시킨다. clipd 는 phone.clip.post 를 보낸다',
    server='mac', client='mac-cli',
    setup={'phone': 'fake'},
    request=req('POST', '/push', {'X-ClipBridge-Token': TOKEN}, body={'text': '맥에서 폰으로 보내는 글'}),
    response={'status': 200, 'json': {'ok': True, 'chars': 13, 'error': None}},
    effect={'phone_clip': '맥에서 폰으로 보내는 글'},
)

add('mac.watch.get',
    about='맥→폰 자동 보내기 상태. phone_reachable 은 한 번도 안 보냈으면 null',
    server='mac', client='phone-app',
    setup={'watch': 'on'},
    request=req('GET', '/watch', {'X-ClipBridge-Token': TOKEN}),
    response={'status': 200,
              'json': {'ok': True, 'watch': True, 'phone': '<string>', 'phone_reachable': '<bool|null>'}},
)

add('mac.watch.post',
    about='자동 보내기 끄기(clip2phone off). 본문은 on 또는 off',
    server='mac', client='mac-cli',
    setup={'watch': 'on'},
    request=req('POST', '/watch', {'X-ClipBridge-Token': TOKEN}, body={'text': 'off'}),
    response={'status': 200, 'json': {'ok': True, 'watch': False}},
    effect={'watch': False},
)

add('phone.battery.get',
    about='폰 배터리를 지금 읽는다(cli/phone-battery). temp_c 는 모르면 null',
    server='phone', client='mac-cli',
    request=req('GET', '/battery', {'X-ClipBridge-Token': TOKEN}),
    response={'status': 200,
              'json': {'ok': True, 'level': 57, 'charging': False, 'plugged': 'none', 'temp_c': 31.5}},
    effect={'battery': {'level': 57, 'charging': False, 'plugged': 'none', 'temp_c': 31.5}},
)

add('phone.call-action.gone',
    about='그 사이 통화 알림이 사라졌다(이미 끊김). 알림에 그 동작이 없으면 422 unsupported, 알림 접근이 꺼져 있으면 503 no_listener',
    server='phone', client='mac-cli',
    request=req('POST', '/call/action', {'X-ClipBridge-Token': TOKEN, 'Content-Type': JSON}, body={'json': {'key': '0|com.example.dialer|1|null|10002', 'action': 'decline'}}),
    response={'status': 404, 'json': {'ok': False, 'error': 'gone'}},
)

add('phone.call-action.post',
    about='맥 통화 알림에서 «받기»를 눌렀다. 폰은 통화 알림의 해당 PendingIntent 를 보낸다(전화 권한 없이). action 은 answer·decline·hang_up',
    server='phone', client='clipd',
    setup={'call_alerter_output': {'activationType': 'actionClicked',
                                   'activationValue': '받기',
                                   'activationValueIndex': '0'}},
    request=req('POST', '/call/action', {'X-ClipBridge-Token': TOKEN, 'Content-Type': JSON}, body={'json': {'key': '0|com.example.dialer|1|null|10002', 'action': 'answer'}}),
    response={'status': 200, 'json': {'ok': True}},
)

add('phone.call-action.close',
    about='수신 중인 맥 통화 알림을 닫았다(alerter closed). clipd 는 거절로 보낸다. 통화 중(끊기 알림)이나 이미 끝난 통화의 알림을 닫으면 아무것도 보내지 않는다',
    server='phone', client='clipd',
    setup={'call_alerter_output': {'activationType': 'closed'}},
    request=req('POST', '/call/action', {'X-ClipBridge-Token': TOKEN, 'Content-Type': JSON}, body={'json': {'key': '0|com.example.dialer|1|null|10002', 'action': 'decline'}}),
    response={'status': 200, 'json': {'ok': True}},
)

add('phone.call-dial.bad',
    about='번호에는 숫자와 * # , ; 와 맨 앞 + 만 쓴다(공백·하이픈·괄호·점은 지운다). 숫자가 2~20개가 아니면 400',
    server='phone', client='mac-cli',
    request=req('POST', '/call/dial', {'X-ClipBridge-Token': TOKEN, 'Content-Type': JSON}, body={'json': {'number': 'call me'}}),
    response={'status': 400, 'json': {'ok': False, 'error': 'bad number'}},
)

add('phone.call-dial.post',
    about='맥에서 전화 걸기(cli/phone-call <번호>). 폰에 «전화 걸기»(CALL_PHONE) 권한이 있으면 바로 건다(ACTION_CALL, mode=call). 백그라운드 실행이 막히면 탭하면 걸리는 알림을 띄우고 opened=false',
    server='phone', client='mac-cli',
    request=req('POST', '/call/dial', {'X-ClipBridge-Token': TOKEN, 'Content-Type': JSON}, body={'json': {'number': '12345'}}),
    response={'status': 200, 'json': {'ok': True, 'opened': '<bool>', 'mode': 'call', 'note': '<string>'}},
)

add('phone.call-dial.fallback',
    about='«전화 걸기» 권한이 없으면 다이얼러에 번호만 채운다(ACTION_DIAL, mode=dial). 통화 버튼은 폰에서 누른다. 오류가 아니라 200 이다',
    server='phone', client='mac-cli',
    request=req('POST', '/call/dial', {'X-ClipBridge-Token': TOKEN, 'Content-Type': JSON}, body={'json': {'number': '12345'}}),
    response={'status': 200, 'json': {'ok': True, 'opened': '<bool>', 'mode': 'dial', 'note': '<string>'}},
)

add('phone.call.get',
    about='지금 폰에 떠 있는 통화(cli/phone-call status). access=false 면 알림 접근이 꺼져 있어 읽지 못했다. actions 는 그 알림에서 누를 수 있는 동작',
    server='phone', client='mac-cli',
    request=req('GET', '/call', {'X-ClipBridge-Token': TOKEN}),
    response={'status': 200,
              'json': {'ok': True,
                       'access': True,
                       'calls': [{'key': '0|com.example.dialer|1|null|10002',
                                  'pkg': 'com.example.dialer',
                                  'state': 'ringing',
                                  'name': '지어낸 이름',
                                  'number': '12345',
                                  'actions': ['answer', 'decline']}]}},
)

add('phone.clip-image.post',
    about='맥 클립보드 이미지를 폰 클립보드로(clipd 가 clipwatch 이미지 이벤트를 받아 보냄)',
    server='phone', client='clipd',
    request=req('POST', '/clip-image', {'X-ClipBridge-Token': TOKEN, 'Content-Type': PNG}, body={'base64': PNG_1PX_B64}),
    response={'status': 200, 'json': {'ok': True, 'bytes': 69}},
)

add('phone.clip.post',
    about='맥에서 폰 클립보드로. clipd 의 push_to_phone 과 cli/clip2phone 이 보낸다. chars 는 UTF-16 글자 수',
    server='phone', client='clipd',
    request=req('POST', '/clip', {'X-ClipBridge-Token': TOKEN, 'Content-Type': TEXT_UTF8}, body={'text': '맥에서 폰으로 보내는 글'}),
    response={'status': 200, 'json': {'ok': True, 'chars': 13}},
)

add('phone.error.forbidden',
    about='토큰이 틀리면 403',
    server='phone', client='mac-cli',
    request=req('POST', '/clip', {'X-ClipBridge-Token': 'wrong-token-for-fixture', 'Content-Type': TEXT_UTF8}, body={'text': '막혀야 하는 글'}),
    response={'status': 403, 'json': {'ok': False, 'error': 'forbidden'}},
)

add('phone.fetch.bad',
    about='id 가 SHA-256 hex 가 아니면 400',
    server='phone', client='mac-cli',
    request=req('POST', '/fetch', {'X-ClipBridge-Token': TOKEN, 'Content-Type': JSON}, body={'json': {'id': '../../etc', 'name': 'x', 'size': 1, 'mime': 'text/plain'}}),
    response={'status': 400, 'json': {'ok': False, 'error': 'bad request'}},
)

add('phone.fetch.post',
    about='맥이 내보낸 파일을 폰이 받아 가게 한다(cli/file2phone). 폰은 GET /files/<id> 로 이어 받는다',
    server='phone', client='mac-cli',
    request=req('POST', '/fetch', {'X-ClipBridge-Token': TOKEN, 'Content-Type': JSON}, body={'json': {'id': OFFER_ID, 'name': '맥에서 보낸 표본.txt', 'size': OFFER_SIZE, 'mime': 'text/plain'}}),
    response={'status': 200,
              'json': {'ok': True, 'saved': '<string>', 'bytes': '<int>', 'resumed_from': '<int>'}},
    effect={'phone_fetch': {'id': OFFER_ID, 'name': '맥에서 보낸 표본.txt', 'size': OFFER_SIZE, 'mime': 'text/plain'}},
)

add('phone.file.post',
    about='맥에서 폰으로 파일(cli/file2phone). 이름은 URL 인코딩, X-Mime 은 MIME 형식',
    server='phone', client='mac-cli',
    request=req('POST', '/file', {'X-ClipBridge-Token': TOKEN,
         'X-Filename': fn('맥에서 보낸 표.csv'),
         'X-Mime': 'text/csv',
         'Content-Type': OCTET}, body={'text': '이름,값\n가,1\n'}),
    response={'status': 200, 'json': {'ok': True, 'saved': '<string>'}},
    effect={'phone_file_name': '맥에서 보낸 표.csv'},
)

add('phone.health.anon',
    about='토큰 없이 부르는 폰 /health',
    server='phone', client='mac-cli',
    request=req('GET', '/health', {}),
    response={'status': 200, 'json': {'ok': True}},
)

add('phone.health.auth',
    about='토큰이 맞으면 기기 이름·열린 주소·권한 4가지(canCall: «전화 걸기» 권한이 있어 /call/dial 이 바로 건다)',
    server='phone', client='mac-cli',
    request=req('GET', '/health', {'X-ClipBridge-Token': TOKEN}),
    response={'status': 200,
              'json': {'ok': True,
                       'device': '<string>',
                       'bound': '<string>',
                       'canOpenDirectly': '<bool>',
                       'canSendSms': '<bool>',
                       'canReadSms': '<bool>',
                       'canCall': '<bool>'}},
)

add('phone.media.bad',
    about='모르는 action 은 400',
    server='phone', client='mac-cli',
    request=req('POST', '/media', {'X-ClipBridge-Token': TOKEN, 'Content-Type': JSON}, body={'json': {'action': 'rewind'}}),
    response={'status': 400, 'json': {'ok': False, 'error': 'bad request'}},
)

add('phone.media.get',
    about='폰의 활성 미디어 세션(cli/phone-media). 최근에 쓴 앱이 앞. state 는 playing·paused·stopped·other. 알림 접근이 꺼져 있으면 access=false 이고 sessions 는 빈 배열',
    server='phone', client='mac-cli',
    request=req('GET', '/media', {'X-ClipBridge-Token': TOKEN}),
    response={'status': 200,
              'json': {'ok': True,
                       'access': True,
                       'sessions': [{'package': 'com.example.player',
                                     'app': '표본 플레이어',
                                     'title': '지어낸 곡',
                                     'artist': '지어낸 가수',
                                     'state': 'playing',
                                     'can_next': True,
                                     'can_previous': True},
                                    {'package': 'com.example.podcast',
                                     'app': '표본 팟캐스트',
                                     'title': '지어낸 회차',
                                     'artist': '',
                                     'state': 'paused',
                                     'can_next': False,
                                     'can_previous': False}]}},
)

add('phone.media.no-access',
    about='ClipBridge 알림 접근이 꺼져 있어 세션을 읽을 수 없다',
    server='phone', client='mac-cli',
    request=req('POST', '/media', {'X-ClipBridge-Token': TOKEN, 'Content-Type': JSON}, body={'json': {'action': 'play'}}),
    response={'status': 503, 'json': {'ok': False, 'error': 'no_access'}},
    effect={'sessions': None},
)

add('phone.media.no-session',
    about='재생 앱이 없다(또는 지정한 앱의 세션이 없다)',
    server='phone', client='mac-cli',
    request=req('POST', '/media', {'X-ClipBridge-Token': TOKEN, 'Content-Type': JSON}, body={'json': {'action': 'previous'}}),
    response={'status': 404, 'json': {'ok': False, 'error': 'no_session'}},
    effect={'sessions': []},
)

add('phone.media.post',
    about='재생/일시정지 바꾸기. package 를 빼면 재생 중인 첫 세션(없으면 첫 세션). 응답 action 은 실제로 보낸 동작(toggle → play 또는 pause)',
    server='phone', client='mac-cli',
    request=req('POST', '/media', {'X-ClipBridge-Token': TOKEN, 'Content-Type': JSON}, body={'json': {'action': 'toggle'}}),
    response={'status': 200, 'json': {'ok': True, 'package': 'com.example.player', 'action': 'pause'}},
    effect={'sessions': [{'package': 'com.example.player',
                          'app': '표본 플레이어',
                          'title': '지어낸 곡',
                          'artist': '지어낸 가수',
                          'state': 'playing',
                          'can_next': True,
                          'can_previous': True},
                         {'package': 'com.example.podcast',
                          'app': '표본 팟캐스트',
                          'title': '지어낸 회차',
                          'artist': '',
                          'state': 'paused',
                          'can_next': False,
                          'can_previous': False}],
            'sent': {'package': 'com.example.player', 'action': 'pause'}},
)

add('phone.media.post.package',
    about='앱을 지정해 다음 곡. 지정한 앱이 다음 곡을 지원하지 않으면 422 unsupported',
    server='phone', client='mac-cli',
    request=req('POST', '/media', {'X-ClipBridge-Token': TOKEN, 'Content-Type': JSON}, body={'json': {'action': 'next', 'package': 'com.example.podcast'}}),
    response={'status': 422, 'json': {'ok': False, 'error': 'unsupported'}},
    effect={'sessions': [{'package': 'com.example.player',
                          'app': '표본 플레이어',
                          'title': '지어낸 곡',
                          'artist': '지어낸 가수',
                          'state': 'playing',
                          'can_next': True,
                          'can_previous': True},
                         {'package': 'com.example.podcast',
                          'app': '표본 팟캐스트',
                          'title': '지어낸 회차',
                          'artist': '',
                          'state': 'paused',
                          'can_next': False,
                          'can_previous': False}]},
)

add('phone.notify-action.gone',
    about='폰에 그 알림이 이미 없다. 404 와 error=gone. 다른 실패: no_listener(503, 알림 접근 꺼짐), no_reply·bad_index·empty(422), failed(500)',
    server='phone', client='clipd',
    setup={'alerter_output': {'activationType': 'actionClicked',
                              'activationValue': '읽음',
                              'activationValueIndex': '0'}},
    request=req('POST', '/notify/action', {'X-ClipBridge-Token': TOKEN, 'Content-Type': JSON_UTF8}, body={'json': {'key': '0|com.example.chat|7|null|10001', 'index': 1}}),
    response={'status': 404, 'json': {'ok': False, 'error': 'gone'}},
)

add('phone.notify-action.post',
    about='맥 알림의 버튼을 눌렀다. index 는 /notify 로 받은 actions 의 index(폰 쪽 위치)',
    server='phone', client='clipd',
    setup={'alerter_output': {'activationType': 'actionClicked',
                              'activationValue': '알림 끄기',
                              'activationValueIndex': '1'}},
    request=req('POST', '/notify/action', {'X-ClipBridge-Token': TOKEN, 'Content-Type': JSON_UTF8}, body={'json': {'key': '0|com.example.chat|7|null|10001', 'index': 2}}),
    response={'status': 200, 'json': {'ok': True}},
)

add('phone.notify-dismiss.post',
    about='맥 알림의 닫기 버튼을 눌렀다. 폰 알림도 지운다(cancelNotification)',
    server='phone', client='clipd',
    setup={'alerter_output': {'activationType': 'closed', 'activationValue': '닫기'}},
    request=req('POST', '/notify/dismiss', {'X-ClipBridge-Token': TOKEN, 'Content-Type': JSON_UTF8}, body={'json': {'key': '0|com.example.chat|7|null|10001'}}),
    response={'status': 200, 'json': {'ok': True}},
)

add('phone.notify-open.locked',
    about='맥 알림 본문을 눌렀는데 폰이 잠겨 있다. contentIntent 는 보냈지만 잠금을 풀어야 보이거나 기기에 따라 열리지 않는다. clipd 는 맥에 «잠금을 풀어야 보입니다»를 띄운다',
    server='phone', client='clipd',
    setup={'alerter_output': {'activationType': 'contentsClicked'}},
    request=req('POST', '/notify/open', {'X-ClipBridge-Token': TOKEN, 'Content-Type': JSON_UTF8}, body={'json': {'key': '0|com.example.chat|7|null|10001'}}),
    response={'status': 200, 'json': {'ok': True, 'locked': True, 'direct': True}},
)

add('phone.notify-open.no-intent',
    about='눌러서 열 화면(contentIntent)이 없는 알림. 422 와 error=no_intent. 알림이 이미 없으면 404 gone',
    server='phone', client='clipd',
    setup={'alerter_output': {'activationType': 'contentsClicked'}},
    request=req('POST', '/notify/open', {'X-ClipBridge-Token': TOKEN, 'Content-Type': JSON_UTF8}, body={'json': {'key': '0|com.example.chat|7|null|10001'}}),
    response={'status': 422, 'json': {'ok': False, 'error': 'no_intent'}},
)

add('phone.notify-open.post',
    about='맥 알림 본문을 눌렀다. 폰은 그 알림의 contentIntent 를 보낸다(폰에서 알림을 누른 것과 같다). ok 는 보냈다는 뜻이고 화면이 열렸다는 보장은 아니다. locked: 폰 잠김, direct: «다른 앱 위에 표시» 허용(false 면 Android 가 막을 수 있다)',
    server='phone', client='clipd',
    setup={'alerter_output': {'activationType': 'contentsClicked'}},
    request=req('POST', '/notify/open', {'X-ClipBridge-Token': TOKEN, 'Content-Type': JSON_UTF8}, body={'json': {'key': '0|com.example.chat|7|null|10001'}}),
    response={'status': 200, 'json': {'ok': True, 'locked': False, 'direct': True}},
)

add('phone.notify-reply.post',
    about='맥 알림의 답장 칸에 쓴 글을 폰 알림의 답장(RemoteInput)으로 보낸다. clipd 가 alerter 결과를 읽고 보낸다',
    server='phone', client='clipd',
    setup={'alerter_output': {'activationType': 'replied', 'activationValue': '지어낸 답장입니다'}},
    request=req('POST', '/notify/reply', {'X-ClipBridge-Token': TOKEN, 'Content-Type': JSON_UTF8}, body={'json': {'key': '0|com.example.chat|7|null|10001', 'text': '지어낸 답장입니다'}}),
    response={'status': 200, 'json': {'ok': True}},
)

add('phone.open.post',
    about='맥에서 보낸 링크를 폰에서 연다(cli/link2phone). opened 가 false 면 알림으로 띄운 것',
    server='phone', client='mac-cli',
    request=req('POST', '/open', {'X-ClipBridge-Token': TOKEN, 'Content-Type': TEXT_UTF8}, body={'text': 'https://example.com/clipbridge-fixture?a=1&b=2'}),
    response={'status': 200, 'json': {'ok': True, 'opened': '<bool>', 'note': '<string>'}},
)

add('phone.photos.albums',
    about='폰 사진·동영상 앨범 목록(cli/phone-photos albums). 맨 앞은 전체(id all, 이름은 고른 종류에 맞춤), 그다음은 최근에 항목이 들어온 앨범 순. 같은 폴더의 사진·동영상은 한 앨범으로 센다. ?kind=photo|video 로 종류를 고를 수 있고 빼면 둘 다. id 는 MediaStore BUCKET_ID, cover 는 가장 최근 항목 id. access 는 full·partial(Android 14+ 에서 고른 것만)·none(권한 없음, albums 는 빈 배열), readable 은 지금 권한으로 읽을 수 있는 종류',
    server='phone', client='mac-cli',
    request=req('GET', '/photos/albums', {'X-ClipBridge-Token': TOKEN}),
    response={'status': 200,
              'json': {'ok': True,
                       'access': 'full',
                       'readable': ['photo', 'video'],
                       'albums': [{'id': 'all', 'name': '모든 사진·동영상', 'count': 3, 'cover': '42'},
                                  {'id': '-1739773001', 'name': 'Camera', 'count': 2, 'cover': '42'},
                                  {'id': '1028075469', 'name': 'Screenshots', 'count': 1, 'cover': '41'}]}},
)

add('phone.photos.bad',
    about='limit 은 1~200, kind 는 photo·video·all. 범위를 벗어나거나 커서·앨범·종류 형식이 틀리면 400',
    server='phone', client='mac-cli',
    request=req('GET', '/photos?album=all&limit=999', {'X-ClipBridge-Token': TOKEN}),
    response={'status': 400, 'json': {'ok': False, 'error': 'bad request'}},
)

add('phone.photos.gone',
    about='없는 항목이거나 지금 권한으로 보이지 않는 항목(«선택한 사진만»에서 빠진 것, 동영상 권한이 없을 때의 동영상)',
    server='phone', client='mac-cli',
    request=req('GET', '/photos/99', {'X-ClipBridge-Token': TOKEN}),
    response={'status': 404, 'json': {'ok': False, 'error': 'gone'}},
)

PHOTO_ITEM_42 = {'id': '42', 'kind': 'photo', 'name': '표본 사진 1.jpg', 'mime': 'image/jpeg',
                 'taken_ms': 1700000000000, 'size': 2048, 'width': 4000, 'height': 3000, 'duration_ms': None}
VIDEO_ITEM_41 = {'id': '41', 'kind': 'video', 'name': '표본 동영상 2.mp4', 'mime': 'video/mp4',
                 'taken_ms': 1699999990000, 'size': 1024, 'width': 1920, 'height': 1080, 'duration_ms': 12500}

add('phone.photos.list',
    about='앨범의 사진·동영상 한 쪽. kind 를 빼면 둘 다 섞어 최근 것부터(date_added 내림차순, 같으면 id 내림차순). limit 개를 꽉 채우면 next 에 다음 쪽 커서(«초.id»)가 온다. kind 는 photo·video, duration_ms 는 동영상 길이(사진은 null)',
    server='phone', client='mac-cli',
    request=req('GET', '/photos?album=all&limit=2', {'X-ClipBridge-Token': TOKEN}),
    response={'status': 200,
              'json': {'ok': True,
                       'access': 'full',
                       'readable': ['photo', 'video'],
                       'items': [PHOTO_ITEM_42, VIDEO_ITEM_41],
                       'next': '1699999990.41'}},
    effect={'added_sec': [1700000000, 1699999990]},
)

add('phone.photos.list.next',
    about='커서로 다음 쪽을 읽는다. 마지막 쪽이면 next 는 null',
    server='phone', client='mac-cli',
    request=req('GET', '/photos?album=all&cursor=1699999990.41&limit=2', {'X-ClipBridge-Token': TOKEN}),
    response={'status': 200,
              'json': {'ok': True,
                       'access': 'partial',
                       'readable': ['photo', 'video'],
                       'items': [{'id': '40',
                                  'kind': 'photo',
                                  'name': '표본 사진 3.jpg',
                                  'mime': 'image/jpeg',
                                  'taken_ms': 1699999980000,
                                  'size': 512,
                                  'width': 800,
                                  'height': 600,
                                  'duration_ms': None}],
                       'next': None}},
    effect={'added_sec': [1699999980]},
)

add('phone.photos.list.video',
    about='동영상만 고른다(cli/phone-photos list --kind video). kind=photo 면 사진만, all 이거나 빼면 둘 다. 원본 받기(GET /photos/<id>)와 이어 받기는 사진과 같다',
    server='phone', client='mac-cli',
    request=req('GET', '/photos?album=all&kind=video&limit=2', {'X-ClipBridge-Token': TOKEN}),
    response={'status': 200,
              'json': {'ok': True,
                       'access': 'full',
                       'readable': ['photo', 'video'],
                       'items': [VIDEO_ITEM_41],
                       'next': None}},
    effect={'added_sec': [1699999990]},
)

add('phone.photos.original',
    about='원본 받기. 본문은 파일 바이트 그대로, 이름은 X-Filename(URLEncoder, 공백은 +)으로 온다. Range: bytes=N- 를 주면 206 으로 그 자리부터 준다',
    server='phone', client='mac-cli',
    request=req('GET', '/photos/42', {'X-ClipBridge-Token': TOKEN}),
    response={'status': 200,
              'headers': {'Content-Type': 'image/jpeg',
                          'Content-Length': str(nbytes(PHOTO_TEXT)),
                          'Accept-Ranges': 'bytes',
                          'X-Filename': fn('표본 사진 1.jpg')},
              'text': PHOTO_TEXT},
    effect={'photo_file': {'name': '표본 사진 1.jpg', 'text': PHOTO_TEXT}},
)

add('phone.photos.original.range',
    about='끊긴 원본 받기를 이어 받는다. 이미 받은 바이트 수를 Range 로 보내면 206 과 Content-Range 가 온다. 파일 끝을 넘으면 416 bad range',
    server='phone', client='mac-cli',
    setup={'photo_part': {'name': '표본 사진 1.jpg', 'text': PHOTO_TEXT.encode()[:PHOTO_RANGE_FROM].decode()}},
    request=req('GET', '/photos/42', {'X-ClipBridge-Token': TOKEN, 'Range': f'bytes={PHOTO_RANGE_FROM}-'}),
    response={'status': 206,
              'headers': {'Content-Type': 'image/jpeg',
                          'Content-Length': str(nbytes(PHOTO_TEXT) - PHOTO_RANGE_FROM),
                          'Accept-Ranges': 'bytes',
                          'X-Filename': fn('표본 사진 1.jpg'),
                          'Content-Range': f'bytes {PHOTO_RANGE_FROM}-{nbytes(PHOTO_TEXT) - 1}/{nbytes(PHOTO_TEXT)}'},
              'text': PHOTO_TEXT.encode()[PHOTO_RANGE_FROM:].decode()},
    effect={'photo_file': {'name': '표본 사진 1.jpg', 'text': PHOTO_TEXT}},
)

add('phone.photos.thumb',
    about='썸네일(긴 변 256px JPEG). 본문은 JPEG 바이트다. 이 표본의 바이트는 앞뒤 표식(FFD8·FFD9)만 맞춘 지어낸 값이다',
    server='phone', client='mac-cli',
    request=req('GET', '/photos/42/thumb', {'X-ClipBridge-Token': TOKEN}),
    response={'status': 200,
              'headers': {'Content-Type': 'image/jpeg', 'Content-Length': str(len(THUMB_JPEG))},
              'base64': b64(THUMB_JPEG)},
)

add('phone.ring.bad',
    about='seconds 가 정수가 아니거나 action 을 모르면 400',
    server='phone', client='mac-cli',
    request=req('POST', '/ring', {'X-ClipBridge-Token': TOKEN, 'Content-Type': JSON}, body={'json': {'action': 'start', 'seconds': '20'}}),
    response={'status': 400, 'json': {'ok': False, 'error': 'bad request'}},
)

add('phone.ring.get',
    about='지금 울리는 중인지와 남은 초',
    server='phone', client='mac-cli',
    request=req('GET', '/ring', {'X-ClipBridge-Token': TOKEN}),
    response={'status': 200, 'json': {'ok': True, 'ringing': True, 'seconds': '<int>'}},
)

add('phone.ring.post',
    about='폰 찾기 시작(cli/phone-ring). 알람 볼륨 최대·알람음 반복·손전등 깜빡임. seconds 는 5~120 으로 맞추고 없으면 30. 이미 울리는 중이면 끝날 시각만 늦춘다. 응답 seconds 는 남은 초',
    server='phone', client='mac-cli',
    request=req('POST', '/ring', {'X-ClipBridge-Token': TOKEN, 'Content-Type': JSON}, body={'json': {'action': 'start', 'seconds': 20}}),
    response={'status': 200, 'json': {'ok': True, 'ringing': True, 'seconds': 20}},
    effect={'ring': {'start': True, 'seconds': 20}},
)

add('phone.ring.post.long',
    about='최대 시간(120초)을 넘게 달라고 하면 120초로 줄인다',
    server='phone', client='mac-cli',
    request=req('POST', '/ring', {'X-ClipBridge-Token': TOKEN, 'Content-Type': JSON}, body={'json': {'action': 'start', 'seconds': 600}}),
    response={'status': 200, 'json': {'ok': True, 'ringing': True, 'seconds': 120}},
    effect={'ring': {'start': True, 'seconds': 120}},
)

add('phone.ring.stop',
    about='벨 끄기. 알람 볼륨을 원래 값으로 되돌리고 손전등을 끈다. 울리지 않을 때 보내도 200',
    server='phone', client='mac-cli',
    request=req('POST', '/ring', {'X-ClipBridge-Token': TOKEN, 'Content-Type': JSON}, body={'json': {'action': 'stop'}}),
    response={'status': 200, 'json': {'ok': True, 'ringing': False, 'seconds': 0}},
    effect={'ring': {'start': False, 'seconds': None}},
)

add('phone.sms.get',
    about='폰 문자 읽기(cli/phone-sms). 쿼리 limit(1~500, 기본 30)·q(본문 검색)·with(상대 번호)',
    server='phone', client='mac-cli',
    request=req('GET', '/sms?limit=2&q=%ED%95%A9%EC%84%B1', {'X-ClipBridge-Token': TOKEN}),
    response={'status': 200,
              'json': {'ok': True,
                       'canRead': True,
                       'messages': [{'address': '5550100',
                                     'body': '합성 문자 1',
                                     'date': 1765000000000,
                                     'incoming': True,
                                     'read': True},
                                    {'address': '5550100',
                                     'body': '합성 문자 2',
                                     'date': 1764990000000,
                                     'incoming': False,
                                     'read': True}]}},
    effect={'sms_query': {'limit': 2, 'q': '합성', 'with': None}},
)

add('phone.sms.post',
    about='폰으로 문자 보내기(cli/phone-sms send). 본문 JSON 의 to·text',
    server='phone', client='mac-cli',
    request=req('POST', '/sms', {'X-ClipBridge-Token': TOKEN, 'Content-Type': JSON}, body={'json': {'to': '5550100', 'text': '합성 문자 내용'}}),
    response={'status': 200, 'json': {'ok': True, 'note': '<string>'}},
    effect={'sms': {'to': '5550100', 'text': '합성 문자 내용'}},
)


# 페어링 QR 의 URI(요청이 아니라 문자열 규칙). 맥 pairing.build_uri 와 폰 PairUri.encode 가 같은 결과를 내야 한다.
FIXTURES["pairing-uri"] = {
    "id": "pairing-uri",
    "about": "페어링 QR 에 담는 URI. 주소·포트·코드만 담고 토큰은 넣지 않는다. "
             "맥(pairing.build_uri)과 폰(PairUri.encode)이 글자 그대로 같은 결과를 내야 한다",
    "cases": [
        {"uri": "clipbridge://pair?v=1&host=100.101.102.103&port=8787&code=ABCD2345",
         "host": "100.101.102.103", "port": 8787, "code": "ABCD2345"},
        {"uri": "clipbridge://pair?v=1&host=my-mac.tail1234.ts.net&port=8787&code=ZZZZ9999",
         "host": "my-mac.tail1234.ts.net", "port": 8787, "code": "ZZZZ9999"},
    ],
    "invalid": [
        "clipbridge://pair?v=2&host=100.101.102.103&port=8787&code=ABCD2345",
        "clipbridge://pair?v=1&host=192.168.0.10&port=8787&code=ABCD2345",
        "clipbridge://pair?v=1&host=100.101.102.103&port=0&code=ABCD2345",
        "clipbridge://pair?v=1&host=100.101.102.103&port=8787&code=ABCD234O",
        "https://pair?v=1&host=100.101.102.103&port=8787&code=ABCD2345",
        # 예전 형식: 토큰이 QR 에 실려 있다
        "clipbridge://pair?v=1&host=100.101.102.103&port=8787&code=ABCD2345"
        "&token=xxxxxxxxxxxxxxxxxxxx_-YYYYYYYYYYYYYYYYYYYYY",
    ],
}


# ── 쓰기·비교 ───────────────────────────────────────────────────────────────

def render(obj):
    return json.dumps(obj, ensure_ascii=False, indent=2) + "\n"


def expected_files():
    """{파일 이름: 내용}"""
    return {f"{fid}.json": render(obj) for fid, obj in sorted(FIXTURES.items())}


def diff_against(out_dir):
    """어긋난 것 목록: (파일 이름, 이유). 비어 있으면 같다."""
    want = expected_files()
    have = {n for n in os.listdir(out_dir) if n.endswith(".json")} if os.path.isdir(out_dir) else set()
    problems = []
    for name, text in want.items():
        path = os.path.join(out_dir, name)
        if name not in have:
            problems.append((name, "파일이 없다"))
            continue
        with open(path, encoding="utf-8") as f:
            if f.read() != text:
                problems.append((name, "내용이 다르다"))
    for name in sorted(have - set(want)):
        problems.append((name, "스크립트에 없는 파일이다(지우거나 스크립트에 넣을 것)"))
    return problems


def write_all(out_dir):
    os.makedirs(out_dir, exist_ok=True)
    changed = 0
    for name, text in expected_files().items():
        path = os.path.join(out_dir, name)
        try:
            with open(path, encoding="utf-8") as f:
                if f.read() == text:
                    continue
        except FileNotFoundError:
            pass
        with open(path, "w", encoding="utf-8", newline="\n") as f:
            f.write(text)
        changed += 1
        print(f"썼다: {name}")
    return changed


def main():
    ap = argparse.ArgumentParser(description="protocol/fixtures 표본 만들기")
    ap.add_argument("--check", action="store_true", help="쓰지 않고 비교만 한다")
    ap.add_argument("--out", default=OUT_DIR, help="표본 폴더(기본: 이 파일 옆 fixtures/)")
    args = ap.parse_args()
    if args.check:
        problems = diff_against(args.out)
        for name, why in problems:
            print(f"{name}: {why}", file=sys.stderr)
        if problems:
            print("python3 protocol/gen_fixtures.py 로 다시 만들 것", file=sys.stderr)
            sys.exit(1)
        print(f"표본 {len(FIXTURES)}개가 스크립트와 같다")
        return
    n = write_all(args.out)
    extra = [name for name, why in diff_against(args.out)]
    print(f"표본 {len(FIXTURES)}개, 바뀐 파일 {n}개")
    if extra:
        print("스크립트에 없는 파일(손으로 지울 것): " + ", ".join(extra), file=sys.stderr)
        sys.exit(1)


if __name__ == "__main__":
    main()
