package kr.joonlab.clipbridge

import com.sun.net.httpserver.HttpServer
import kr.joonlab.clipbridge.wire.FileTransfer
import kr.joonlab.clipbridge.wire.MacClient
import kr.joonlab.clipbridge.wire.UploadSource
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger

/**
 * 폰 → 맥 파일의 SHA-256 과 다시 읽기(UploadSource), 원본이 바뀌었을 때 캐시 복사본으로 다시 보내기(FileTransfer.uploadSource).
 * 맥은 /files 만 흉내 내는 작은 HTTP 서버다(127.0.0.1 임의 포트). 다 받으면 해시가 맞을 때만 저장한다(clipd 와 같은 규칙).
 */
class UploadSourceTest {

    @get:Rule val tmp = TemporaryFolder()
    private lateinit var cache: File
    private lateinit var mac: FakeFilesServer

    @Before fun setUp() {
        cache = tmp.newFolder("send")
        mac = FakeFilesServer()
    }

    @After fun tearDown() = mac.stop()

    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
    private fun bytes(n: Int, seed: Int = 1) = ByteArray(n) { ((it * 31 + seed) and 0xff).toByte() }
    private fun cacheFiles() = cache.listFiles()!!.filter { it.name.startsWith(UploadSource.PREFIX) }

    /** 부를 때마다 다음 공급자를 쓴다(마지막 것은 계속). 몇 번 열었는지 센다 */
    private class Opener(vararg val steps: () -> InputStream?) : () -> InputStream? {
        val count = AtomicInteger()
        override fun invoke(): InputStream? {
            val i = count.getAndIncrement()
            return steps[minOf(i, steps.size - 1)]()
        }
    }

    @Test fun normalPathOpensTwiceAndCopiesNothing() {
        val f = tmp.newFile("a.bin"); val data = bytes(300_000); f.writeBytes(data)
        val open = Opener({ FileInputStream(f) })
        UploadSource.prepare(open, cache).use { src ->
            assertEquals(sha(data), src.id); assertEquals(data.size.toLong(), src.size)
            assertNull(src.cached); assertTrue(cacheFiles().isEmpty())
            val up = FileTransfer.uploadSource(MacClient(mac.base), "t", "a.bin", src, chunkBytes = 100_000)
            assertTrue(up.done)
        }
        assertEquals("해시 한 번 + 보내기 한 번", 2, open.count.get())
        assertArrayEquals(data, mac.saved.getValue("a.bin"))
    }

    @Test fun secondOpenFailsCopiesToCache() {
        val data = bytes(5000)
        // 첫 번째는 읽히고, 두 번째는 실패, 세 번째(복사용)는 읽힌다
        val open = Opener({ ByteArrayInputStream(data) }, { throw SecurityException("권한이 사라짐") }, { ByteArrayInputStream(data) },
            { null })
        val src = UploadSource.prepare(open, cache)
        assertNotNull(src.cached); assertEquals(sha(data), src.id); assertEquals(1, cacheFiles().size)
        val up = FileTransfer.uploadSource(MacClient(mac.base), "t", "b.bin", src, chunkBytes = 2000)
        assertTrue(up.done)
        assertEquals("보내기는 원본을 다시 열지 않는다", 3, open.count.get())
        src.close()
        assertTrue("보낸 뒤 캐시를 지운다", cacheFiles().isEmpty())
        assertArrayEquals(data, mac.saved.getValue("b.bin"))
    }

    @Test fun secondOpenLengthDiffersCopiesThatStream() {
        val a = tmp.newFile("v1.bin"); a.writeBytes(bytes(4000))
        val b = tmp.newFile("v2.bin"); val v2 = bytes(6000, seed = 7); b.writeBytes(v2)
        val open = Opener({ FileInputStream(a) }, { FileInputStream(b) })
        UploadSource.prepare(open, cache).use { src ->
            assertNotNull(src.cached)
            assertEquals("복사하면서 해시를 다시 낸다", sha(v2), src.id); assertEquals(6000L, src.size)
            assertEquals(2, open.count.get())
            assertTrue(FileTransfer.uploadSource(MacClient(mac.base), "t", "c.bin", src).done)
        }
        assertTrue(cacheFiles().isEmpty())
        assertArrayEquals(v2, mac.saved.getValue("c.bin"))
    }

    @Test fun contentChangedDuringSendIsRecopied() {
        // 길이는 같은데 해시를 낸 뒤 내용이 바뀌었다(파이프 같아 길이를 미리 모름) → 맥이 422 → 복사본으로 다시
        val v1 = bytes(3000); val v2 = bytes(3000, seed = 9)
        val open = Opener({ ByteArrayInputStream(v1) }, { ByteArrayInputStream(v2) })
        UploadSource.prepare(open, cache).use { src ->
            assertNull(src.cached)
            val up = FileTransfer.uploadSource(MacClient(mac.base), "t", "d.bin", src)
            assertTrue(up.done)
            assertTrue("복사본은 보낸 뒤 지운다", cacheFiles().isEmpty())
        }
        assertEquals(1, mac.mismatches.get())
        assertArrayEquals(v2, mac.saved.getValue("d.bin"))
    }

