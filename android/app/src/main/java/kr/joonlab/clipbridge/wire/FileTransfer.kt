package kr.joonlab.clipbridge.wire

import java.io.File
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

/**
 * 끊겨도 이어지는 파일 전송(폰 쪽). 형식은 protocol/PROTOCOL.md «이어받기 파일».
 *
 * 파일 id 는 파일 내용의 SHA-256(소문자 hex 64자)이다. 같은 파일을 다시 보내면 같은 id 라서
 * 앱이 따로 기록을 남기지 않아도 맥이 가진 자리(HEAD 의 Upload-Offset)부터 이어 보낸다.
 * 받는 쪽은 다 받은 뒤 다시 해시해 id 와 같을 때만 파일로 둔다.
 *
 *   폰 → 맥  upload:   HEAD /files/<id> → PUT /files/<id> (Content-Range) 를 조각마다
 *   맥 → 폰  download: GET /files/<id> (Range: bytes=<받은 만큼>-) 을 <id>.part 에 이어 쓴다
 *
 * 구조는 Unison(MIT) 의 TransferClient.kt·TransferEngine.kt(HEAD 로 위치 확인 → Content-Range PUT,
 * Range GET, 409 면 다시 HEAD, SHA-256 확인)를 참고해 새로 썼다. NOTICE 참고.
 * Android 의존성이 없어서 CrossPlatformE2ETest 가 실제 clipd 와 같은 코드로 주고받는다.
 */
object FileTransfer {
    const val MAX_FILE_BYTES = 2L * 1024 * 1024 * 1024
    /** PUT 한 번에 보내는 양. 끊기면 이 조각 안에서 받은 만큼부터 다시 간다 */
    const val CHUNK_BYTES = 8L * 1024 * 1024
    private const val BUF = 64 * 1024
    private val ID_RE = Regex("^[0-9a-f]{64}$")

    fun validId(id: String): Boolean = ID_RE.matches(id)

    /** 맥(clipd)이 이어받기를 모르는 예전 버전이다(HEAD 에 501). 부르는 쪽이 POST /file 로 보낸다 */
    class LegacyServer : IOException("server has no /files")

    /** 다시 해도 소용없는 실패(해시 불일치·없는 파일·권한). status 는 HTTP 상태 */
    class Fatal(message: String, val status: Int) : IOException(message)

    /** 보내는 중에 원본이 해시를 낼 때보다 짧아졌다. 망 오류가 아니라서 다시 묻지 않고 부르는 쪽에 넘긴다 */
    class SourceChanged(message: String) : IOException(message)

    fun sha256Hex(input: InputStream): Pair<String, Long> {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(BUF)
        var n = 0L
        while (true) {
            val r = input.read(buf)
            if (r < 0) break
            md.update(buf, 0, r)
            n += r
        }
        return hex(md.digest()) to n
    }

    /** n 바이트를 건너뛴다. skip 이 덜 건너뛰면 읽어서 버린다. 스트림이 먼저 끝나면 IOException */
    fun skipFully(input: InputStream, n: Long): InputStream {
        var left = n
        val buf = ByteArray(BUF)
        while (left > 0) {
            val s = input.skip(left)
            if (s > 0) { left -= s; continue }
            val r = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (r < 0) throw SourceChanged("source ended at ${n - left} of $n")
            left -= r
        }
        return input
    }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    // ── 폰 → 맥 ──────────────────────────────────────────────────────────

    /** done=false 면 stopAfterBytes 에 걸려 멈춘 것(시험용). resumedFrom 은 이번 호출이 시작한 자리 */
    data class Upload(val done: Boolean, val offset: Long, val saved: String, val resumedFrom: Long)

