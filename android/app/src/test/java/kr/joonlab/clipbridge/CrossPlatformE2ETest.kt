package kr.joonlab.clipbridge

import kr.joonlab.clipbridge.wire.FileTransfer
import kr.joonlab.clipbridge.wire.MacApi
import kr.joonlab.clipbridge.wire.MacClient
import kr.joonlab.clipbridge.wire.UrlPick
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * 크로스플랫폼 E2E. scripts/e2e.sh 가 시험용 clipd(127.0.0.1 임의 포트, 가짜 클립보드)를 띄우고
 * 아래 환경변수를 넘겨 이 테스트만 돌린다. 환경변수가 없으면(평소 testDebugUnitTest) 건너뛴다.
 *
 *   CLIPBRIDGE_E2E_BASE      http://127.0.0.1:<포트>
 *   CLIPBRIDGE_E2E_PAIR_URI  clipbridge-pair 가 QR 로 보여 줄 URI(주소는 예시 값, 연결은 BASE 로)
 *   CLIPBRIDGE_E2E_MAC_TEXT  시작할 때 맥 클립보드에 들어 있는 글
 *   CLIPBRIDGE_E2E_TEXT      폰에서 맥으로 보낼 글
 *   CLIPBRIDGE_E2E_FILE      폰에서 맥으로 보낼 파일 경로(예전 POST /file 과 이어받기 PUT 둘 다)
 *   CLIPBRIDGE_E2E_UP_NAME   이어받기로 보낼 때 쓸 이름(맥에 이 이름으로 저장돼야 한다)
 *   CLIPBRIDGE_E2E_DOWN_ID   맥이 내보낸(transfer.py offer) 파일의 id, CLIPBRIDGE_E2E_DOWN_SIZE 그 크기
 *   CLIPBRIDGE_E2E_DOWN_PART 폰 쪽 .part 경로(받은 뒤 스크립트가 원본과 cmp)
 *   CLIPBRIDGE_E2E_PNG       폰 클립보드 이미지로 보낼 PNG 파일
 *   CLIPBRIDGE_E2E_OPEN_URL  «맥에서 열기»로 보낼 글(주소가 섞인 글)
 *
 * 맥 쪽 결과(클립보드 파일·받은 파일 바이트·알림 기록)는 스크립트가 직접 확인한다.
 * 폰 앱과 같은 코드(MacApi·MacClient·PairUri)를 쓴다.
 */
class CrossPlatformE2ETest {

    private fun env(k: String): String? = System.getenv(k)?.takeIf { it.isNotEmpty() }

