package kr.joonlab.clipbridge.wire

import java.net.URI

/**
 * 공유 시트 «맥에서 열기»로 받은 글에서 열 주소를 고른다.
 *
 * 앱이 넘기는 글은 주소만 있지 않고 «제목\nhttps://…» 처럼 섞여 온다. 글 안의 첫 http·https 주소를 고르고,
 * 문장 부호로 끝나면 떼어 낸다. http·https 주소가 없으면 앱 주소(zoommtg://…, slack://…, mailto:…)를 고른다.
 * 앱 스킴을 실제로 열지는 맥 clipd 가 설정(CLIPBRIDGE_OPEN_SCHEMES)으로 정한다(check_open_url).
 * file:·javascript:·vscode: 처럼 맥에서 파일·코드를 여는 스킴(BLOCKED)은 폰에서도 고르지 않는다.
 */
object UrlPick {
    const val MAX_URL = 4096
    private val HTTP = Regex("""(?i)\bhttps?://[^\s<>"'`]+""")
    /** 앱 주소 후보: «스킴://…» 또는 «mailto:…». «시간 10:30» 같은 글을 주소로 잡지 않게 이 두 꼴만 본다 */
    private val APP = Regex("""(?i)(?<![A-Za-z0-9+.\-])(?:[a-z][a-z0-9+.\-]{0,31}://|mailto:)[^\s<>"'`]+""")
    private const val TRAILING = ".,;:!?)]}>'\"、。，"
    private val SCHEME = Regex("[a-z][a-z0-9+.\\-]{0,31}")

    /** 맥 clipd OPEN_BLOCKED 와 같은 목록(server/tests/test_transfer.py 가 두 목록을 맞춰 본다) */
    val BLOCKED: Set<String> = setOf(
        "file", "javascript", "vbscript", "data", "blob", "about", "view-source",
        "vscode", "vscode-insiders", "vscodium", "cursor", "windsurf", "idea", "jetbrains", "subl", "txmt", "mvim",
        "x-man-page", "help", "applescript", "shortcuts", "workflow", "automator", "terminal", "ssh", "telnet",
        "smb", "afp", "nfs", "ftp", "ftps", "sftp", "webdav", "dav", "vnc", "rdp",
        "raycast", "alfred", "kmtrigger", "keyboardmaestro", "hammerspoon", "btt", "x-callback-url",
        "intent", "content", "android-app", "itms-services",
    )
    val BLOCKED_PREFIXES: List<String> = listOf("x-apple", "ms-", "vscode", "jetbrains")

    fun blocked(scheme: String): Boolean {
        val s = scheme.lowercase()
        return s in BLOCKED || BLOCKED_PREFIXES.any { s.startsWith(it) }
    }

    fun pick(text: String?): String? {
        if (text.isNullOrBlank()) return null
        return first(HTTP, text, ::valid) ?: first(APP, text, ::validApp)
    }

    private fun first(re: Regex, text: String, ok: (String) -> Boolean): String? {
        for (m in re.findAll(text)) {
            var u = m.value
            // 괄호 안에 든 주소: 닫는 괄호가 여는 괄호보다 많을 때만 뗀다(위키 주소의 괄호는 남김)
            while (u.isNotEmpty() && u.last() in TRAILING) {
                if (u.last() == ')' && u.count { it == '(' } >= u.count { it == ')' }) break
                u = u.dropLast(1)
            }
            if (ok(u)) return u
        }
        return null
    }

    private fun clean(u: String) =
        u.isNotEmpty() && u.length <= MAX_URL && u.none { it.isWhitespace() || it.code < 0x20 || it.code == 0x7f }

    /** http·https 이고 호스트가 있으며 공백·제어 문자가 없는지 */
    fun valid(u: String): Boolean {
        if (!clean(u)) return false
        val uri = try { URI(u) } catch (_: Exception) { return false }
        val scheme = uri.scheme?.lowercase() ?: return false
        if (scheme != "http" && scheme != "https") return false
        return !uri.host.isNullOrEmpty() || !uri.rawAuthority.isNullOrEmpty()
    }

    /** 앱 주소: 스킴 꼴이 맞고, 막는 목록이 아니며, 스킴 뒤에 내용이 있는지. 열지 말지는 맥이 정한다 */
    fun validApp(u: String): Boolean {
        if (!clean(u)) return false
        val scheme = u.substringBefore(':', "").lowercase()
        if (!SCHEME.matches(scheme) || scheme == "http" || scheme == "https" || blocked(scheme)) return false
        return u.substringAfter(':').trimStart('/').isNotEmpty()
    }
}
