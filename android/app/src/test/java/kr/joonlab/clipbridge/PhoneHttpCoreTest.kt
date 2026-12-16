package kr.joonlab.clipbridge

import kr.joonlab.clipbridge.core.PhoneHttpCore
import kr.joonlab.clipbridge.extras.Calls
import kr.joonlab.clipbridge.extras.PhotoItem
import kr.joonlab.clipbridge.extras.Photos
import kr.joonlab.clipbridge.wire.MacApi
import kr.joonlab.clipbridge.wire.MacClient
import kr.joonlab.clipbridge.wire.PhoneApi
import kr.joonlab.clipbridge.wire.WireRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketException
import kotlin.concurrent.thread

/**
 * 폰 수신 서버의 HTTP 처리(PhoneHttpCore)를 127.0.0.1 임의 포트에 띄우고 진짜 소켓으로 요청을 보낸다.
 * Android 동작은 FakePhoneBackend 가 대신한다. 요청은 앱이 맥에 보낼 때 쓰는 MacClient 로 보낸다(같은 HTTP 클라이언트).
 */
class PhoneHttpCoreTest {

    @get:Rule val tmp = TemporaryFolder()

    private val token = "t".repeat(43)
    @Volatile private var currentToken = token
    private lateinit var backend: FakePhoneBackend
    private lateinit var server: ServerSocket
    private lateinit var phone: MacClient

