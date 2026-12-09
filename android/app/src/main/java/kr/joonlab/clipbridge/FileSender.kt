package kr.joonlab.clipbridge

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import kr.joonlab.clipbridge.wire.FileTransfer
import kr.joonlab.clipbridge.wire.MacApi
import kr.joonlab.clipbridge.wire.MacClient

/**
 * 공유받은 파일을 맥(clipd)으로 올린다.
 *
 * 텍스트와 달리 파일 공유에는 클립보드 같은 OS 제한이 없다 — 공유 인텐트로 넘어온
 * URI 를 ContentResolver 로 읽으면 그만이다. 대용량이 메모리에 통째로 올라가지 않게
 * 흘려보내고, 끊기면 이어 보낸다(wire/FileTransfer).
 */
object FileSender {

    data class Meta(val name: String, val size: Long)

    /**
     * 표시용 파일명과 크기를 얻는다.
     *
     * DISPLAY_NAME 이 없을 때 URI 마지막 조각을 쓰면 안 된다 — 앱에 따라 그 자리가
     * base64 데이터 꼬리인 경우가 있어 "j0lHxAl4AAAAASUVORK5CYII=.png" 같은 이름이
     * 나온다(실측). 쓸 만한 이름이 아니면 타임스탬프로 짓는다.
     */
    fun meta(cr: ContentResolver, uri: Uri): Meta {
        var name: String? = null
        var size = -1L
        try {
            cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                     null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val si = c.getColumnIndex(OpenableColumns.SIZE)
                    if (ni >= 0) name = c.getString(ni)
                    if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                }
            }
        } catch (_: Exception) { }

        val candidate = name ?: uri.lastPathSegment
        return Meta(if (looksUsable(candidate)) candidate!! else fallbackName(cr, uri), size)
    }

    /** base64 꼬리·과도하게 긴 이름·빈 이름을 걸러낸다. */
    private fun looksUsable(n: String?): Boolean {
        if (n.isNullOrBlank()) return false
        val stem = n.substringBeforeLast('.')
        if (stem.isEmpty() || stem.length > 60) return false
        // base64 는 영숫자+/+= 만으로 길게 이어진다. 사람이 지은 이름은 보통 이렇지 않다.
        if (stem.length >= 16 && stem.matches(Regex("[A-Za-z0-9+/=]+"))) return false
        return true
    }

    /** 폰-20260920-150706.png 형태로 짓는다. 확장자는 MIME 에서 끌어온다. */
    private fun fallbackName(cr: ContentResolver, uri: Uri): String {
        val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.KOREA)
            .format(java.util.Date())
        val mime = cr.getType(uri)
        val ext = mime?.let {
            android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(it)
        } ?: "bin"
        return "폰-$stamp.$ext"
    }

    /**
     * 성공하면 null, 실패하면 사람이 읽을 에러 문구를 돌려준다.
     *
     * 먼저 파일을 한 번 읽어 SHA-256 을 낸다. 그 값이 파일 id 라서, 망이 끊겨 다시 공유해도
     * 맥이 가진 자리(HEAD /files/<id>)부터 이어 보내고, 맥은 다 받은 뒤 해시가 맞을 때만 파일로 둔다.
     * 맥이 예전 clipd(이어받기 없음)면 예전처럼 POST /file 로 한 번에 보낸다.
     */
    fun send(cr: ContentResolver, uri: Uri): String? = try {
        val m = meta(cr, uri)
        val mac = MacClient(Config.MAC_BASE)
        val token = Config.TOKEN
        val (id, size) = (cr.openInputStream(uri) ?: throw IllegalStateException("스트림 열기 실패"))
            .use { FileTransfer.sha256Hex(it) }
        if (size == 0L || size > FileTransfer.MAX_FILE_BYTES) {
            legacy(cr, uri, mac, token, m.name, size)
        } else try {
            FileTransfer.upload(mac, token, id, m.name, size, open = { at ->
                val input = cr.openInputStream(uri) ?: throw java.io.IOException("스트림 열기 실패")
                FileTransfer.skipFully(input, at)
            })
            null
        } catch (_: FileTransfer.LegacyServer) {
            legacy(cr, uri, mac, token, m.name, size)
        }
    } catch (e: FileTransfer.Fatal) {
        "HTTP ${e.status}"
    } catch (e: Exception) {
        "${e.javaClass.simpleName}"
    }

    /** 예전 clipd 용 POST /file. 끊기면 처음부터다 */
    private fun legacy(cr: ContentResolver, uri: Uri, mac: MacClient, token: String, name: String, size: Long): String? {
        val r = cr.openInputStream(uri).use { input ->
            if (input == null) throw IllegalStateException("스트림 열기 실패")
            // 읽기 상한 300초: 대용량도 버티게 넉넉히
            mac.sendStream("POST", "/file", MacApi.fileHeaders(token, name), input, size,
                connectMs = 10_000, readMs = 300_000)
        }
        return if (r.status == 200) null else "HTTP ${r.status}"
    }
}
