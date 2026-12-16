package kr.joonlab.clipbridge

import kr.joonlab.clipbridge.core.PhoneHttpCore
import kr.joonlab.clipbridge.extras.CallInfo
import kr.joonlab.clipbridge.extras.Calls
import kr.joonlab.clipbridge.wire.MacApi
import kr.joonlab.clipbridge.wire.MacClient
import kr.joonlab.clipbridge.wire.PhoneApi
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketException
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * 맥 → 폰 E2E. 폰 수신 서버(PhoneHttpCore, 앱과 같은 코드)를 127.0.0.1 임의 포트에 띄우고, scripts/e2e.sh 가
 * 띄운 시험용 clipd 와 맥 CLI(clip2phone·file2phone)가 이 서버로 보내는 요청을 받는다. Android 동작은
 * FakePhoneBackend 가 CLIPBRIDGE_E2E_PHONE_DIR 폴더에 남기고, 스크립트가 그 파일을 확인한다.
 *
 * 스크립트와 이 테스트는 그 폴더의 파일로 순서를 맞춘다:
 *   port      (이 테스트가 씀) 폰 서버 포트
 *   mac.json  (스크립트) {"base": clipd 주소, "pair_uri": 페어링 URI, "cut": 첫 /fetch 에서 끊을 바이트}
 *   paired    (이 테스트) 페어링을 마쳤다 — 이제 clipd 가 이 폰의 기기 토큰으로 보낸다
 *   ready     (이 테스트) 알림·통화 왕복을 마쳤다 — 스크립트가 클립보드·파일을 보낸다
 *   stop      (스크립트) 다 보냈다 — 서버를 닫고 끝낸다
 *
 * 폴더 환경변수가 없으면(평소 testDebugUnitTest) 건너뛴다.
 */
class PhoneCoreE2ETest {

    private fun env(k: String): String? = System.getenv(k)?.takeIf { it.isNotEmpty() }

    private fun writeAtomic(f: File, text: String) {
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeText(text)
        assertTrue("${f.name} 를 못 썼다", tmp.renameTo(f))
    }

    /** 파일이 생길 때까지 기다린다. 폴더가 사라지면(스크립트가 정리함) 바로 실패 */
    private fun waitFile(f: File, seconds: Int): File {
        val until = System.currentTimeMillis() + seconds * 1000L
        while (!f.exists()) {
            if (!f.parentFile.exists()) fail("시험 폴더가 사라졌다 — 스크립트가 먼저 끝났다")
            if (System.currentTimeMillis() > until) fail("${f.name} 를 ${seconds}초 기다렸다")
            Thread.sleep(100)
        }
        return f
    }

    private fun waitUntil(what: String, seconds: Int = 20, ok: () -> Boolean) {
        val until = System.currentTimeMillis() + seconds * 1000L
        while (!ok()) {
            if (System.currentTimeMillis() > until) fail("$what — ${seconds}초 안에 오지 않았다")
            Thread.sleep(50)
        }
    }

