package kr.joonlab.clipbridge.wire

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder

/**
 * 폰 수신 서버(ClipServerService, 포트 8788)가 받는 요청을 읽고 응답 본문을 만든다.
 * 맥(clipd 의 push_to_phone 과 cli 폴더의 스크립트)이 보내는 쪽이다.
 *
 * 형식의 기준은 protocol/PROTOCOL.md 와 protocol/fixtures/phone.*.json 이다.
 * Android 의존성이 없어서 ProtocolFixtureTest 가 같은 fixture 로 맞춘다.
 * 응답은 JSONObject 로 만들어 따옴표·줄바꿈이 든 값도 깨지지 않게 한다.
 */
object PhoneApi {
    const val PORT = 8788
    const val SMS_DEFAULT_LIMIT = 30

    // ── 요청 읽기 ─────────────────────────────────────────────────────────

    data class SmsQuery(val limit: Int, val q: String?, val with: String?)

    /** GET /sms?limit=&q=&with= 의 쿼리. limit 은 1..500, 없으면 30 */
    fun parseSmsQuery(path: String): SmsQuery {
        val qs = path.substringAfter('?', "")
        val params = qs.split("&").mapNotNull {
            val i = it.indexOf('=')
            if (i <= 0) null else it.substring(0, i) to URLDecoder.decode(it.substring(i + 1), "UTF-8")
        }.toMap()
        return SmsQuery(
            params["limit"]?.toIntOrNull()?.coerceIn(1, 500) ?: SMS_DEFAULT_LIMIT,
            params["q"], params["with"])
    }

    data class SmsSend(val to: String, val text: String)

    /** POST /sms 본문 {"to":"...","text":"..."} */
    fun parseSmsSend(body: String): SmsSend {
        val j = JSONObject(body)
        return SmsSend(j.optString("to"), j.optString("text"))
    }

    /** POST /file 의 X-Filename(URL 인코딩). 없으면 mac-file, 디코딩에 실패하면 원문 */
    fun decodeFileName(raw: String?): String {
        if (raw.isNullOrEmpty()) return "mac-file"
        return try { URLDecoder.decode(raw, "UTF-8") } catch (_: Exception) { raw }
    }

    // ── 응답 만들기 ───────────────────────────────────────────────────────

    /** 토큰이 맞을 때의 /health. 토큰이 없으면 서비스가 {"ok":true} 만 보낸다 */
    fun health(device: String, bound: String, canOpenDirectly: Boolean, canSendSms: Boolean, canReadSms: Boolean): String =
        JSONObject()
            .put("ok", true)
            .put("device", device)
            .put("bound", bound)
            .put("canOpenDirectly", canOpenDirectly)
            .put("canSendSms", canSendSms)
            .put("canReadSms", canReadSms)
            .toString()

    fun clipReply(ok: Boolean, chars: Int): String = JSONObject().put("ok", ok).put("chars", chars).toString()

    fun openReply(opened: Boolean, note: String): String =
        JSONObject().put("ok", true).put("opened", opened).put("note", note).toString()

    fun fileReply(ok: Boolean, saved: String): String = JSONObject().put("ok", ok).put("saved", saved).toString()

    fun smsSendReply(ok: Boolean, note: String): String = JSONObject().put("ok", ok).put("note", note).toString()

    /** rows 는 SmsReader.query 가 돌려준 배열 */
    fun smsList(canRead: Boolean, rows: JSONArray): String =
        JSONObject().put("ok", true).put("canRead", canRead).put("messages", rows).toString()

    fun error(message: String): String = JSONObject().put("ok", false).put("error", message).toString()
}