    /**
     * open(offset) 은 offset 자리에 놓인 새 스트림을 돌려준다(ContentResolver 면 열고 skip).
     * 망 오류는 attempts 번까지 HEAD 로 위치를 다시 묻고 이어 간다.
     */
    fun upload(
        mac: MacClient,
        token: String,
        id: String,
        name: String,
        size: Long,
        open: (Long) -> InputStream,
        attempts: Int = 3,
        chunkBytes: Long = CHUNK_BYTES,
        stopAfterBytes: Long = Long.MAX_VALUE,
    ): Upload {
        require(validId(id)) { "bad id" }
        require(size in 1..MAX_FILE_BYTES) { "bad size" }
        var left = attempts
        var resumedFrom = -1L
        var sent = 0L
        var stream: InputStream? = null
        var streamAt = -1L
        try {
            while (true) {
                try {
                    val (have, savedAs) = headOffset(mac, token, id)
                    if (savedAs != null) {
                        // 이미 다 받아 둔 파일
                        return Upload(true, size, savedAs, if (resumedFrom < 0) have else resumedFrom)
                    }
                    // 맥이 바이트는 다 가졌는데 마무리를 못 했다(마지막 응답 전에 끊김). 마지막 바이트를 다시 보내 마무리시킨다
                    var at = minOf(have, size - 1)
                    if (resumedFrom < 0) resumedFrom = at
                    while (true) {
                        if (sent >= stopAfterBytes) return Upload(false, at, "", resumedFrom)
                        if (stream == null || streamAt != at) {
                            stream?.close()
                            stream = open(at); streamAt = at
                        }
                        val len = minOf(chunkBytes, size - at, stopAfterBytes - sent)
                        val r = mac.sendStream("PUT", "/files/$id",
                            MacApi.filesPutHeaders(token, name, at, at + len - 1, size), Bounded(stream!!, len), len,
                            connectMs = 10_000, readMs = 120_000)
                        streamAt += len
                        val reply = MacApi.parseUpload(r.body)
                        when (r.status) {
                            200 -> {
                                sent += len
                                at = reply.offset
                                if (reply.done) return Upload(true, at, reply.saved, resumedFrom)
                            }
                            409 -> at = if (reply.offset >= 0) reply.offset else (MacApi.uploadOffset(r) ?: 0L)
                            422 -> throw Fatal("sha256 mismatch", 422)
                            else -> throw Fatal("HTTP ${r.status} ${reply.error}".trim(), r.status)
                        }
                    }
                } catch (e: Fatal) {
                    throw e
                } catch (e: LegacyServer) {
                    throw e
                } catch (e: SourceChanged) {
                    throw e
                } catch (e: IOException) {
                    // 망이 끊겼다. 스트림을 버리고 HEAD 로 위치를 다시 묻는다
                    stream?.close(); stream = null
                    if (--left <= 0) throw e
                    Thread.sleep(500)
                }
            }
        } finally {
            stream?.close()
        }
    }

    /** (맥이 가진 바이트, 이미 다 받았으면 저장 이름) */
    private fun headOffset(mac: MacClient, token: String, id: String): Pair<Long, String?> {
        val r = mac.send(MacApi.filesHead(token, id), 5000, 10_000)
        return when (r.status) {
            200 -> (MacApi.uploadOffset(r) ?: throw IOException("Upload-Offset 없음")) to MacApi.uploadSaved(r)
            404 -> 0L to null
            405, 501 -> throw LegacyServer()
            else -> throw Fatal("HTTP ${r.status}", r.status)
        }
    }

    /**
     * src 를 올린다. 원본이 해시를 낸 뒤 바뀌었으면(짧아짐 SourceChanged, 맥의 해시 불일치 422) 원본을 한 번 더 열어
     * 캐시로 복사하면서 해시를 다시 내고 그 복사본으로 다시 보낸다. 복사본은 보낸 뒤(실패해도) 지운다.
     * 이미 캐시 복사본이면 다시 복사하지 않는다.
     */
    fun uploadSource(
        mac: MacClient,
        token: String,
        name: String,
        src: UploadSource,
        attempts: Int = 3,
        chunkBytes: Long = CHUNK_BYTES,
    ): Upload {
        try {
            return upload(mac, token, src.id, name, src.size, src::open, attempts, chunkBytes)
        } catch (e: IOException) {
            val changed = e is SourceChanged || (e is Fatal && e.status == 422)
            if (!changed || src.cached != null) throw e
            val copy = src.recopy() ?: throw e
            copy.use { c ->
                if (c.size !in 1..MAX_FILE_BYTES) throw Fatal("bad size after copy", 413)
                return upload(mac, token, c.id, name, c.size, c::open, attempts, chunkBytes)
            }
        }
    }