    @Test fun sourceShrankDuringSendIsRecopied() {
        val v1 = bytes(3000); val v2 = bytes(1000, seed = 3)
        val open = Opener({ ByteArrayInputStream(v1) }, { ByteArrayInputStream(v2) })
        UploadSource.prepare(open, cache).use { src ->
            assertTrue(FileTransfer.uploadSource(MacClient(mac.base), "t", "e.bin", src).done)
        }
        assertArrayEquals(v2, mac.saved.getValue("e.bin"))
        assertTrue(cacheFiles().isEmpty())
    }

    @Test fun cacheIsDeletedEvenWhenSendFails() {
        val data = bytes(2000)
        val open = Opener({ ByteArrayInputStream(data) }, { null }, { ByteArrayInputStream(data) })
        mac.failPut = true
        UploadSource.prepare(open, cache).use { src ->
            assertNotNull(src.cached)
            try {
                FileTransfer.uploadSource(MacClient(mac.base), "t", "f.bin", src, attempts = 1)
                throw AssertionError("실패해야 한다")
            } catch (e: FileTransfer.Fatal) {
                assertEquals(500, e.status)
            }
        }
        assertTrue(cacheFiles().isEmpty())
    }

    @Test fun cannotOpenAtAll() {
        try {
            UploadSource.prepare({ null }, cache)
            throw AssertionError("실패해야 한다")
        } catch (e: java.io.IOException) {
            assertTrue(cacheFiles().isEmpty())
        }
    }

    @Test fun sweepRemovesOnlyStaleCopies() {
        val old = File(cache, UploadSource.PREFIX + "old.part").apply { writeText("x"); setLastModified(1_000) }
        val fresh = File(cache, UploadSource.PREFIX + "new.part").apply { writeText("x") }
        val other = File(cache, "other.txt").apply { writeText("x"); setLastModified(1_000) }
        UploadSource.sweep(cache)
        assertFalse(old.exists()); assertTrue(fresh.exists()); assertTrue(other.exists())
    }

    /** HEAD /files/<id>, PUT /files/<id>(Content-Range) 만 흉내 내는 맥 */
    private class FakeFilesServer {
        private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        val base: String
        val saved = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()
        private val parts = java.util.concurrent.ConcurrentHashMap<String, ByteArrayOutputStream>()
        private val savedById = java.util.concurrent.ConcurrentHashMap<String, String>()
        val mismatches = AtomicInteger()
        @Volatile var failPut = false

        init {
            server.createContext("/files/") { ex ->
                val id = ex.requestURI.path.removePrefix("/files/")
                fun reply(code: Int, json: JSONObject?) {
                    val body = json?.toString()?.toByteArray() ?: ByteArray(0)
                    ex.sendResponseHeaders(code, if (ex.requestMethod == "HEAD" || body.isEmpty()) -1 else body.size.toLong())
                    if (ex.requestMethod != "HEAD" && body.isNotEmpty()) ex.responseBody.write(body)
                    ex.close()
                }
                when (ex.requestMethod) {
                    "HEAD" -> {
                        val done = savedById[id]
                        val part = parts[id]
                        when {
                            done != null -> {
                                ex.responseHeaders.add("Upload-Offset", saved.getValue(done).size.toString())
                                ex.responseHeaders.add("X-Saved", java.net.URLEncoder.encode(done, "UTF-8"))
                                reply(200, null)
                            }
                            part != null -> { ex.responseHeaders.add("Upload-Offset", part.size().toString()); reply(200, null) }
                            else -> reply(404, null)
                        }
                    }
                    "PUT" -> {
                        val body = ex.requestBody.readBytes()
                        if (failPut) return@createContext reply(500, JSONObject().put("ok", false).put("error", "boom"))
                        val m = Regex("bytes (\\d+)-(\\d+)/(\\d+)").matchEntire(ex.requestHeaders.getFirst("Content-Range"))!!
                        val (start, end, total) = m.destructured.toList().map { it.toLong() }
                        val part = parts.getOrPut(id) { ByteArrayOutputStream() }
                        if (start != part.size().toLong())
                            return@createContext reply(409, JSONObject().put("ok", false).put("offset", part.size()))
                        part.write(body)
                        if (end + 1 < total) return@createContext reply(200, JSONObject().put("ok", true).put("done", false).put("offset", part.size()))
                        val all = part.toByteArray()
                        parts.remove(id)
                        val digest = MessageDigest.getInstance("SHA-256").digest(all).joinToString("") { "%02x".format(it) }
                        if (digest != id) {
                            mismatches.incrementAndGet()
                            return@createContext reply(422, JSONObject().put("ok", false).put("error", "sha256 mismatch"))
                        }
                        val name = java.net.URLDecoder.decode(ex.requestHeaders.getFirst("X-Filename"), "UTF-8")
                        saved[name] = all; savedById[id] = name
                        reply(200, JSONObject().put("ok", true).put("done", true).put("offset", all.size).put("saved", name))
                    }
                    else -> reply(405, null)
                }
            }
            server.start()
            base = "http://127.0.0.1:${server.address.port}"
        }

        fun stop() = server.stop(0)
    }
}
