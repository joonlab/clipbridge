package kr.joonlab.clipbridge.wire

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/** 보내기 전의 HTTP 요청 한 건. 본문이 없으면 body 가 null 이다. */
class WireRequest(
    val method: String,
    val path: String,
    val headers: Map<String, String>,
    val body: ByteArray?,
)

/** 받은 응답. body 는 UTF-8 로 읽은 본문(없으면 빈 문자열). */
class WireResponse(val status: Int, val body: String)

/**
 * 폰 앱이 맥 clipd(기본 포트 8787)에 보내는 요청을 만들고, clipd 응답을 읽는다.
 *
 * 형식의 기준은 protocol/PROTOCOL.md 와 protocol/fixtures/mac.*.json 이다.
 * 이 파일은 Android 의존성이 없어서(org.json 은 JVM 테스트에서 org.json:json 으로 대신한다)
 * ProtocolFixtureTest 가 같은 fixture 를 읽어 요청 모양과 응답 해석을 맞춘다.
 * 실제 전송은 MacClient 가 한다.
 */
object MacApi {
    const val TOKEN_HEADER = "X-ClipBridge-Token"
    const val DEFAULT_PORT = 8787

    private const val TEXT = "text/plain; charset=utf-8"
    private const val JSON = "application/json; charset=utf-8"

    // ── 요청 ──────────────────────────────────────────────────────────────

    /** GET /health. 토큰이 없으면 {"ok":true} 만 온다. */
    fun health(token: String?): WireRequest = get("/health", token)

    /** GET /watch — 맥→폰 자동 보내기 상태 */
    fun watch(token: String): WireRequest = get("/watch", token)

    /** GET /clip — 지금 맥 클립보드 */
    fun clipGet(token: String): WireRequest = get("/clip", token)

    /** POST /clip — 폰 클립보드를 맥으로. 본문은 UTF-8 평문 */
    fun clipPost(token: String, text: String): WireRequest =
        WireRequest("POST", "/clip", linkedMapOf("Content-Type" to TEXT, TOKEN_HEADER to token),
            text.toByteArray(Charsets.UTF_8))

    /**
     * POST /file 의 헤더. 파일 이름은 URLEncoder 로 인코딩한다(공백은 "+").
     * 맥은 unquote_plus 로 되돌린다. 본문은 파일 바이트 그대로다.
     */
    fun fileHeaders(token: String, name: String): Map<String, String> = linkedMapOf(
        "Content-Type" to "application/octet-stream",
        "X-Filename" to URLEncoder.encode(name, "UTF-8"),
        TOKEN_HEADER to token,
    )

    fun filePost(token: String, name: String, bytes: ByteArray): WireRequest =
        WireRequest("POST", "/file", fileHeaders(token, name), bytes)

    /** 맥 알림에 보일 버튼. index 는 폰 Notification.actions 에서의 위치라 맥이 그대로 돌려준다. */
    data class NoticeAction(val index: Int, val title: String)

    /**
     * 폰 알림 한 건. when 은 알림 시각(epoch ms), key 는 StatusBarNotification.key.
     * actions 는 답장 칸이 없는 버튼(최대 3개), reply 는 답장 칸이 있는 알림인지.
     */
    data class Notice(
        val pkg: String,
        val app: String,
        val title: String,
        val text: String,
        val category: String,
        val `when`: Long,
        val key: String,
        val actions: List<NoticeAction> = emptyList(),
        val reply: Boolean = false,
    )

    fun notifyBody(n: Notice): String = JSONObject()
        .put("pkg", n.pkg)
        .put("app", n.app)
        .put("title", n.title)
        .put("text", n.text)
        .put("category", n.category)
        .put("when", n.`when`)
        .put("key", n.key)
        .put("actions", JSONArray().also { a ->
            n.actions.forEach { a.put(JSONObject().put("index", it.index).put("title", it.title)) }
        })
        .put("reply", n.reply)
        .toString()

    /** POST /notify — 폰 알림을 맥 알림센터로 */
    fun notifyPost(token: String, n: Notice): WireRequest =
        WireRequest("POST", "/notify", linkedMapOf("Content-Type" to JSON, TOKEN_HEADER to token),
            notifyBody(n).toByteArray(Charsets.UTF_8))

