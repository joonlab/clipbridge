package kr.joonlab.clipbridge

import kr.joonlab.clipbridge.notify.ReplyEcho
import kr.joonlab.clipbridge.notify.ReplyEcho.Message
import kr.joonlab.clipbridge.notify.ReplyEcho.Pending
import kr.joonlab.clipbridge.notify.ReplyEcho.Update
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 맥에서 답장한 뒤 같은 key 의 갱신 중 «내 답장 반영»만 거르고 새 메시지는 보내는지 */
class ReplyEchoTest {
    private val before = "com.example.chat|상대|지어낸 첫 메시지"
    private val p = Pending("지어낸 답장", atMs = 1_000, sentSig = before)

    @Test fun noPendingNeverFilters() {
        assertFalse(ReplyEcho.isEcho(null, 2_000, Update(before, "지어낸 첫 메시지")))
    }

    @Test fun messagingStyleLastFromSelfIsEcho() {
        val u = Update("com.example.chat|상대|지어낸 답장", "지어낸 답장", Message("지어낸 답장", fromSelf = true))
        assertTrue(ReplyEcho.isEcho(p, 2_000, u))
        // 앱이 내 글을 살짝 고쳐 보여 줘도(이모지 변환 등) 보낸 사람이 나면 반영으로 본다
        assertTrue(ReplyEcho.isEcho(p, 2_000, u.copy(lastMessage = Message("지어낸 답장 :)", fromSelf = true))))
    }

    @Test fun messagingStyleSameTextIsEcho() {
        // 보낸 사람 표시가 있어도 글이 내 답장과 같으면 반영이다(앱이 나를 이름으로 적는 경우)
        val u = Update("x", "지어낸 답장", Message("  지어낸   답장 ", fromSelf = false))
        assertTrue(ReplyEcho.isEcho(p, 2_000, u))
    }

    @Test fun newMessageFromOtherIsNotEcho() {
        // 답장 1초 뒤 상대가 새 메시지를 보냈다 — 예전에는 10초 동안 막혔다
        val u = Update("com.example.chat|상대|지어낸 새 메시지", "지어낸 새 메시지",
            Message("지어낸 새 메시지", fromSelf = false), remoteInputHistory = listOf("지어낸 답장"))
        assertFalse("마지막 메시지가 상대의 새 글이면 답장 기록이 남아 있어도 보낸다", ReplyEcho.isEcho(p, 2_000, u))
    }

    @Test fun remoteInputHistoryIsEcho() {
        // 본문은 상대의 예전 메시지 그대로, 답장 기록에만 내 글이 붙어 다시 게시
        val u = Update("com.example.chat|상대|다른 본문", "다른 본문", remoteInputHistory = listOf("지어낸 답장", "예전 답장"))
        assertTrue(ReplyEcho.isEcho(p, 2_000, u))
        assertFalse("기록의 맨 앞(최근)만 본다",
            ReplyEcho.isEcho(p, 2_000, u.copy(remoteInputHistory = listOf("예전 답장", "지어낸 답장"))))
    }

    @Test fun textEqualsOrEndsWithReplyIsEcho() {
        assertTrue(ReplyEcho.isEcho(p, 2_000, Update("a", "지어낸 답장")))
        assertTrue(ReplyEcho.isEcho(p, 2_000, Update("a", "나: 지어낸 답장")))
        assertFalse(ReplyEcho.isEcho(p, 2_000, Update("a", "지어낸 답장 말고 다른 글")))
    }

    @Test fun unchangedContentIsEcho() {
        assertTrue("내용 그대로 다시 게시", ReplyEcho.isEcho(p, 2_000, Update(before, "지어낸 첫 메시지")))
        assertFalse("맥에 보낸 적 없는 key 면 비교할 것이 없다",
            ReplyEcho.isEcho(p.copy(sentSig = null), 2_000, Update(before, "지어낸 첫 메시지")))
    }

    @Test fun plainNewTextIsNotEcho() {
        assertFalse(ReplyEcho.isEcho(p, 2_000, Update("com.example.chat|상대|지어낸 새 글", "지어낸 새 글")))
    }

    @Test fun windowLimits() {
        val echo = Update("a", "지어낸 답장")
        assertTrue(ReplyEcho.isEcho(p, 1_000 + ReplyEcho.WINDOW_MS, echo))
        assertFalse("창이 지나면 같은 글도 새 알림이다", ReplyEcho.isEcho(p, 1_001 + ReplyEcho.WINDOW_MS, echo))
        assertFalse("시계가 거꾸로면 거르지 않는다", ReplyEcho.isEcho(p, 999, echo))
        assertTrue(ReplyEcho.expired(p, 1_001 + ReplyEcho.WINDOW_MS))
        assertFalse(ReplyEcho.expired(p, 1_500))
        assertFalse("빈 답장은 기준이 될 수 없다", ReplyEcho.isEcho(p.copy(reply = "  "), 2_000, Update("a", "")))
    }

    /** NotifyMirror 가 key 전체를 막는 예전 방식(quietUntil)을 버리고 ReplyEcho 로 거르는지 */
    @Test fun notifyMirrorUsesReplyEcho() {
        val src = File("src/main/java/kr/joonlab/clipbridge/NotifyMirror.kt").readText()
        assertFalse("key 전체를 막는 quietUntil 이 남아 있다", "quietUntil" in src)
        assertFalse("QUIET_AFTER_COMMAND_MS" in src)
        assertTrue("ReplyEcho.isEcho(" in src)
        val action = src.substringAfter("is PhoneApi.NotifyCommand.Action ->").substringBefore("is PhoneApi.NotifyCommand.Dismiss")
        assertFalse("버튼을 누른 뒤에는 거르지 않는다(새 메시지가 막힌다)", "remember" in action)
    }
}