    /** 밑의 스트림에서 n 바이트만 읽는다. 닫아도 밑의 스트림은 닫지 않는다 */
    private class Bounded(input: InputStream, private var left: Long) : FilterInputStream(input) {
        override fun read(): Int = if (left <= 0) -1 else super.read().also { if (it >= 0) left-- }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (left <= 0) return -1
            val n = super.read(b, off, minOf(len.toLong(), left).toInt())
            if (n < 0) throw SourceChanged("source ended early")
            left -= n
            return n
        }
        override fun close() {}
    }

    // ── 맥 → 폰 ──────────────────────────────────────────────────────────

    /** done 이면 part 의 내용이 해시까지 맞다. resumedFrom 은 이번 호출을 시작할 때 part 에 있던 바이트 */
    data class Download(val done: Boolean, val have: Long, val resumedFrom: Long)

    /**
     * GET /files/<id> 를 part 파일에 이어 쓴다. 다 받으면 SHA-256 이 id 와 같은지 본다(다르면 part 를 지우고 Fatal).
     * 받은 파일을 어디로 옮길지는 부르는 쪽이 정한다(폰 앱은 MediaStore 다운로드).
     */
    fun download(
        mac: MacClient,
        token: String,
        id: String,
        size: Long,
        part: File,
        attempts: Int = 3,
        stopAfterBytes: Long = Long.MAX_VALUE,
    ): Download {
        require(validId(id)) { "bad id" }
        require(size in 0..MAX_FILE_BYTES) { "bad size" }
        part.parentFile?.mkdirs()
        if (part.length() > size) part.delete()
        val resumedFrom = part.length()
        var left = attempts
        var got = 0L
        while (true) {
            val have = part.length()
            if (have >= size) break
            if (got >= stopAfterBytes) return Download(false, have, resumedFrom)
            try {
                val res = mac.receive(MacApi.filesGet(token, id, have)) { head, body ->
                    // 맥이 Range 를 무시하고 처음부터 주면(200) part 를 비우고 다시 쓴다
                    val append = head.status == 206
                    if (have > 0 && !append) part.writeBytes(ByteArray(0))
                    FileOutputStream(part, append).use { out ->
                        val buf = ByteArray(BUF)
                        var limit = stopAfterBytes - got
                        while (limit > 0) {
                            val r = body.read(buf, 0, minOf(buf.size.toLong(), limit).toInt())
                            if (r < 0) break
                            out.write(buf, 0, r)
                            got += r; limit -= r
                        }
                        out.flush()
                    }
                }
                if (res is MacClient.Received.Failure) {
                    val st = res.response.status
                    if (st == 416 && left-- > 0) { part.delete(); continue }
                    throw Fatal("HTTP $st ${MacApi.parseError(res.response.body)}".trim(), st)
                }
                // 본문이 짧게 끝났다(맥이 끊음). 받은 만큼에서 다시 이어 받되 횟수를 센다
                if (part.length() < size && got < stopAfterBytes && part.length() == have && --left <= 0)
                    throw IOException("no progress at $have of $size")
            } catch (e: Fatal) {
                throw e
            } catch (e: IOException) {
                if (--left <= 0) throw e
                Thread.sleep(500)
            }
        }
        val (digest, n) = part.inputStream().use { sha256Hex(it) }
        if (n != size || digest != id) {
            part.delete()
            throw Fatal("sha256 mismatch", 422)
        }
        return Download(true, size, resumedFrom)
    }
}
