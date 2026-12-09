package kr.joonlab.clipbridge.wire

import java.net.URI

/**
 * 공유 시트 «맥에서 열기»로 받은 글에서 열 주소를 고른다.
 *
 * 앱이 넘기는 글은 주소만 있지 않고 «제목\nhttps://…» 처럼 섞여 온다. 글 안의 첫 http·https 주소를 고르고,
 * 문장 부호로 끝나면 떼어 낸다. http·https 가 아닌 스킴(file:, intent:, javascript: 등)은 고르지 않는다.
 * 맥 clipd 도 같은 규칙(check_open_url)으로 한 번 더 거른다.
 */
object UrlPick {
    const val MAX_URL = 4096
    private val CANDIDATE = Regex("""(?i)\bhttps?://[^\s<>"'`]+""")
    private const val TRAILING = ".,;:!?)]}>'\"、。，"

    fun pick(text: String?): String? {
        if (text.isNullOrBlank()) return null
        for (m in CANDIDATE.findAll(text)) {
            var u = m.value
            // 괄호 안에 든 주소: 닫는 괄호가 여는 괄호보다 많을 때만 뗀다(위키 주소의 괄호는 남김)
            while (u.isNotEmpty() && u.last() in TRAILING) {
                if (u.last() == ')' && u.count { it == '(' } >= u.count { it == ')' }) break
                u = u.dropLast(1)
            }
            if (valid(u)) return u
        }
        return null
    }

    /** http·https 이고 호스트가 있으며 공백·제어 문자가 없는지 */
    fun valid(u: String): Boolean {
        if (u.isEmpty() || u.length > MAX_URL) return false
        if (u.any { it.isWhitespace() || it.code < 0x20 || it.code == 0x7f }) return false
        val uri = try { URI(u) } catch (_: Exception) { return false }
        val scheme = uri.scheme?.lowercase() ?: return false
        if (scheme != "http" && scheme != "https") return false
        return !uri.host.isNullOrEmpty() || !uri.rawAuthority.isNullOrEmpty()
    }
}
