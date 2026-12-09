package kr.joonlab.clipbridge.extras

import java.net.URLDecoder

/** 앨범 하나. id 는 MediaStore BUCKET_ID(정수) 또는 "all"(모든 사진). cover 는 가장 최근 사진 id */
data class PhotoAlbum(val id: String, val name: String, val count: Int, val cover: String?)

/** 사진 한 장. takenMs 는 찍은 시각(없으면 추가된 시각), addedSec 은 정렬·커서에 쓰는 DATE_ADDED(초) */
data class PhotoItem(
    val id: String,
    val name: String,
    val mime: String,
    val takenMs: Long,
    val size: Long,
    val width: Int,
    val height: Int,
    val addedSec: Long,
)

/**
 * 맥에서 폰 사진을 둘러보는 규칙. Android 의존성이 없어서 JVM 테스트(PhotosTest)로 검사한다.
 *
 * PhotoLibrary 가 MediaStore 를 이 규칙대로 조회한다(정렬·커서·앨범 조건).
 * 사진(이미지)만 다룬다. 동영상까지 열면 READ_MEDIA_VIDEO 권한이 더 필요해서 넣지 않았다.
 *
 * 구조는 Unison(MIT)의 PhotoLibrary·PhotoQueries 를 참고했다(NOTICE).
 */
object Photos {
    const val ALL = "all"
    const val ALL_NAME = "모든 사진"
    const val DEFAULT_LIMIT = 50
    const val MAX_LIMIT = 200
    const val THUMB_PX = 256
    const val THUMB_QUALITY = 80

    /** 최근에 추가된 것부터. 같은 초에 들어온 것은 id 가 큰 쪽이 먼저 */
    const val SORT = "date_added DESC, _id DESC"

    /** 앱이 사진을 읽을 수 있는 범위. partial 은 Android 14+ «선택한 사진만 허용» */
    enum class Access(val wire: String) { FULL("full"), PARTIAL("partial"), NONE("none") }

    /**
     * api: SDK_INT. images: READ_MEDIA_IMAGES, selected: READ_MEDIA_VISUAL_USER_SELECTED,
     * legacy: READ_EXTERNAL_STORAGE(Android 12 이하). Android 14+ 에서 «선택한 사진만»을 고르면
     * READ_MEDIA_IMAGES 는 거절, VISUAL_USER_SELECTED 만 허용 상태가 된다.
     */
    fun access(api: Int, images: Boolean, selected: Boolean, legacy: Boolean): Access = when {
        api >= 33 && images -> Access.FULL
        api >= 34 && selected -> Access.PARTIAL
        api < 33 && legacy -> Access.FULL
        else -> Access.NONE
    }

    /** Android 버전에 맞춰 요청할 권한 이름 */
    fun permissionsFor(api: Int): List<String> = when {
        api >= 34 -> listOf("android.permission.READ_MEDIA_IMAGES", "android.permission.READ_MEDIA_VISUAL_USER_SELECTED")
        api >= 33 -> listOf("android.permission.READ_MEDIA_IMAGES")
        else -> listOf("android.permission.READ_EXTERNAL_STORAGE")
    }

    private val ID = Regex("[0-9]{1,19}")
    private val BUCKET = Regex("-?[0-9]{1,19}")

    fun validId(id: String?): Boolean = id != null && ID.matches(id) && id.toLongOrNull() != null
    fun validAlbum(a: String?): Boolean = a == ALL || (a != null && BUCKET.matches(a) && a.toLongOrNull() != null)

    /** 다음 쪽을 이어 읽을 자리. 마지막으로 보낸 사진의 DATE_ADDED 와 id */
    data class Cursor(val addedSec: Long, val id: Long)

    fun encodeCursor(c: Cursor): String = "${c.addedSec}.${c.id}"

    /** "초.id" 꼴이 아니면 null */
    fun decodeCursor(s: String): Cursor? {
        val parts = s.split('.')
        if (parts.size != 2) return null
        val added = parts[0].toLongOrNull() ?: return null
        val id = parts[1].toLongOrNull() ?: return null
        if (added < 0 || id < 0 || !ID.matches(parts[0]) || !ID.matches(parts[1])) return null
        return Cursor(added, id)
    }

