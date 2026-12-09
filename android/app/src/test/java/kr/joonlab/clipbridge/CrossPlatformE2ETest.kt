package kr.joonlab.clipbridge

import kr.joonlab.clipbridge.wire.MacApi
import kr.joonlab.clipbridge.wire.MacClient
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
 *   CLIPBRIDGE_E2E_FILE      폰에서 맥으로 보낼 파일 경로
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

        // 2) QR 페어링. URI 는 앱과 같은 PairUri 로 읽고, 확정은 MacApi.pairPost 로
        val info = PairUri.parse(env("CLIPBRIDGE_E2E_PAIR_URI")!!)
        val deviceToken = info.token!!
        val pr = mac.send(MacApi.pairPost(deviceToken, info.code, "E2E Phone"))
        assertEquals(pr.body, 200, pr.status)
        val pair = MacApi.parsePair(pr.body)
        assertTrue(pair.ok); assertNotNull(pair.deviceId); assertNull(pair.token)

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

        // 8) 틀린 토큰은 403
        val bad = mac.send(MacApi.clipPost("z".repeat(43), "막혀야 함"))
        assertEquals(403, bad.status)
        assertEquals("forbidden", MacApi.parseError(bad.body))
        assertFalse(MacApi.parseClipReply(bad.body).ok)

        println("E2E-JVM-OK")
    }
}
