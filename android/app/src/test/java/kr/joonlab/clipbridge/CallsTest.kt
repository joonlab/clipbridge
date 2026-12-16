package kr.joonlab.clipbridge

import kr.joonlab.clipbridge.extras.CallInfo
import kr.joonlab.clipbridge.extras.Calls
import kr.joonlab.clipbridge.extras.Calls.Action
import kr.joonlab.clipbridge.extras.Calls.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 통화 규칙(extras/Calls.kt). 특히 다이얼러 버튼 이름 → 동작(labelKind).
 * 삼성 다이얼러의 실제 버튼 이름은 실기에서 확인하지 않았다. 여기 목록은 알려진 이름과 «잘못 잡으면 안 되는 이름»을 고정한다.
 */
class CallsTest {

    @Test fun labelsKnownToMatch() {
        val answer = listOf("응답", "받기", "전화 받기", "수락", "Answer", "ANSWER", "Accept", "Pick up", " 응답 ")
        val decline = listOf("거절", "거부", "전화 거절", "Decline", "Reject")
        val hangUp = listOf("종료", "통화 종료", "끊기", "전화 끊기", "Hang up", "Hang Up", "End call", "End")
        answer.forEach { assertEquals(it, Action.ANSWER, Calls.labelKind(it)) }
        decline.forEach { assertEquals(it, Action.DECLINE, Calls.labelKind(it)) }
        hangUp.forEach { assertEquals(it, Action.HANG_UP, Calls.labelKind(it)) }
    }

    @Test fun labelsThatMustNotMatch() {
        // 메시지로 거절·스피커·음소거·키패드·보류 같은 버튼을 받기·거절·끊기로 잘못 누르면 안 된다
        val other = listOf("메시지로 거절", "거절 메시지 보내기", "Reply with message", "스피커", "Speaker", "음소거", "Mute",
            "키패드", "Keypad", "보류", "Hold", "통화", "통화 중", "Bluetooth", "", null, "답장", "Reply")
        other.forEach { assertNull("$it", Calls.labelKind(it)) }
    }

    @Test fun legacyStateFromButtons() {
        assertEquals(State.RINGING, Calls.legacyState(ongoing = true, labels = listOf("응답", "거절")))
        assertEquals(State.RINGING, Calls.legacyState(ongoing = false, labels = listOf("Decline", "Answer")))
        assertEquals(State.ACTIVE, Calls.legacyState(ongoing = true, labels = listOf("스피커", "통화 종료")))
        assertNull("상주가 아니면 끊기만 있어도 통화 중으로 보지 않는다", Calls.legacyState(false, listOf("종료")))
        assertNull(Calls.legacyState(true, listOf("스피커", "음소거")))
        assertEquals(State.RINGING, Calls.stateOfCallType(Calls.CALL_TYPE_INCOMING))
        assertEquals(State.RINGING, Calls.stateOfCallType(Calls.CALL_TYPE_SCREENING))
        assertEquals(State.ACTIVE, Calls.stateOfCallType(Calls.CALL_TYPE_ONGOING))
        assertNull(Calls.stateOfCallType(0))
    }

    @Test fun offeredActionsFollowState() {
        val all = Action.values().toSet()
        assertEquals(listOf(Action.ANSWER, Action.DECLINE), Calls.offered(State.RINGING, all))
        assertEquals(listOf(Action.HANG_UP), Calls.offered(State.ACTIVE, all))
        assertEquals(listOf(Action.DECLINE), Calls.offered(State.RINGING, setOf(Action.DECLINE, Action.HANG_UP)))
        assertTrue(Calls.offered(State.ENDED, all).isEmpty())
    }

    @Test fun numbers() {
        assertEquals("12345", Calls.numberFromUri("tel:12345"))
        assertEquals("+1 555", Calls.numberFromUri("tel:%2B1%20555"))
        assertNull(Calls.numberFromUri("mailto:a@example.com"))
        assertNull(Calls.numberFromUri(null))
        assertEquals("0212345678", Calls.dialNumber("02-1234-5678"))
        assertEquals("+821012345678", Calls.dialNumber("+82 (10) 1234.5678"))
        assertEquals("*123#", Calls.dialNumber("*123#"))
        assertEquals("12345,9", Calls.dialNumber("12345,9"))
        for (bad in listOf(null, "", "1", "call me", "12+34", "++12", "1".repeat(21), "12a3", "tel:123", "12345;rm"))
            assertNull("받으면 안 되는 번호: $bad", Calls.dialNumber(bad))
    }

    @Test fun trackerSendsOnlyChanges() {
        val t = Calls.Tracker()
        val ring = CallInfo("k", "com.example.dialer", State.RINGING, "이름", "123", setOf(Action.ANSWER, Action.DECLINE))
        assertEquals(ring, t.posted(ring))
        assertNull("같은 상태로 다시 게시되면 보내지 않는다", t.posted(ring.copy()))
        val active = ring.copy(state = State.ACTIVE, actions = setOf(Action.HANG_UP))
        assertEquals(active, t.posted(active))
        assertEquals(active.copy(state = State.ENDED, actions = emptySet()), t.removed("k"))
        assertNull("한 번만 끝난다", t.removed("k"))
        assertNull("모르는 알림", t.removed("x"))
        t.posted(ring); t.posted(ring.copy(key = "k2"))
        assertEquals(listOf("k"), t.sync(setOf("k2")).map { it.key })
        assertEquals(listOf("k2"), t.current().map { it.key })
    }

    @Test fun phonePermissionsInManifest() {
        // 받기·거절은 알림 PendingIntent 라 권한이 없다. 전화 권한은 바로 걸기용 CALL_PHONE 하나만 받는다
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("android.permission.CALL_PHONE"))
        for (p in listOf("ANSWER_PHONE_CALLS", "READ_PHONE_STATE", "READ_CALL_LOG", "MANAGE_OWN_CALLS", "PROCESS_OUTGOING_CALLS"))
            assertFalse("매니페스트에 $p 가 있으면 안 된다", manifest.contains("android.permission.$p"))
        // CALL_PHONE 때문에 전화 없는 기기에서 설치가 막히지 않게
        assertTrue(Regex("""android\.hardware\.telephony"\s+android:required="false"""").containsMatchIn(manifest))
        val src = File("src/main/java/kr/joonlab/clipbridge/CallWatch.kt").readText()
        assertTrue("권한이 있으면 바로 건다", Regex("""Intent\.ACTION_CALL\b""").containsMatchIn(src))
        assertTrue("권한이 없으면 다이얼러로 폴백한다", src.contains("Intent.ACTION_DIAL"))
        assertTrue("걸기 전에 권한을 확인한다", src.contains("Manifest.permission.CALL_PHONE"))
    }

    @Test fun dialModeFallsBackWithoutPermission() {
        assertEquals(Calls.DialMode.CALL, Calls.dialMode(canCall = true))
        assertEquals(Calls.DialMode.DIAL, Calls.dialMode(canCall = false))
        assertEquals(listOf("call", "dial"), Calls.DialMode.values().map { it.wire })
        assertEquals(Calls.DialMode.DIAL, Calls.DialMode.of("dial"))
        assertNull(Calls.DialMode.of("auto"))
    }
}
