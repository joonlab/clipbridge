package kr.joonlab.clipbridge.notify

/**
 * 알림 버튼과 답장 칸을 다루는 규칙. Android 의존성이 없어서 JVM 테스트(NotifyActionsTest)로 검사한다.
 *
 * NotifyMirror 가 Notification.Action 을 아래 ActionInfo 로 옮겨 담고, 여기서 고른 결과로
 * 실제 PendingIntent 를 보낸다. Android API 를 부르는 곳(RemoteInput.addResultsToIntent,
 * actionIntent.send)은 NotifyMirror 에만 있다.
 *
 * 답장 처리 구조는 Unison(MIT)의 NotificationBridge·NotificationReader 를 참고했다(NOTICE).
 */
object NotifyActions {
    /** 맥으로 보내는 버튼 수 상한. 맥 알림(alerter)이 버튼을 많이 보여 주지 못한다. */
    const val MAX_BUTTONS = 3
    /** 맥에서 온 답장 글자 수 상한(UTF-16 단위). 넘으면 자른다. */
    const val MAX_REPLY_CHARS = 2000

    /** RemoteInput 한 칸. allowFreeForm 이 false 면 선택지만 받는 칸이다. */
    data class InputInfo(val resultKey: String, val allowFreeForm: Boolean)

    /** Notification.Action 한 개. contextual 은 시스템이 만든 추천 답장·추천 동작이다. */
    data class ActionInfo(val title: String, val inputs: List<InputInfo>, val contextual: Boolean = false)

    /** 맥에 보여 줄 버튼. index 는 Notification.actions 배열에서의 위치다. */
    data class Button(val index: Int, val title: String)

    /** buttons: 맥에 보일 버튼(최대 3개), replyIndex: 답장에 쓸 action 의 위치(없으면 null) */
    data class Summary(val buttons: List<Button>, val replyIndex: Int?)

    /** 자유 입력 칸이 있는 action 이면 답장용이다. */
    fun isReply(a: ActionInfo): Boolean = a.inputs.any { it.allowFreeForm }

    /**
     * 맥에 보낼 버튼과 답장 가능 여부를 고른다.
     * - 답장 칸이 있는 action 은 버튼이 아니라 답장(replyIndex)으로 보낸다. 여러 개면 첫 번째.
     * - 시스템 추천(contextual)과 제목이 빈 action, 선택지만 받는 입력 칸이 있는 action 은 뺀다.
     * - 버튼 제목은 앞뒤 공백을 지우고 40자로 자른다.
     */
    fun summarize(actions: List<ActionInfo>): Summary {
        var reply: Int? = null
        val buttons = ArrayList<Button>()
        actions.forEachIndexed { i, a ->
            if (a.contextual) return@forEachIndexed
            if (isReply(a)) {
                if (reply == null) reply = i
                return@forEachIndexed
            }
            if (a.inputs.isNotEmpty()) return@forEachIndexed
            val t = a.title.trim()
            if (t.isEmpty() || buttons.size >= MAX_BUTTONS) return@forEachIndexed
            buttons += Button(i, t.take(40))
        }
        return Summary(buttons, reply)
    }

    /** 명령을 처리할 수 없을 때의 이유. 폰 수신 서버 응답의 error 값과 같다. */
    enum class Failure(val code: String) {
        GONE("gone"),            // 알림이 이미 없다
        NO_REPLY("no_reply"),    // 답장 칸이 없는 알림
        BAD_INDEX("bad_index"),  // 그 위치에 누를 수 있는 버튼이 없다
        EMPTY("empty"),          // 빈 답장
        NO_INTENT("no_intent"),  // 눌러서 열 화면(contentIntent)이 없는 알림
    }

    /** 답장 처리 결과: 보낼 action 위치와 RemoteInput 결과(resultKey → 글) */
    data class ReplyPlan(val actionIndex: Int, val results: Map<String, String>)

    sealed class Outcome<out T> {
        data class Ok<T>(val value: T) : Outcome<T>()
        data class Fail(val why: Failure) : Outcome<Nothing>()
    }

    /**
     * 답장 글을 어느 action 의 어느 칸에 넣을지 정한다.
     * 첫 번째 자유 입력 칸에만 글을 넣는다. 같은 action 의 다른 칸(선택지 칸)은 비워 둔다.
     * 앞뒤 공백을 지운 뒤 비어 있으면 EMPTY, 길면 MAX_REPLY_CHARS 로 자른다.
     */
    fun planReply(actions: List<ActionInfo>?, text: String): Outcome<ReplyPlan> {
        if (actions == null) return Outcome.Fail(Failure.GONE)
        val body = text.trim()
        if (body.isEmpty()) return Outcome.Fail(Failure.EMPTY)
        val idx = actions.indexOfFirst { !it.contextual && isReply(it) }
        if (idx < 0) return Outcome.Fail(Failure.NO_REPLY)
        val input = actions[idx].inputs.first { it.allowFreeForm }
        return Outcome.Ok(ReplyPlan(idx, mapOf(input.resultKey to body.take(MAX_REPLY_CHARS))))
    }

    /**
     * 알림 본문 누르기(맥 알림 본문을 눌렀다). exists 는 폰에 그 알림이 아직 있는지,
     * hasContentIntent 는 알림에 눌러서 열 화면이 있는지. 보낼 수 있으면 null.
     */
    fun planOpen(exists: Boolean, hasContentIntent: Boolean): Failure? = when {
        !exists -> Failure.GONE
        !hasContentIntent -> Failure.NO_INTENT
        else -> null
    }

    /**
     * 버튼 누르기. index 는 맥에 보낸 Button.index 다.
     * 답장 칸이 있는 action, 시스템 추천 action 은 버튼으로 누를 수 없다(BAD_INDEX).
     */
    fun planAction(actions: List<ActionInfo>?, index: Int): Outcome<Int> {
        if (actions == null) return Outcome.Fail(Failure.GONE)
        val a = actions.getOrNull(index) ?: return Outcome.Fail(Failure.BAD_INDEX)
        if (a.contextual || a.inputs.isNotEmpty()) return Outcome.Fail(Failure.BAD_INDEX)
        return Outcome.Ok(index)
    }
}