    @Test fun phoneAppTalksToRealClipd() {
        val base = env("CLIPBRIDGE_E2E_BASE")
        assumeTrue("CLIPBRIDGE_E2E_BASE 가 없어 건너뛴다(scripts/e2e.sh 가 넘긴다)", base != null)
        val mac = MacClient(base!!)

        // 1) 토큰 없는 /health — 살아 있다는 것만
        val h0 = mac.send(MacApi.health(null))
        assertEquals(200, h0.status)
        assertNull("토큰 없는 /health 가 맥 이름을 준다", MacApi.parseHealth(h0.body).host)

        // 2) QR 페어링. URI 는 앱과 같은 PairUri 로 읽고(토큰 없음), 확정은 MacApi.pairPost 로.
        //    기기 토큰은 이 응답 본문으로만 받는다.
        val info = PairUri.parse(env("CLIPBRIDGE_E2E_PAIR_URI")!!)
        assertFalse("QR URI 에 토큰이 들어 있다", env("CLIPBRIDGE_E2E_PAIR_URI")!!.contains("token"))
        val pr = mac.send(MacApi.pairPost(info.code, "E2E Phone"))
        assertEquals(200, pr.status)
        val pair = MacApi.parsePair(pr.body)
        assertTrue(pair.ok); assertNotNull(pair.deviceId)
        val deviceToken = pair.token!!
        assertTrue("맥이 준 토큰이 형식에 맞지 않는다", PairUri.validToken(deviceToken))

        // 3) 기기 토큰으로 /health — 맥 이름이 온다
        val h1 = mac.send(MacApi.health(deviceToken))
        assertNotNull("기기 토큰이 통하지 않는다", MacApi.parseHealth(h1.body).host)

        // 4) 클립보드 왕복: 맥 → (GET) → 폰 → (POST) → 맥 → (GET) → 폰
        val g0 = mac.send(MacApi.clipGet(deviceToken))
        assertEquals(200, g0.status)
        assertEquals(env("CLIPBRIDGE_E2E_MAC_TEXT"), MacApi.parseClipText(g0.body).text)

        val text = env("CLIPBRIDGE_E2E_TEXT")!!
        val c = mac.send(MacApi.clipPost(deviceToken, text))
        assertEquals(c.body, 200, c.status)
        assertEquals(text.codePointCount(0, text.length), MacApi.parseClipReply(c.body).chars)

        val g1 = mac.send(MacApi.clipGet(deviceToken))
        assertEquals(text, MacApi.parseClipText(g1.body).text)

        // 5) 파일: 앱과 같은 sendStream(길이 고정 스트리밍)
        val f = File(env("CLIPBRIDGE_E2E_FILE")!!)
        val fr = f.inputStream().use {
            mac.sendStream("POST", "/file", MacApi.fileHeaders(deviceToken, f.name), it, f.length())
        }
        assertEquals(fr.body, 200, fr.status)
        val saved = MacApi.parseFileReply(fr.body)
        assertTrue(saved.ok); assertEquals(f.name, saved.saved); assertEquals(f.length(), saved.bytes)

        // 5-1) 이어받기 업로드: 512KB 조각으로 1MB 만 보내고 멈춘다(망이 끊긴 것과 같은 상태)
        val upName = env("CLIPBRIDGE_E2E_UP_NAME")!!
        val (fid, fsize) = f.inputStream().use { FileTransfer.sha256Hex(it) }
        val opener = { at: Long -> FileTransfer.skipFully(f.inputStream(), at) }
        val first = FileTransfer.upload(mac, deviceToken, fid, upName, fsize, opener,
            chunkBytes = 512 * 1024, stopAfterBytes = 1024 * 1024)
        assertFalse(first.done); assertEquals(1024L * 1024, first.offset); assertEquals(0L, first.resumedFrom)
        val head = mac.send(MacApi.filesHead(deviceToken, fid))
        assertEquals(200, head.status); assertEquals(1024L * 1024, MacApi.uploadOffset(head))
        // 다시 보내면 맥이 가진 자리부터
        val second = FileTransfer.upload(mac, deviceToken, fid, upName, fsize, opener, chunkBytes = 512 * 1024)
        assertTrue(second.done); assertEquals(1024L * 1024, second.resumedFrom); assertEquals(upName, second.saved)
        // 응답을 못 받았다고 치고 한 번 더: 맥은 다시 저장하지 않고 앞서 저장한 이름을 준다
        val third = FileTransfer.upload(mac, deviceToken, fid, "다른 이름.bin", fsize, opener)
        assertTrue(third.done); assertEquals(upName, third.saved); assertEquals(fsize, third.resumedFrom)

        // 5-2) 이어받기 다운로드(맥 → 폰): 700000 바이트만 받고 멈춘 뒤, Range 로 나머지
        val downId = env("CLIPBRIDGE_E2E_DOWN_ID")!!
        val downSize = env("CLIPBRIDGE_E2E_DOWN_SIZE")!!.toLong()
        val part = File(env("CLIPBRIDGE_E2E_DOWN_PART")!!)
        val d1 = FileTransfer.download(mac, deviceToken, downId, downSize, part, stopAfterBytes = 700_000)
        assertFalse(d1.done); assertEquals(700_000L, d1.have); assertEquals(700_000L, part.length())
        val d2 = FileTransfer.download(mac, deviceToken, downId, downSize, part)
        assertTrue(d2.done); assertEquals(700_000L, d2.resumedFrom); assertEquals(downSize, part.length())
        // 틀린 토큰이면 내주지 않는다
        val denied = mac.receive(MacApi.filesGet("z".repeat(43), downId, 0)) { _, _ -> Unit }
        assertEquals(403, (denied as MacClient.Received.Failure).response.status)

        // 5-3) 클립보드 이미지(폰 → 맥)
        val png = File(env("CLIPBRIDGE_E2E_PNG")!!).readBytes()
        assertTrue(MacApi.isPng(png))
        val ir = mac.send(MacApi.clipImagePost(deviceToken, png))
        assertEquals(ir.body, 200, ir.status)
        assertEquals(png.size.toLong(), MacApi.parseClipImage(ir.body).bytes)

        // 5-4) 맥에서 열기: 공유 글에서 주소를 골라 보낸다. http·https 가 아니면 맥이 400
        val url = UrlPick.pick(env("CLIPBRIDGE_E2E_OPEN_URL"))!!
        val op = mac.send(MacApi.openPost(deviceToken, url))
        assertEquals(op.body, 200, op.status)
        assertTrue(MacApi.parseOpen(op.body).opened)
        val bad = mac.send(MacApi.openPost(deviceToken, "file:///etc/hosts"))
        assertEquals(400, bad.status); assertEquals("only http/https", MacApi.parseOpen(bad.body).error)

        // 6) 알림
        val n = MacApi.Notice("com.example.e2e", "E2E 앱", "E2E 제목", "E2E 본문", "msg", 1765000000000L, "e2e-key",
            listOf(MacApi.NoticeAction(1, "읽음")), reply = true)
        val nr = mac.send(MacApi.notifyPost(deviceToken, n))
        assertEquals(200, nr.status)
        assertTrue(MacApi.parseNotifyReply(nr.body).shown)
        // 폰에서 지운 알림. 시험 clipd 에는 alerter 가 없어 떠 있던 맥 알림이 없다(closed=false)
        val rr = mac.send(MacApi.notifyRemovedPost(deviceToken, "e2e-key"))
        assertEquals(rr.body, 200, rr.status)
        val removed = MacApi.parseNotifyRemoved(rr.body)
        assertTrue(removed.ok); assertFalse(removed.closed)

        // 7) /watch
        val w = mac.send(MacApi.watch(deviceToken))
        assertEquals(200, w.status)
        assertTrue(MacApi.parseWatch(w.body).on)

        // 7-1) 배터리 보고: 처음 값, 15% 로 내려온 값(맥 알림 한 번), 더 내려간 값(다시 알리지 않음)
        for ((level, low) in listOf(40 to false, 15 to true, 14 to false)) {
            val br = mac.send(MacApi.batteryPost(deviceToken,
                kr.joonlab.clipbridge.extras.BatteryState(level, false, "none", 30.5)))
            assertEquals(br.body, 200, br.status)
            assertEquals("level $level", low, MacApi.parseBattery(br.body).low)
        }

        // 7-2) 통화: 수신 중(받기·거절 알림) → 통화 중(끊기) → 끝남(알림 치움, shown=false)
        val call = kr.joonlab.clipbridge.extras.CallInfo("0|com.example.dialer|1|null|7", "com.example.dialer",
            kr.joonlab.clipbridge.extras.Calls.State.RINGING, "E2E 이름", "12345",
            setOf(kr.joonlab.clipbridge.extras.Calls.Action.ANSWER, kr.joonlab.clipbridge.extras.Calls.Action.DECLINE))
        for ((c, shown) in listOf(
            call to true,
            call.copy(state = kr.joonlab.clipbridge.extras.Calls.State.ACTIVE,
                actions = setOf(kr.joonlab.clipbridge.extras.Calls.Action.HANG_UP)) to true,
            call.copy(state = kr.joonlab.clipbridge.extras.Calls.State.ENDED, actions = emptySet()) to false)) {
            val cr = mac.send(MacApi.callPost(deviceToken, c))
            assertEquals(cr.body, 200, cr.status)
            assertEquals(c.state.wire, shown, MacApi.parseCall(cr.body).shown)
        }

        // 8) 틀린 토큰은 403
        val forbidden = mac.send(MacApi.clipPost("z".repeat(43), "막혀야 함"))
        assertEquals(403, forbidden.status)
        assertEquals("forbidden", MacApi.parseError(forbidden.body))
        assertFalse(MacApi.parseClipReply(forbidden.body).ok)

        println("E2E-JVM-OK")
    }
}