    /** limit 개를 꽉 채웠으면 다음 쪽 커서, 아니면 null(끝) */
    fun nextCursor(items: List<PhotoItem>, limit: Int): String? =
        if (items.size >= limit && items.isNotEmpty()) items.last().let { encodeCursor(Cursor(it.addedSec, it.id.toLong())) }
        else null

    /**
     * MediaStore 조회 조건과 인자. 앨범이 all 이 아니면 bucket_id 로 거르고,
     * 커서가 있으면 그 사진보다 뒤(오래된 쪽)만 고른다. 조건이 없으면 빈 문자열.
     */
    fun selection(album: String, cursor: Cursor?): Pair<String, Array<String>> {
        val parts = ArrayList<String>()
        val args = ArrayList<String>()
        if (album != ALL) {
            parts += "bucket_id = ?"
            args += album
        }
        if (cursor != null) {
            parts += "(date_added < ? OR (date_added = ? AND _id < ?))"
            args += cursor.addedSec.toString()
            args += cursor.addedSec.toString()
            args += cursor.id.toString()
        }
        return parts.joinToString(" AND ") to args.toTypedArray()
    }

    /** 긴 변을 max 에 맞춘 크기. 이미 작으면 그대로 */
    fun fit(width: Int, height: Int, max: Int = THUMB_PX): Pair<Int, Int> {
        val longest = maxOf(width, height)
        if (longest <= max || longest <= 0) return width to height
        val scale = max.toDouble() / longest
        return maxOf(1, (width * scale).toInt()) to maxOf(1, (height * scale).toInt())
    }

    /** 원본 받기의 Range: "bytes=N-" 만 받는다. 없거나 다른 꼴이면 null(처음부터 통째로) */
    fun rangeStart(header: String?): Long? {
        val h = header?.trim() ?: return null
        val m = Regex("bytes=([0-9]{1,19})-").matchEntire(h) ?: return null
        return m.groupValues[1].toLongOrNull()
    }

    /** 폰 수신 서버 GET /photos… 경로 */
    sealed class Route {
        object Albums : Route()
        data class Page(val album: String, val cursor: Cursor?, val limit: Int) : Route()
        data class Thumb(val id: String) : Route()
        data class Original(val id: String) : Route()
    }

    /**
     * 경로(쿼리 포함)를 읽는다. 형식이 틀리면 null(400 bad request).
     *   /photos/albums
     *   /photos?album=all&cursor=<초.id>&limit=<1..200>
     *   /photos/<id>/thumb
     *   /photos/<id>
     */
    fun route(pathWithQuery: String): Route? {
        val path = pathWithQuery.substringBefore('?')
        val qs = pathWithQuery.substringAfter('?', "")
        if (path == "/photos/albums") return if (qs.isEmpty()) Route.Albums else null
        if (path == "/photos") {
            val p = HashMap<String, String>()
            for (kv in qs.split('&')) {
                if (kv.isEmpty()) continue
                val i = kv.indexOf('=')
                if (i <= 0) return null
                val k = kv.substring(0, i)
                val v = try { URLDecoder.decode(kv.substring(i + 1), "UTF-8") } catch (_: Exception) { return null }
                if (k !in setOf("album", "cursor", "limit") || k in p) return null
                p[k] = v
            }
            val album = p["album"] ?: ALL
            if (!validAlbum(album)) return null
            val cursor = p["cursor"]?.let { decodeCursor(it) ?: return null }
            val limit = p["limit"]?.let { it.toIntOrNull() ?: return null } ?: DEFAULT_LIMIT
            if (limit !in 1..MAX_LIMIT) return null
            return Route.Page(album, cursor, limit)
        }
        if (!path.startsWith("/photos/") || qs.isNotEmpty()) return null
        val rest = path.removePrefix("/photos/").split('/')
        return when {
            rest.size == 1 && validId(rest[0]) -> Route.Original(rest[0])
            rest.size == 2 && rest[1] == "thumb" && validId(rest[0]) -> Route.Thumb(rest[0])
            else -> null
        }
    }

    /** 실패 코드 → HTTP 상태. no_access 503 · gone 404 · bad range 416 · bad request 400 */
    fun status(failure: String?): Int = when (failure) {
        null -> 200
        "no_access" -> 503
        "gone" -> 404
        "bad range" -> 416
        "bad request" -> 400
        else -> 500
    }
}
