package kr.joonlab.clipbridge

import kr.joonlab.clipbridge.notify.NotifyActions
import kr.joonlab.clipbridge.notify.NotifyActions.ActionInfo
import kr.joonlab.clipbridge.notify.NotifyActions.Button
import kr.joonlab.clipbridge.notify.NotifyActions.Failure
import kr.joonlab.clipbridge.notify.NotifyActions.InputInfo
import kr.joonlab.clipbridge.notify.NotifyActions.Outcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 알림 버튼 고르기와 답장 결과 붙이기 규칙(NotifyActions). 알림 내용은 모두 지어낸 값이다. */
class NotifyActionsTest {

    private val reply = ActionInfo("답장", listOf(InputInfo("key_text_reply", true)))
    private val markRead = ActionInfo("읽음", emptyList())
    private val mute = ActionInfo("알림 끄기", emptyList())
    private val smart = ActionInfo("좋아요", emptyList(), contextual = true)

    @Test fun replyActionIsNotAButton() {
        val s = NotifyActions.summarize(listOf(reply, markRead, mute))
        assertEquals(0, s.replyIndex)
        assertEquals(listOf(Button(1, "읽음"), Button(2, "알림 끄기")), s.buttons)
    }

    @Test fun buttonsKeepOriginalIndexAndSkipContextualAndBlank() {
        val s = NotifyActions.summarize(listOf(smart, ActionInfo("  ", emptyList()), markRead))
        assertNull(s.replyIndex)
        assertEquals(listOf(Button(2, "읽음")), s.buttons)
    }

    @Test fun atMostThreeButtons() {
        val many = (1..5).map { ActionInfo("버튼$it", emptyList()) }
        val s = NotifyActions.summarize(many)
        assertEquals(listOf(0, 1, 2), s.buttons.map { it.index })
    }

    @Test fun choiceOnlyInputIsNeitherReplyNorButton() {
        val choice = ActionInfo("고르기", listOf(InputInfo("choice", false)))
        val s = NotifyActions.summarize(listOf(choice, markRead))
        assertNull(s.replyIndex)
        assertEquals(listOf(Button(1, "읽음")), s.buttons)
    }

    @Test fun firstFreeFormReplyWinsAndTitleIsTrimmedAndCut() {
        val second = ActionInfo("다른 답장", listOf(InputInfo("other", true)))
        val long = ActionInfo(" " + "가".repeat(60) + " ", emptyList())
        val s = NotifyActions.summarize(listOf(long, reply, second))
        assertEquals(1, s.replyIndex)
        assertEquals(40, s.buttons.single().title.length)
    }

    @Test fun planReplyPutsTextIntoFirstFreeFormInput() {
        val mixed = ActionInfo("답장", listOf(InputInfo("choice", false), InputInfo("free", true)))
        val r = NotifyActions.planReply(listOf(markRead, mixed), "  안녕하세요  ")
        assertEquals(Outcome.Ok(NotifyActions.ReplyPlan(1, mapOf("free" to "안녕하세요"))), r)
    }

    @Test fun planReplySkipsContextualReply() {
        val smartReply = ActionInfo("추천", listOf(InputInfo("s", true)), contextual = true)
        val r = NotifyActions.planReply(listOf(smartReply, reply), "네")
        assertEquals(0 + 1, (r as Outcome.Ok).value.actionIndex)
    }

    @Test fun planReplyFailures() {
        assertEquals(Outcome.Fail(Failure.GONE), NotifyActions.planReply(null, "네"))
        assertEquals(Outcome.Fail(Failure.EMPTY), NotifyActions.planReply(listOf(reply), "   "))
        assertEquals(Outcome.Fail(Failure.NO_REPLY), NotifyActions.planReply(listOf(markRead), "네"))
    }

    @Test fun planReplyCutsLongText() {
        val r = NotifyActions.planReply(listOf(reply), "a".repeat(NotifyActions.MAX_REPLY_CHARS + 10))
        assertEquals(NotifyActions.MAX_REPLY_CHARS, (r as Outcome.Ok).value.results.getValue("key_text_reply").length)
    }

    @Test fun planActionChecksIndex() {
        val list = listOf(reply, markRead, smart)
        assertEquals(Outcome.Ok(1), NotifyActions.planAction(list, 1))
        assertEquals(Outcome.Fail(Failure.BAD_INDEX), NotifyActions.planAction(list, 0))   // 답장 칸
        assertEquals(Outcome.Fail(Failure.BAD_INDEX), NotifyActions.planAction(list, 2))   // 시스템 추천
        assertEquals(Outcome.Fail(Failure.BAD_INDEX), NotifyActions.planAction(list, 7))
        assertEquals(Outcome.Fail(Failure.BAD_INDEX), NotifyActions.planAction(list, -1))
        assertEquals(Outcome.Fail(Failure.GONE), NotifyActions.planAction(null, 1))
    }
}