    @Test fun realClipdTalksToPhoneCore() {
        val dirName = env("CLIPBRIDGE_E2E_PHONE_DIR")
        assumeTrue("CLIPBRIDGE_E2E_PHONE_DIR 가 없어 건너뛴다(scripts/e2e.sh 가 넘긴다)", dirName != null)
        val dir = File(dirName!!)
        val backend = FakePhoneBackend(journal = dir, parts = File(dir, "parts"))
        // 페어링 전에는 빈 토큰 — 모든 요청을 거절한다
        val token = AtomicReference("")
        val core = PhoneHttpCore(backend) { token.get() }

        val server = ServerSocket()
        server.bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0))
        thread(isDaemon = true, name = "phone-core-e2e") {
            try { while (true) core.accept(server.accept()) } catch (_: SocketException) {}
        }
        try {
            writeAtomic(File(dir, "port"), server.localPort.toString())

            val m = JSONObject(waitFile(File(dir, "mac.json"), 120).readText())
            val base = m.getString("base")
            backend.cutFirstFetchAt = m.optLong("cut").takeIf { it > 0 }
            val mac = MacClient(base)

            // 1) 페어링: 앱과 같은 PairUri·MacApi.pairPost. 기기 토큰은 응답 본문으로만 받는다
            val info = PairUri.parse(m.getString("pair_uri"))
            val pr = mac.send(MacApi.pairPost(info.code, "E2E Phone (mac to phone)"))
            assertEquals(pr.body, 200, pr.status)
            val deviceToken = MacApi.parsePair(pr.body).token!!
            token.set(deviceToken)
            backend.mac = base
            writeAtomic(File(dir, "paired"), "ok")

            // 2) 알림 세 건. clipd 가 (가짜) alerter 로 띄우고, alerter 결과를 폰 서버로 돌려보낸다.
            //    가짜 alerter: 답장 칸이 있으면 답장, 버튼이 있으면 첫 버튼, 둘 다 없으면 닫기
            val notices = listOf(
                MacApi.Notice("com.example.e2e", "E2E 앱", "답장 받을 알림", "본문", "msg", 1765000000000L,
                    "e2e-reply", emptyList(), reply = true)
                    to PhoneApi.NotifyCommand.Reply("e2e-reply", "E2E 답장"),
                MacApi.Notice("com.example.e2e", "E2E 앱", "버튼 알림", "본문", "msg", 1765000000001L,
                    "e2e-action", listOf(MacApi.NoticeAction(2, "보관"), MacApi.NoticeAction(5, "삭제")), reply = false)
                    to PhoneApi.NotifyCommand.Action("e2e-action", 2),
                MacApi.Notice("com.example.e2e", "E2E 앱", "닫을 알림", "본문", "msg", 1765000000002L,
                    "e2e-dismiss", emptyList(), reply = false)
                    to PhoneApi.NotifyCommand.Dismiss("e2e-dismiss"),
            )
            for ((n, expected) in notices) {
                val r = mac.send(MacApi.notifyPost(deviceToken, n))
                assertEquals(r.body, 200, r.status)
                assertTrue("clipd 가 알림을 띄우지 않았다: ${n.key}", MacApi.parseNotifyReply(r.body).shown)
                waitUntil("폰에 알림 명령 $expected") { expected in backend.notifyCommands }
            }
            assertEquals(notices.map { it.second }, backend.notifyCommands.toList())

            // 3) 통화: 수신 중 → 맥 알림 «받기» → 폰 /call/action answer, 통화 중 → «끊기» → hang_up, 끝남
            val key = "0|com.example.dialer|1|null|7"
            backend.liveCalls += key
            val ringing = CallInfo(key, "com.example.dialer", Calls.State.RINGING, "E2E 이름", "12345",
                setOf(Calls.Action.ANSWER, Calls.Action.DECLINE))
            assertEquals(200, mac.send(MacApi.callPost(deviceToken, ringing)).status)
            waitUntil("폰에 통화 받기") { (key to Calls.Action.ANSWER) in backend.callActions }
            val active = ringing.copy(state = Calls.State.ACTIVE, actions = setOf(Calls.Action.HANG_UP))
            assertEquals(200, mac.send(MacApi.callPost(deviceToken, active)).status)
            waitUntil("폰에 통화 끊기") { (key to Calls.Action.HANG_UP) in backend.callActions }
            backend.liveCalls -= key
            val ended = ringing.copy(state = Calls.State.ENDED, actions = emptySet())
            assertEquals(200, mac.send(MacApi.callPost(deviceToken, ended)).status)
            assertEquals(listOf(key to Calls.Action.ANSWER, key to Calls.Action.HANG_UP), backend.callActions.toList())

            // 3-1) 수신 중인 맥 통화 알림을 닫으면 거절이 온다(가짜 alerter 는 이 이름의 알림을 닫는다)
            val key2 = "0|com.example.dialer|1|null|8"
            backend.liveCalls += key2
            val closing = CallInfo(key2, "com.example.dialer", Calls.State.RINGING, "E2E 닫을 전화", null,
                setOf(Calls.Action.ANSWER, Calls.Action.DECLINE))
            assertEquals(200, mac.send(MacApi.callPost(deviceToken, closing)).status)
            waitUntil("폰에 통화 거절(맥 알림 닫기)") { (key2 to Calls.Action.DECLINE) in backend.callActions }
            backend.liveCalls -= key2
            assertEquals(200, mac.send(MacApi.callPost(deviceToken,
                closing.copy(state = Calls.State.ENDED, actions = emptySet()))).status)
            assertEquals(3, backend.callActions.size)

            writeAtomic(File(dir, "ready"), "ok")

            // 4) 스크립트가 clipd /push·clip2phone·file2phone·curl 로 보내고 stop 을 만든다
            waitFile(File(dir, "stop"), 600)
            assertTrue("클립보드를 하나도 받지 않았다", backend.clips.isNotEmpty())
            assertTrue("파일을 하나도 받지 않았다", backend.saved.isNotEmpty())
            assertTrue("틀린 토큰 경고가 없다(스크립트가 403 을 확인한다)", backend.warnings.any { it.startsWith("토큰 불일치") })
            println("E2E-PHONE-OK")
        } finally {
            server.close()
        }
    }
}