    /** POST /notify-removed — 폰에서 알림이 지워졌다. 맥에 떠 있는 같은 알림을 치운다 */
    fun notifyRemovedPost(token: String, key: String): WireRequest =
        WireRequest("POST", "/notify-removed", linkedMapOf("Content-Type" to JSON, TOKEN_HEADER to token),
            JSONObject().put("key", key).toString().toByteArray(Charsets.UTF_8))

    /**
     * POST /pair — 페어링 확정. QR 로 받은 기기 토큰이 있으면 헤더에 싣고,
     * 코드만 입력한 경우(token == null)에는 헤더 없이 보낸다. 그때는 맥이 응답으로 토큰을 준다.
     */
    fun pairPost(token: String?, code: String, name: String): WireRequest {
        val h = linkedMapOf("Content-Type" to JSON)
        if (token != null) h[TOKEN_HEADER] = token
        val body = JSONObject().put("code", code).put("name", name).toString()
        return WireRequest("POST", "/pair", h, body.toByteArray(Charsets.UTF_8))
    }

    private fun get(path: String, token: String?): WireRequest {
        val h = LinkedHashMap<String, String>()
        if (!token.isNullOrEmpty()) h[TOKEN_HEADER] = token
        return WireRequest("GET", path, h, null)
    }

    // ── 응답 ──────────────────────────────────────────────────────────────

    data class Health(val ok: Boolean, val host: String?)
    /** phoneReachable: 맥이 마지막으로 폰에 보냈을 때 닿았는지. 아직 보낸 적 없으면 null */
    data class Watch(val on: Boolean, val phone: String, val phoneReachable: Boolean?)
    data class ClipText(val ok: Boolean, val text: String)
    data class ClipReply(val ok: Boolean, val chars: Int)
    data class FileReply(val ok: Boolean, val saved: String, val bytes: Long)
    data class NotifyReply(val ok: Boolean, val shown: Boolean)
    /** closed: 맥에 떠 있던 알림이 있어 치웠는지 */
    data class NotifyRemovedReply(val ok: Boolean, val closed: Boolean)
    /** 성공이면 deviceId, 코드만 입력했으면 token 도 온다. 실패면 error 에 상태 이름(server/pairing.py) */
    data class PairReply(val ok: Boolean, val deviceId: String?, val token: String?, val error: String?)

    fun parseHealth(body: String): Health = obj(body).let {
        Health(it.optBoolean("ok"), it.optStringOrNull("host"))
    }

    fun parseWatch(body: String): Watch = obj(body).let {
        Watch(it.optBoolean("watch", true), it.optString("phone"),
            if (it.has("phone_reachable") && !it.isNull("phone_reachable")) it.optBoolean("phone_reachable") else null)
    }

    fun parseClipText(body: String): ClipText = obj(body).let { ClipText(it.optBoolean("ok"), it.optString("text")) }

    fun parseClipReply(body: String): ClipReply = obj(body).let { ClipReply(it.optBoolean("ok"), it.optInt("chars", -1)) }

    fun parseFileReply(body: String): FileReply = obj(body).let {
        FileReply(it.optBoolean("ok"), it.optString("saved"), it.optLong("bytes", -1))
    }

    fun parseNotifyReply(body: String): NotifyReply = obj(body).let {
        NotifyReply(it.optBoolean("ok"), it.optBoolean("shown"))
    }

    fun parseNotifyRemoved(body: String): NotifyRemovedReply = obj(body).let {
        NotifyRemovedReply(it.optBoolean("ok"), it.optBoolean("closed"))
    }

    fun parsePair(body: String): PairReply = obj(body).let {
        PairReply(it.optBoolean("ok"), it.optStringOrNull("device_id"), it.optStringOrNull("token"),
            it.optStringOrNull("error"))
    }

    /** 실패 응답 {"ok":false,"error":"..."} 의 error. 없으면 빈 문자열 */
    fun parseError(body: String): String = obj(body).optString("error")

    private fun obj(body: String): JSONObject = try { JSONObject(body) } catch (_: Exception) { JSONObject() }

    private fun JSONObject.optStringOrNull(k: String): String? =
        if (has(k) && !isNull(k)) optString(k) else null
}
