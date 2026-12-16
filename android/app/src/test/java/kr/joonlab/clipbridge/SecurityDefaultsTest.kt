package kr.joonlab.clipbridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

/**
 * 보안 기본값 회귀 테스트. 소스와 매니페스트를 읽어 다시 들어오면 안 되는 패턴을 찾는다.
 *
 * - 수신 서버가 Tailscale 주소를 못 찾았을 때 0.0.0.0(모든 인터페이스)으로 여는 폴백
 * - 토큰을 URL 쿼리(?token=)로 주고받는 코드
 * - 권한 보호도 이유도 없이 다른 앱에 열린(exported) 컴포넌트
 * - 토큰 없는 /health 가 기기 상세를 돌려주는 것
 *
 * Gradle 단위 테스트의 작업 폴더는 android/app 이다.
 */
class SecurityDefaultsTest {

    private val ns = "http://schemas.android.com/apk/res/android"
    private val srcDir = File("src/main/java/kr/joonlab/clipbridge")
    private val manifest = File("src/main/AndroidManifest.xml")

    /** 다른 앱에 열어 둘 이유가 있는 컴포넌트. 새로 열려면 여기와 README 보안 절에 이유를 적는다. */
    private val exportedAllowlist = mapOf(
        ".MainActivity" to "실행 아이콘(LAUNCHER)",
        ".ShareActivity" to "공유 시트·텍스트 선택 메뉴에서 받는다",
        ".OpenOnMac" to "공유 시트 «맥에서 열기»(ShareActivity 의 별칭, http·https 만 연다)",
        ".BootReceiver" to "부팅·앱 교체 방송을 받아 서비스를 띄우기만 한다",
    )

    // ── 0.0.0.0 바인딩 폴백 ───────────────────────────────────────────────

    @Test fun bindAddressPicksOnlyTailscaleRange() {
        assertTrue(BindAddress.isTailscaleV4("100.64.0.1"))
        assertTrue(BindAddress.isTailscaleV4("100.127.255.254"))
        assertFalse(BindAddress.isTailscaleV4("100.63.0.1"))
        assertFalse(BindAddress.isTailscaleV4("100.128.0.1"))
        assertFalse(BindAddress.isTailscaleV4("192.168.0.10"))
        assertFalse(BindAddress.isTailscaleV4("0.0.0.0"))
        assertFalse(BindAddress.isTailscaleV4("100.100.1"))
        assertFalse(BindAddress.isTailscaleV4("100.100.1.300"))
        assertFalse(BindAddress.isTailscaleV4("fd7a:115c:a1e0::1"))

        assertNull(BindAddress.pick(emptyList()))
        assertNull(BindAddress.pick(listOf("127.0.0.1", "192.168.0.10", "fe80::1%wlan0")))
        assertEquals("100.101.1.2", BindAddress.pick(listOf("192.168.0.10", "100.101.1.2")))
    }

    @Test fun noWildcardBindAnywhere() {
        for ((name, code) in mainSources()) {
            assertFalse("$name: 0.0.0.0 이 코드에 있다", code.contains("0.0.0.0"))
            // 주소 없이 포트만 주면 모든 인터페이스에 바인딩된다
            assertFalse("$name: InetSocketAddress(포트만) 바인딩",
                Regex("""InetSocketAddress\(\s*[A-Za-z_0-9.]+\s*\)""").containsMatchIn(code))
            assertFalse("$name: ServerSocket(포트) 는 모든 인터페이스에 연다",
                Regex("""ServerSocket\(\s*[A-Za-z_0-9.]+""").containsMatchIn(code))
            assertFalse("$name: anyLocalAddress 바인딩", code.contains("anyLocalAddress"))
        }
    }

