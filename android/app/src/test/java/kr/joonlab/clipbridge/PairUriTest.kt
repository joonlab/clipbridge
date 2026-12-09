package kr.joonlab.clipbridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * 페어링 URI 인코딩/디코딩. 맥 쪽(server/pairing.py)과 같은 예시 문자열로 맞춘다 —
 * server/tests/test_pairing.py 의 CrossLanguageTest 도 같은 문자열을 쓴다.
 */
class PairUriTest {
    private val host = "100.101.102.103"          // 100.64.0.0/10 안의 예시 주소
    private val token = "x".repeat(20) + "_-" + "Y".repeat(21)

    // server/pairing.py build_uri 의 출력과 같다
    private val fixtureWithToken =
        "clipbridge://pair?v=1&host=100.101.102.103&port=8787&code=ABCD2345&token=xxxxxxxxxxxxxxxxxxxx_-YYYYYYYYYYYYYYYYYYYYY"
    private val fixtureNoToken = "clipbridge://pair?v=1&host=my-mac.tail1234.ts.net&port=8787&code=ZZZZ9999"

    @Test fun encodeMatchesMacSide() {
        assertEquals(fixtureWithToken, PairUri.encode(PairInfo(host, 8787, "ABCD2345", token)))
        assertEquals(fixtureNoToken, PairUri.encode(PairInfo("my-mac.tail1234.ts.net", 8787, "ZZZZ9999", null)))
    }

    @Test fun decodeMacSideUri() {
        assertEquals(PairInfo(host, 8787, "ABCD2345", token), PairUri.parse(fixtureWithToken))
        val p = PairUri.parse(fixtureNoToken)
        assertEquals("my-mac.tail1234.ts.net", p.host)
        assertNull(p.token)
    }

    @Test fun roundTrip() {
        val info = PairInfo("100.64.0.1", 18787, "23456789", "A".repeat(43))
        assertEquals(info, PairUri.parse(PairUri.encode(info)))
    }

    @Test fun codeIsNormalized() {
        assertEquals("ABCD2345", PairUri.parse(fixtureWithToken.replace("ABCD2345", "abcd-2345")).code)
        assertEquals("ABCD2345", PairUri.manual(host, " abcd 2345 ").code)
    }

    @Test fun rejectsBadUris() {
        val bad = listOf(
            "",
            "https://pair?v=1",
            fixtureWithToken.replace("clipbridge://pair", "clipbridge://other"),
            fixtureWithToken.replace("v=1", "v=2"),
            fixtureWithToken.replace(host, "8.8.8.8"),
            fixtureWithToken.replace(host, "192.168.0.10"),
            fixtureWithToken.replace(host, "100.128.0.1"),        // 100.64/10 바로 밖
            fixtureWithToken.replace(host, "1.2.3"),
            fixtureWithToken.replace(host, "evil.com%2Fx"),
            fixtureWithToken.replace("port=8787", "port=0"),
            fixtureWithToken.replace("port=8787", "port=99999"),
            fixtureWithToken.replace("port=8787", "port=abc"),
            fixtureWithToken.replace("code=ABCD2345", "code=ABC"),
            fixtureWithToken.replace("code=ABCD2345", "code=0000OOOO"),
            fixtureWithToken.replace("token=$token", "token=short"),
            "$fixtureWithToken&host=100.64.0.1",
            fixtureWithToken.replace("&code=ABCD2345", ""),
        )
        for (u in bad) {
            try { PairUri.parse(u); fail("받으면 안 된다: $u") } catch (_: IllegalArgumentException) { }
        }
    }

    @Test fun manualInput() {
        assertEquals(PairInfo(host, 8787, "ABCD2345", null), PairUri.manual(host, "ABCD2345"))
        assertEquals(9000, PairUri.manual("$host:9000", "ABCD2345").port)
        for ((h, c) in listOf("8.8.8.8" to "ABCD2345", host to "ABCD234", "$host:x" to "ABCD2345", "" to "ABCD2345")) {
            try { PairUri.manual(h, c); fail("받으면 안 된다: $h $c") } catch (_: IllegalArgumentException) { }
        }
    }

    @Test fun hostRule() {
        assertTrue(PairUri.validHost("100.64.0.0"))
        assertTrue(PairUri.validHost("100.127.255.255"))
        assertTrue(PairUri.validHost("mac"))
        assertFalse(PairUri.validHost("100.63.255.255"))
        assertFalse(PairUri.validHost("::1"))
        assertFalse(PairUri.validHost("a/b"))
    }

    @Test fun rejectReasonsAreKnown() {
        for (e in listOf("expired", "bad_code", "bad_token", "locked", "no_pending")) {
            assertFalse(PairUri.reason(e).contains(e))     // 상태 이름이 화면에 그대로 새지 않는다
        }
    }

    @Test fun pairInfoToStringHidesSecrets() {
        val s = PairInfo(host, 8787, "ABCD2345", token).toString()
        assertFalse(s.contains("ABCD2345")); assertFalse(s.contains(token))
    }

    /** 토큰을 빌드 때 APK 에 넣던 경로가 돌아오지 않게 한다. */
    @Test fun noBuildTimeToken() {
        val gradle = File("build.gradle.kts").readText()
        val code = gradle.lines().filterNot { it.trimStart().startsWith("//") }.joinToString("\n")
        for (bad in listOf("CLIPBRIDGE_TOKEN", "clipbridge.token", "MAC_HOST")) {
            assertFalse("build.gradle.kts 에 $bad 가 남아 있다", code.contains(bad))
        }
        val src = File("src/main/java").walk().filter { it.isFile && it.extension == "kt" }
        for (f in src) assertFalse("${f.name} 이 BuildConfig 에서 토큰을 읽는다",
            f.readText().contains("BuildConfig.CLIPBRIDGE_TOKEN") || f.readText().contains("BuildConfig.MAC_HOST"))
    }
}
