package kr.joonlab.clipbridge

import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

/** 페어링 정보. token 이 null 이면 코드만 직접 입력한 경우다(맥이 응답으로 토큰을 준다). */
data class PairInfo(val host: String, val port: Int, val code: String, val token: String?) {
    override fun toString() = "PairInfo(host=$host, port=$port, code=****, token=${if (token == null) "없음" else "****"})"
}

/**
 * 페어링 URI 읽기·만들기. 맥 쪽 server/pairing.py 와 같은 규칙이다(테스트가 같은 예시 문자열로 맞춘다).
 *
 *   clipbridge://pair?v=1&host=<tailnet 주소>&port=8787&code=<8자>&token=<기기 토큰>
 *
 * Android 의존성이 없어 JVM 단위 테스트로 검사한다.
 */
object PairUri {
    const val SCHEME = "clipbridge"
    const val VERSION = "1"
    /** 헷갈리는 글자(0·O·1·I)를 뺀 32자 */
    const val CODE_ALPHABET = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ"
    const val CODE_LEN = 8
    const val DEFAULT_PORT = 8787
    private val TOKEN_RE = Regex("^[A-Za-z0-9_-]{32,128}$")
    private val HOST_RE = Regex("^[A-Za-z0-9]([A-Za-z0-9.-]{0,251}[A-Za-z0-9])?$")

    fun normalizeCode(s: String) = s.replace(Regex("[\\s-]"), "").uppercase()

    fun validCode(c: String) = c.length == CODE_LEN && c.all { it in CODE_ALPHABET }

    fun validToken(t: String) = TOKEN_RE.matches(t)

    /**
     * tailnet 주소만 받는다. IPv4 는 100.64.0.0/10(Tailscale 대역), 이름은 MagicDNS 이름.
     * 앱은 평문 HTTP 로 이 주소에만 보내므로, 다른 망의 주소를 넣지 못하게 여기서 막는다.
     */
    fun validHost(h: String): Boolean {
        if (h.isEmpty() || h.contains(':')) return false
        if (h.all { it.isDigit() || it == '.' }) {
            val o = h.split(".")
            if (o.size != 4 || o.any { it.isEmpty() || it.length > 3 }) return false
            val n = o.map { it.toInt() }
            if (n.any { it > 255 }) return false
            return n[0] == 100 && n[1] in 64..127
        }
        return HOST_RE.matches(h)
    }

    fun encode(info: PairInfo): String {
        require(validHost(info.host)) { "bad host" }
        require(info.port in 1..65535) { "bad port" }
        require(validCode(info.code)) { "bad code" }
        info.token?.let { require(validToken(it)) { "bad token" } }
        fun e(s: String) = URLEncoder.encode(s, "UTF-8")
        return buildString {
            append("$SCHEME://pair?v=$VERSION&host=${e(info.host)}&port=${info.port}&code=${e(info.code)}")
            info.token?.let { append("&token=${e(it)}") }
        }
    }

    /** QR 로 읽은 URI. 잘못되면 IllegalArgumentException. */
    fun parse(uri: String): PairInfo {
        val u = try { URI(uri.trim()) } catch (e: Exception) { throw IllegalArgumentException("not a uri") }
        require(u.scheme == SCHEME && u.rawAuthority == "pair") { "not a clipbridge pairing uri" }
        val q = HashMap<String, String>()
        (u.rawQuery ?: "").split("&").filter { it.isNotEmpty() }.forEach { kv ->
            val k = URLDecoder.decode(kv.substringBefore("="), "UTF-8")
            val v = URLDecoder.decode(kv.substringAfter("=", ""), "UTF-8")
            require(q.put(k, v) == null) { "duplicate $k" }
        }
        fun one(k: String) = q[k]?.takeIf { it.isNotEmpty() } ?: throw IllegalArgumentException("missing $k")
        require(one("v") == VERSION) { "unsupported version" }
        val host = one("host")
        require(validHost(host)) { "bad host" }
        val port = one("port").let { p -> if (p.all(Char::isDigit) && p.length <= 5) p.toInt() else -1 }
        require(port in 1..65535) { "bad port" }
        val code = normalizeCode(one("code"))
        require(validCode(code)) { "bad code" }
        val token = q["token"]
        if (token != null) require(validToken(token)) { "bad token" }
        return PairInfo(host, port, code, token)
    }

    /** 직접 입력: 주소(«host» 또는 «host:port»)와 코드. 잘못되면 IllegalArgumentException. */
    fun manual(hostField: String, codeField: String): PairInfo {
        val t = hostField.trim()
        val host = t.substringBefore(":")
        val port = if (t.contains(":")) t.substringAfter(":").toIntOrNull() ?: -1 else DEFAULT_PORT
        require(validHost(host)) { "bad host" }
        require(port in 1..65535) { "bad port" }
        val code = normalizeCode(codeField)
        require(validCode(code)) { "bad code" }
        return PairInfo(host, port, code, null)
    }

    /** 맥이 돌려준 거절 사유(server/pairing.py 의 상태 이름) → 화면 문구 */
    fun reason(err: String): String = when (err) {
        "expired" -> "코드 시간이 지났어요. 맥에서 clipbridge-pair 를 다시 실행해 주세요."
        "bad_code" -> "코드가 맞지 않아요. 맥 화면의 코드를 다시 확인해 주세요."
        "bad_token" -> "QR 이 지금 맥의 페어링과 맞지 않아요. 맥에서 새 QR 을 띄워 주세요."
        "locked" -> "틀린 코드를 여러 번 넣어 이 페어링을 닫았어요. 맥에서 다시 시작해 주세요."
        "no_pending" -> "맥에서 기다리는 페어링이 없어요. 맥에서 clipbridge-pair 를 먼저 실행해 주세요."
        else -> "페어링하지 못했어요($err)."
    }
}