    @Test fun serverWaitsInsteadOfFallingBack() {
        val code = code("ClipServerService.kt")
        assertTrue("서버가 BindAddress 로 주소를 고르지 않는다", code.contains("BindAddress.pick("))
        val serve = code.substringAfter("private fun serve()").substringBefore("private fun waitForNetwork")
        // 주소가 없으면 기다렸다가 다시 본다(continue). 바인딩은 주소를 넣어서만 한다.
        assertTrue("주소가 없을 때 기다리는 분기가 없다",
            Regex("""if \(addr == null\) \{[\s\S]*?waitForNetwork\(\w+\)\s*continue""").containsMatchIn(serve))
        assertTrue("주소를 넣은 bind 가 없다", serve.contains("s.bind(InetSocketAddress(addr, PORT))"))
    }

    @Test fun phoneHttpCoreHasNoAndroidDependency() {
        // JVM 에서 진짜 clipd 와 주고받는 E2E(PhoneCoreE2ETest)가 이 두 파일을 그대로 쓴다
        for (name in listOf("core/PhoneHttpCore.kt", "core/PhoneBackend.kt")) {
            val c = code(name)
            assertFalse("$name: android.* 를 import 한다", Regex("""^import android""", RegexOption.MULTILINE).containsMatchIn(c))
        }
        val svc = code("ClipServerService.kt")
        assertTrue("서비스가 PhoneHttpCore 로 요청을 처리하지 않는다", svc.contains("PhoneHttpCore("))
        assertFalse("서비스에 요청 처리 코드가 남아 있다", svc.contains("x-clipbridge-token"))
    }

    // ── 쿼리 토큰 ─────────────────────────────────────────────────────────

    @Test fun noTokenInQueryString() {
        for ((name, code) in mainSources()) {
            // PairUri.kt 는 예외: clipbridge://pair?…&token= 은 QR 안에만 있는 값이고 HTTP 요청 주소가 아니다.
            // (PairClient 는 그 토큰을 헤더로 보낸다 — 아래 pairClientSendsTokenInHeader)
            if (name != "PairUri.kt") assertFalse("$name: 토큰을 URL 쿼리에 싣는다",
                Regex("""[?&]token=""", RegexOption.IGNORE_CASE).containsMatchIn(code))
            assertFalse("$name: 쿼리에서 토큰을 읽는다",
                Regex("""params\[\s*"token"\s*]""").containsMatchIn(code))
        }
        // 수신 서버의 HTTP 처리는 core/PhoneHttpCore.kt 에 있다(ClipServerService 는 소켓만 연다)
        val server = code("core/PhoneHttpCore.kt")
        assertTrue("수신 서버가 토큰을 헤더에서 읽지 않는다", server.contains("""headers["x-clipbridge-token"]"""))
        assertTrue("토큰 비교가 상수 시간 비교가 아니다", server.contains("MessageDigest.isEqual("))
    }

    @Test fun pairClientGetsTokenOnlyFromReply() {
        // 요청 모양은 wire/MacApi.pairPost 가 만든다(protocol/fixtures/mac.pair.*.json 과 맞춘다)
        val c = code("PairClient.kt")
        assertTrue("PairClient 가 MacApi.pairPost 로 요청을 만들지 않는다", c.contains("MacApi.pairPost(info.code"))
        assertTrue("PairClient 가 토큰을 맥 응답에서 받지 않는다", c.contains("val token = j.token"))
        val api = code("wire/MacApi.kt")
        val pair = api.substringAfter("fun pairPost(").substringBefore("private fun get(")
        assertFalse("페어링 요청에 토큰 헤더가 붙는다(토큰은 QR 에 없다)", pair.contains("TOKEN_HEADER"))
        val uri = code("PairUri.kt")
        assertFalse("PairUri 가 토큰을 URI 에 싣는다", uri.contains("&token="))
        for ((name, src) in listOf("PairClient.kt" to c, "wire/MacApi.kt" to api)) {
            assertFalse("$name: 페어링 요청 주소에 쿼리가 붙는다", Regex("""/pair\?""").containsMatchIn(src))
        }
    }

    // ── /health ──────────────────────────────────────────────────────────