    @Before fun start() {
        backend = FakePhoneBackend(parts = tmp.newFolder("parts"))
        val core = PhoneHttpCore(backend) { currentToken }
        server = ServerSocket()
        server.bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0))
        thread(isDaemon = true, name = "phone-core-test") {
            try { while (true) core.accept(server.accept()) } catch (_: SocketException) {}
        }
        phone = MacClient("http://127.0.0.1:${server.localPort}")
    }

    @After fun stop() = server.close()

    private fun post(path: String, body: String, tok: String = token) = phone.send(WireRequest("POST", path,
        linkedMapOf("Content-Type" to "application/json", MacApi.TOKEN_HEADER to tok), body.toByteArray()))

    private fun get(path: String, tok: String? = token) = phone.send(WireRequest("GET", path,
        if (tok == null) emptyMap() else mapOf(MacApi.TOKEN_HEADER to tok), null))

    @Test fun healthWithoutTokenIsMinimal() {
        val r = get("/health", tok = null)
        assertEquals(200, r.status)
        assertEquals("""{"ok":true}""", r.body)
        val full = JSONObject(get("/health").body)
        assertEquals("E2E 폰", full.getString("device"))
    }

    @Test fun wrongOrEmptyTokenIsForbidden() {
        val r = post("/clip", "막혀야 함", tok = "z".repeat(43))
        assertEquals(403, r.status)
        assertEquals("forbidden", JSONObject(r.body).getString("error"))
        // 페어링 전(토큰 없음)에는 빈 토큰을 보내도 거절한다
        currentToken = ""
        assertEquals(403, post("/clip", "막혀야 함", tok = "").status)
        assertEquals("""{"ok":true}""", get("/health", tok = "").body)
        assertTrue(backend.clips.isEmpty())
    }

    @Test fun clipSetsClipboard() {
        val text = "맥에서 온 글 ✓\n둘째 줄"
        val r = post("/clip", text)
        assertEquals(r.body, 200, r.status)
        assertEquals(text.length, JSONObject(r.body).getInt("chars"))
        assertEquals(listOf(text), backend.clips)
        assertEquals("맥에서 온 글 ✓⏎둘째 줄", backend.received.single())
    }

    @Test fun lengthLimits() {
        assertEquals(413, post("/clip", "").status)
        assertEquals(413, post("/clip", "x".repeat(PhoneHttpCore.MAX_BYTES + 1)).status)
        val notPng = phone.send(WireRequest("POST", "/clip-image",
            mapOf(MacApi.TOKEN_HEADER to token, "Content-Type" to "image/png"), ByteArray(16)))
        assertEquals(415, notPng.status)
        assertTrue(backend.images.isEmpty())
    }

    @Test fun unknownPathsAre404() {
        assertEquals(404, get("/nope").status)
        assertEquals(404, post("/nope", "{}").status)
        assertEquals(404, phone.send(WireRequest("DELETE", "/clip", mapOf(MacApi.TOKEN_HEADER to token), null)).status)
    }

    @Test fun notifyCommandsReachBackend() {
        assertEquals(200, post(PhoneApi.NOTIFY_REPLY, """{"key":"k1","text":"답장"}""").status)
        assertEquals(200, post(PhoneApi.NOTIFY_ACTION, """{"key":"k2","index":1}""").status)
        assertEquals(200, post(PhoneApi.NOTIFY_DISMISS, """{"key":"k3"}""").status)
        assertEquals(400, post(PhoneApi.NOTIFY_ACTION, """{"key":"k2","index":"x"}""").status)
        assertEquals(listOf(
            PhoneApi.NotifyCommand.Reply("k1", "답장"),
            PhoneApi.NotifyCommand.Action("k2", 1),
            PhoneApi.NotifyCommand.Dismiss("k3")), backend.notifyCommands)
    }

    @Test fun notifyOpenReportsLockAndFailures() {
        val ok = post(PhoneApi.NOTIFY_OPEN, """{"key":"k1"}""")
        assertEquals(ok.body, 200, ok.status)
        assertEquals(JSONObject(PhoneApi.notifyOpenReply(locked = false, direct = false)).toString(),
            JSONObject(ok.body).toString())
        backend.locked = true
        val locked = JSONObject(post(PhoneApi.NOTIFY_OPEN, """{"key":"k1"}""").body)
        assertTrue("잠겨 있으면 응답에 locked=true", locked.getBoolean("locked"))
        backend.noIntentKeys += "k2"
        val none = post(PhoneApi.NOTIFY_OPEN, """{"key":"k2"}""")
        assertEquals(422, none.status)
        assertEquals("no_intent", JSONObject(none.body).getString("error"))
        assertEquals(400, post(PhoneApi.NOTIFY_OPEN, """{}""").status)
        assertEquals(listOf(PhoneApi.NotifyCommand.Open("k1"), PhoneApi.NotifyCommand.Open("k1"),
            PhoneApi.NotifyCommand.Open("k2")), backend.notifyCommands)
    }

    @Test fun callActionsReachBackend() {
        backend.liveCalls += "call-1"
        assertEquals(200, post("/call/action", """{"key":"call-1","action":"answer"}""").status)
        assertEquals(404, post("/call/action", """{"key":"other","action":"answer"}""").status)
        assertEquals(400, post("/call/action", """{"key":"call-1","action":"jump"}""").status)
        assertEquals(listOf("call-1" to Calls.Action.ANSWER), backend.callActions)
    }

    @Test fun dialCallsOrFallsBackToDialer() {
        // «전화 걸기» 권한이 없으면 다이얼러로 폴백하고 응답 mode 로 알린다. /health 의 canCall 도 같은 값
        var r = post("/call/dial", """{"number":"02-123-4567"}""")
        assertEquals(200, r.status)
        assertEquals("dial", JSONObject(r.body).getString("mode"))
        assertEquals(false, JSONObject(get("/health").body).getBoolean("canCall"))
        backend.callPermission = true
        r = post("/call/dial", """{"number":"02-123-4567"}""")
        assertEquals("call", JSONObject(r.body).getString("mode"))
        assertEquals(true, JSONObject(get("/health").body).getBoolean("canCall"))
        assertEquals(400, post("/call/dial", """{"number":"call me"}""").status)
    }

    @Test fun fetchNeedsPairingAndValidBody() {
        val id = "a".repeat(64)
        assertEquals(400, post("/fetch", """{"id":"x","name":"a.bin","size":3}""").status)
        val r = post("/fetch", """{"id":"$id","name":"a.bin","size":3}""")
        assertEquals(409, r.status)
        assertEquals("not paired", JSONObject(r.body).getString("error"))
    }

    @Test fun photosMixVideosAndFilterByKind() {
        fun item(id: Long, added: Long, kind: Photos.Kind) = PhotoItem("$id",
            if (kind == Photos.Kind.VIDEO) "v$id.mp4" else "p$id.jpg",
            if (kind == Photos.Kind.VIDEO) "video/mp4" else "image/jpeg", added * 1000, 10, 1920, 1080, added, kind,
            if (kind == Photos.Kind.VIDEO) 12_500L else null)
        backend.photos["1"] = ByteArray(1)
        backend.photoItems += listOf(item(43, 110, Photos.Kind.VIDEO), item(42, 100, Photos.Kind.PHOTO),
            item(41, 100, Photos.Kind.VIDEO), item(40, 90, Photos.Kind.PHOTO))
        fun page(q: String): JSONObject = JSONObject(get("/photos?$q").body)
        fun ids(j: JSONObject) = j.getJSONArray("items").let { a -> (0 until a.length()).map { a.getJSONObject(it).getString("id") } }

        // 기본(kind 없음)은 사진·동영상을 섞어 최근 순. 같은 초(100)면 id 가 큰 쪽이 먼저
        val first = page("album=all&limit=2")
        assertEquals(listOf("43", "42"), ids(first))
        assertEquals("100.42", first.getString("next"))
        val v = first.getJSONArray("items").getJSONObject(0)
        assertEquals("video", v.getString("kind")); assertEquals(12_500L, v.getLong("duration_ms"))
        assertTrue(first.getJSONArray("items").getJSONObject(1).isNull("duration_ms"))
        assertEquals(listOf("photo", "video"), first.getJSONArray("readable").let { a -> (0 until a.length()).map { a.getString(it) } })
        // 다음 쪽: 같은 초에 들어온 동영상 41 을 건너뛰지 않는다
        assertEquals(listOf("41", "40"), ids(page("album=all&cursor=100.42&limit=2")))
        assertEquals(listOf("43", "41"), ids(page("album=all&kind=video&limit=5")))
        assertEquals(listOf("42", "40"), ids(page("album=all&kind=photo&limit=5")))
        assertEquals(400, get("/photos?kind=audio").status)
        // 동영상 권한이 없으면 동영상은 빠지고 readable 에도 없다
        backend.readable = setOf(Photos.Kind.PHOTO)
        val photosOnly = page("album=all&limit=5")
        assertEquals(listOf("42", "40"), ids(photosOnly))
        assertEquals(1, photosOnly.getJSONArray("readable").length())
        val albums = JSONObject(get("/photos/albums?kind=video").body).getJSONArray("albums")
        assertEquals("모든 동영상", albums.getJSONObject(0).getString("name"))
    }

    @Test fun videoOriginalResumesLikePhotos() {
        val bytes = ByteArray(5000) { (it % 199).toByte() }
        backend.photos["43"] = bytes
        backend.photoItems += PhotoItem("43", "표본 동영상.mp4", "video/mp4", 0, 5000, 1920, 1080, 0, Photos.Kind.VIDEO, 3000)
        val tail = phone.receive(WireRequest("GET", "/photos/43",
            mapOf(MacApi.TOKEN_HEADER to token, "Range" to "bytes=4000-"), null)) { h, b ->
            Triple(h.status, h.headers["content-type"], b.readBytes())
        } as MacClient.Received.Ok
        assertEquals(206, tail.value.first)
        assertEquals("video/mp4", tail.value.second)
        assertArrayEquals(bytes.copyOfRange(4000, 5000), tail.value.third)
    }

    @Test fun photoOriginalHonoursRange() {
        val bytes = ByteArray(1000) { (it % 251).toByte() }
        backend.photos["7"] = bytes
        val full = phone.receive(WireRequest("GET", "/photos/7", mapOf(MacApi.TOKEN_HEADER to token), null)) { h, b ->
            h.status to b.readBytes()
        } as MacClient.Received.Ok
        assertEquals(200, full.value.first)
        assertArrayEquals(bytes, full.value.second)
        val tail = phone.receive(WireRequest("GET", "/photos/7",
            mapOf(MacApi.TOKEN_HEADER to token, "Range" to "bytes=600-"), null)) { h, b -> h.status to b.readBytes() }
            as MacClient.Received.Ok
        assertEquals(206, tail.value.first)
        assertArrayEquals(bytes.copyOfRange(600, 1000), tail.value.second)
        assertFalse(get("/photos/8").status == 200)
    }
}
