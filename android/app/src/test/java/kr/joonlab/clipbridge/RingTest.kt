package kr.joonlab.clipbridge

import kr.joonlab.clipbridge.extras.Ring
import kr.joonlab.clipbridge.extras.RingSession
import kr.joonlab.clipbridge.wire.PhoneApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class RingTest {
    @Test fun secondsAreClamped() {
        assertEquals(30, Ring.seconds(null))
        assertEquals(5, Ring.seconds(0))
        assertEquals(5, Ring.seconds(-10))
        assertEquals(45, Ring.seconds(45))
        assertEquals(120, Ring.seconds(Int.MAX_VALUE))
    }

    @Test fun sessionStartsOnceAndExtends() {
        val s = RingSession()
        assertEquals(0, s.remaining(0))
        assertTrue(s.start(0, 30))
        assertEquals(30, s.remaining(0))
        assertEquals("올림", 21, s.remaining(9_500))
        assertFalse("울리는 중에 다시 시작하면 소리를 새로 켜지 않는다", s.start(10_000, 30))
        assertEquals("끝날 시각은 늦춘다", 30, s.remaining(10_000))
        assertFalse("더 짧은 요청은 끝날 시각을 당기지 않는다", s.start(11_000, 5))
        assertEquals(29, s.remaining(11_000))
        assertEquals(0, s.remaining(100_000))
        assertTrue(s.stop())
        assertFalse("두 번 끄면 볼륨을 두 번 되돌리지 않는다", s.stop())
        assertEquals(0L, s.untilEndMs(0))
        assertTrue(s.start(200_000, 5))
    }

    @Test fun parseRing() {
        assertEquals(PhoneApi.RingCommand(true, 10), PhoneApi.parseRing("""{"action":"start","seconds":10}"""))
        assertEquals(PhoneApi.RingCommand(true, null), PhoneApi.parseRing("""{"action":"start"}"""))
        assertEquals(PhoneApi.RingCommand(false, null), PhoneApi.parseRing("""{"action":"stop"}"""))
        for (bad in listOf("", "x", "{}", """{"action":"loud"}""", """{"action":"start","seconds":1.5}""",
                """{"action":"start","seconds":"9"}""", """{"action":"stop","seconds":3}"""))
            assertNull(bad, PhoneApi.parseRing(bad))
    }

    /** 끝날 때 볼륨·손전등을 되돌리고, 최대 시간 타이머와 서비스 종료 때 끄는 코드가 남아 있는지 */
    @Test fun ringerRestoresAndHasTimeout() {
        val src = File("src/main/java/kr/joonlab/clipbridge/Ringer.kt").readText()
        val stop = src.substringAfter("private fun stopOnMain(").substringBefore("private fun backTorch(")
        assertTrue("볼륨 복원", "setStreamVolume(AudioManager.STREAM_ALARM, v, 0)" in stop)
        assertTrue("손전등 끄기", "setTorchMode(id, false)" in stop)
        assertTrue("타이머 취소", "removeCallbacks(timeout)" in stop)
        assertTrue("최대 시간 타이머", "postDelayed(timeout" in src)
        val svc = File("src/main/java/kr/joonlab/clipbridge/ClipServerService.kt").readText()
        val destroy = svc.substringAfter("override fun onDestroy()").substringBefore("super.onDestroy()")
        assertTrue("수신 서버가 내려가면 벨도 끈다", "Ringer.stop(" in destroy)
        val core = File("src/main/java/kr/joonlab/clipbridge/core/PhoneHttpCore.kt").readText()
        assertTrue("요청한 초는 Ring.seconds 로 맞춘다", "backend.ringStart(Ring.seconds(" in core)
        assertTrue("서비스가 벨 시작을 Ringer 로 넘기지 않는다", "Ringer.start(ctx, seconds)" in svc)
    }
}