    @Test fun healthWithoutTokenIsMinimal() {
        val code = code("core/PhoneHttpCore.kt")
        val health = code.substringAfter("""path == "/health"""").substringBefore("\n            return\n        }")
        val denyAt = health.indexOf("if (!authorized)")
        assertTrue("/health 에 토큰 확인 분기가 없다", denyAt >= 0)
        val unauth = health.substring(denyAt).substringBefore("return")
        assertTrue("토큰 없는 /health 응답이 {\"ok\":true} 가 아니다", unauth.contains("\"\"\"{\"ok\":true}\"\"\""))
        for (secret in listOf("deviceModel", "boundTo", "canSendSms", "canReadSms", "canOpenDirectly")) {
            assertFalse("토큰 없는 /health 가 $secret 를 준다", unauth.contains(secret))
            assertTrue("$secret 가 토큰 확인보다 먼저 나온다", health.indexOf(secret) > denyAt)
        }
    }

    // ── exported 컴포넌트 ─────────────────────────────────────────────────

    @Test fun exportedComponentsAreProtectedOrJustified() {
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(manifest)
        val app = doc.getElementsByTagName("application").item(0) as Element
        val problems = mutableListOf<String>()
        for (tag in listOf("activity", "activity-alias", "service", "receiver", "provider")) {
            val nodes = app.getElementsByTagName(tag)
            for (i in 0 until nodes.length) {
                val e = nodes.item(i) as Element
                val name = e.getAttributeNS(ns, "name")
                val exported = e.getAttributeNS(ns, "exported")
                val hasFilter = e.getElementsByTagName("intent-filter").length > 0
                if (hasFilter && exported.isEmpty()) problems += "$name: intent-filter 가 있는데 exported 를 적지 않았다"
                if (exported != "true") continue
                val permission = e.getAttributeNS(ns, "permission")
                if (permission.isEmpty() && name !in exportedAllowlist) {
                    problems += "$name: 권한 보호 없이 exported=true (허용 목록에도 없음)"
                }
            }
        }
        assertTrue(problems.joinToString("\n"), problems.isEmpty())
    }

    @Test fun clipReceiverIsNotExported() {
        val text = manifest.readText()
        val block = text.substringAfter("android:name=\".ClipReceiver\"").substringBefore(">")
        assertTrue("ClipReceiver 가 exported=false 가 아니다", block.contains("android:exported=\"false\""))
    }

    // ── 도우미 ────────────────────────────────────────────────────────────

    private fun mainSources(): List<Pair<String, String>> {
        val files = srcDir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        assertTrue("소스를 못 찾았다: ${srcDir.absolutePath}", files.size > 5)
        return files.map { it.relativeTo(srcDir).path to stripComments(it.readText()) }
    }

    private fun code(name: String) = stripComments(File(srcDir, name).readText())

    /** 주석을 지운 코드. 문자열 안의 // (예: "http://") 은 지우지 않는다. */
    private fun stripComments(src: String): String {
        val out = StringBuilder()
        var i = 0
        var inStr = false
        var raw = false
        while (i < src.length) {
            val c = src[i]
            if (inStr) {
                out.append(c)
                if (raw && src.startsWith("\"\"\"", i)) { out.append("\"\""); i += 3; inStr = false; continue }
                if (!raw && c == '\\' && i + 1 < src.length) { out.append(src[i + 1]); i += 2; continue }
                if (!raw && c == '"') inStr = false
                i++
                continue
            }
            when {
                src.startsWith("\"\"\"", i) -> { out.append("\"\"\""); i += 3; inStr = true; raw = true }
                c == '"' -> { out.append(c); i++; inStr = true; raw = false }
                c == '\'' && i + 2 < src.length && src[i + 1] == '"' && src[i + 2] == '\'' -> { out.append("'\"'"); i += 3 }
                src.startsWith("//", i) -> { while (i < src.length && src[i] != '\n') i++ }
                src.startsWith("/*", i) -> { val end = src.indexOf("*/", i + 2); i = if (end < 0) src.length else end + 2 }
                else -> { out.append(c); i++ }
            }
        }
        return out.toString()
    }
}
