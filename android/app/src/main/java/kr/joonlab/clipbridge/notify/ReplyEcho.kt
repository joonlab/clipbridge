package kr.joonlab.clipbridge.notify

/**
 * 맥에서 답장한 직후, 메신저가 «내 답장이 들어간» 모양으로 같은 알림(key)을 다시 게시하는 것을 거른다.
 * Android 의존성이 없어서 JVM 테스트(ReplyEchoTest)로 검사한다. NotifyMirror 가 알림 내용을 아래 Update 로
 * 옮겨 담아 묻는다.
 *
 * 예전에는 답장 뒤 10초 동안 그 key 를 통째로 막아서, 그 사이 상대가 보낸 새 메시지도 맥에 뜨지 않았다.
 * 이제는 갱신 내용을 보고 «내 답장이 반영된 것»만 거른다. 새 메시지는 바로 맥으로 간다.
 *
 * 내 답장이 반영된 갱신으로 보는 경우(답장 뒤 WINDOW_MS 안에서만):
 *  1. MessagingStyle 의 마지막 메시지가 나(보낸 사람 없음)이거나, 그 글이 내 답장과 같다.
 *     마지막 메시지가 다른 사람이 보낸 다른 글이면 새 메시지다(아래 2~4 를 보지 않는다).
 *  2. 답장 기록(EXTRA_REMOTE_INPUT_HISTORY)의 맨 앞이 내 답장이다(본문은 상대의 예전 메시지 그대로인 경우).
 *  3. 본문이 내 답장이거나 내 답장으로 끝난다(예: "나: 답장").
 *  4. 제목·본문이 답장 전에 맥으로 보낸 것과 그대로다(앱이 같은 알림을 다시 게시했을 뿐).
 */
object ReplyEcho {
    /** 답장 뒤 이 시간 안의 갱신만 본다. 이보다 늦은 갱신은 새 알림으로 다룬다 */
    const val WINDOW_MS = 30_000L

    /** MessagingStyle 메시지 하나. fromSelf 는 보낸 사람이 없음(=나) */
    data class Message(val text: String, val fromSelf: Boolean)

    /**
     * 갱신된 알림의 내용.
     * sig 는 NotifyMirror 가 쓰는 "패키지|제목|본문" 문자열, lastMessage 는 MessagingStyle 의 마지막 메시지(없으면 null),
     * remoteInputHistory 는 EXTRA_REMOTE_INPUT_HISTORY(최근 것이 앞).
     */
    data class Update(
        val sig: String,
        val text: String,
        val lastMessage: Message? = null,
        val remoteInputHistory: List<String> = emptyList(),
    )

    /** 맥에서 보낸 답장. sentSig 는 답장할 때 그 key 로 맥에 마지막으로 보낸 내용(없으면 null) */
    data class Pending(val reply: String, val atMs: Long, val sentSig: String?)

    private fun norm(s: String) = s.trim().replace(Regex("\\s+"), " ")

    /** 내 답장이 반영된 갱신이라 맥으로 보내지 않을 것이면 true */
    fun isEcho(pending: Pending?, nowMs: Long, u: Update): Boolean {
        if (pending == null) return false
        if (nowMs - pending.atMs !in 0..WINDOW_MS) return false
        val reply = norm(pending.reply)
        if (reply.isEmpty()) return false
        u.lastMessage?.let { last -> return last.fromSelf || norm(last.text) == reply }
        if (u.remoteInputHistory.firstOrNull()?.let { norm(it) } == reply) return true
        val text = norm(u.text)
        if (text == reply || text.endsWith(reply)) return true
        return pending.sentSig != null && u.sig == pending.sentSig
    }

    /** 답장 기록이 기한을 넘겼는지(지울 때). WINDOW_MS 가 지나면 true */
    fun expired(pending: Pending, nowMs: Long): Boolean = nowMs - pending.atMs !in 0..WINDOW_MS
}
