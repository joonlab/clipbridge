package kr.joonlab.clipbridge

import kr.joonlab.clipbridge.wire.UrlPick
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 공유 시트 «맥에서 열기»가 글에서 고르는 주소. 맥 clipd 의 check_open_url 과 같은 쪽으로 거른다 */
class UrlPickTest {

    @Test fun picksFirstHttpUrlFromSharedText() {
        assertEquals("https://example.com/a?b=1", UrlPick.pick("https://example.com/a?b=1"))
        assertEquals("https://example.com/post/1", UrlPick.pick("표본 글 제목\nhttps://example.com/post/1"))
        assertEquals("http://example.com/x", UrlPick.pick("보세요: http://example.com/x."))
        assertEquals("https://example.com/y", UrlPick.pick("(https://example.com/y)"))
        assertEquals("https://example.com/wiki/A_(b)", UrlPick.pick("링크 https://example.com/wiki/A_(b) 참고"))
        assertEquals("HTTPS://EXAMPLE.COM/", UrlPick.pick("HTTPS://EXAMPLE.COM/"))
        assertEquals("https://example.com/2", UrlPick.pick("ftp://example.com/1 https://example.com/2"))
        assertEquals("https://예시.한국/경로", UrlPick.pick("https://예시.한국/경로"))
    }

    @Test fun refusesOtherSchemesAndEmpty() {
        for (t in listOf(null, "", "   ", "file:///etc/hosts", "javascript:alert(1)", "intent://x#Intent;end",
                "example.com", "https://", "content://media/external/images/1", "mailto:a@example.com")) {
            assertNull(t, UrlPick.pick(t))
        }
        assertNull(UrlPick.pick("https://example.com/" + "a".repeat(UrlPick.MAX_URL)))
    }
}
