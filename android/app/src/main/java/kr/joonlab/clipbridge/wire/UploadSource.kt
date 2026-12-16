package kr.joonlab.clipbridge.wire

import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

/**
 * 폰 → 맥으로 보낼 파일의 내용 id(SHA-256)·크기와, 그 내용을 다시 읽는 방법.
 * Android 의존성이 없어서 JVM 테스트(UploadSourceTest)로 검사한다. 앱은 ContentResolver.openInputStream 을 넘긴다.
 *
 * 평소: 원본을 한 번 열어 해시를 내고, 두 번째로 연 스트림으로 보낸다(열기 두 번, 복사 없음).
 * 다음 경우에는 원본을 앱 캐시 폴더에 복사하면서 해시를 내고 복사본에서 보낸다.
 *  - 두 번째 열기가 실패한다(한 번만 읽히는 스트림, 권한이 그새 사라짐). 이때는 한 번 더 열어 복사한다.
 *  - 두 번째로 연 스트림의 길이를 알 수 있고(파일 기반) 첫 번째 읽은 길이와 다르다. 그 스트림을 복사한다.
 * 보내는 중에 바뀐 것을 알게 되면(FileTransfer.uploadSource) recopy 로 복사본을 만든다.
 * 복사본은 close 때 지운다. 앱이 중간에 죽어 남은 복사본은 다음 prepare 가 STALE_MS 가 지난 것부터 지운다.
 */
class UploadSource private constructor(
    val id: String,
    val size: Long,
    /** 캐시 복사본. null 이면 원본에서 읽는다 */
    val cached: File?,
    private var first: InputStream?,
    private val reopen: () -> InputStream?,
    private val cacheDir: File,
) : Closeable {

    /** at 자리에 놓인 스트림. 첫 호출은 prepare 때 열어 둔 두 번째 스트림을 쓴다 */
    @Synchronized
    fun open(at: Long): InputStream {
        val held = first
        first = null
        val s = held ?: cached?.let { FileInputStream(it) } ?: openOrNull(reopen) ?: throw IOException("스트림 열기 실패")
        return FileTransfer.skipFully(s, at)
    }

    /** 원본을 다시 열어 캐시로 복사한 새 UploadSource. 원본을 열 수 없으면 null */
    fun recopy(): UploadSource? {
        val s = openOrNull(reopen) ?: return null
        return copy(s, cacheDir, reopen)
    }

    @Synchronized
    override fun close() {
        try { first?.close() } catch (_: IOException) {}
        first = null
        cached?.delete()
    }

    companion object {
        const val PREFIX = "send-"
        /** 이보다 오래된 복사본은 앱이 중간에 죽어 남은 것으로 보고 지운다 */
        const val STALE_MS = 6L * 3600 * 1000
        private const val BUF = 64 * 1024

        private fun openOrNull(open: () -> InputStream?): InputStream? =
            try { open() } catch (_: Exception) { null }   // SecurityException·FileNotFoundException 등

        /** 파일 기반 스트림이면 실제 길이, 모르면 -1 */
        fun lengthOf(s: InputStream): Long =
            if (s is FileInputStream) try { s.channel.size() } catch (_: Exception) { -1L } else -1L

        /** 평소 경로. 열기 두 번으로 끝나고, 위 조건이면 캐시로 복사한다 */
        fun prepare(open: () -> InputStream?, cacheDir: File): UploadSource {
            sweep(cacheDir)
            val (id, n) = (openOrNull(open) ?: throw IOException("스트림 열기 실패")).use { FileTransfer.sha256Hex(it) }
            val second = openOrNull(open)
                ?: return copy(openOrNull(open) ?: throw IOException("두 번째 열기 실패"), cacheDir, open)
            val len = lengthOf(second)
            if (len >= 0 && len != n) return copy(second, cacheDir, open)
            return UploadSource(id, n, null, second, open, cacheDir)
        }

        /** input 을 캐시 폴더에 복사하면서 해시를 낸다. input 은 닫는다. 실패하면 복사본을 지운다 */
        fun copy(input: InputStream, cacheDir: File, reopen: () -> InputStream?): UploadSource {
            cacheDir.mkdirs()
            val f = File.createTempFile(PREFIX, ".part", cacheDir)
            try {
                val md = MessageDigest.getInstance("SHA-256")
                var n = 0L
                input.use { inp ->
                    f.outputStream().use { out ->
                        val buf = ByteArray(BUF)
                        while (true) {
                            val r = inp.read(buf)
                            if (r < 0) break
                            md.update(buf, 0, r)
                            out.write(buf, 0, r)
                            n += r
                        }
                    }
                }
                val id = md.digest().joinToString("") { "%02x".format(it) }
                return UploadSource(id, n, f, null, reopen, cacheDir)
            } catch (e: Exception) {
                f.delete()
                throw e
            }
        }

        /** 앱이 중간에 죽어 남은 복사본을 지운다 */
        fun sweep(cacheDir: File, nowMs: Long = System.currentTimeMillis()) {
            cacheDir.listFiles()?.forEach { f ->
                if (f.isFile && f.name.startsWith(PREFIX) && nowMs - f.lastModified() > STALE_MS) f.delete()
            }
        }
    }
}
