package kr.joonlab.clipbridge.extras

import java.net.URLDecoder

/** 앨범 하나. id 는 MediaStore BUCKET_ID(정수) 또는 "all"(전체). cover 는 가장 최근 항목 id */
data class PhotoAlbum(val id: String, val name: String, val count: Int, val cover: String?)

/**
 * 사진 또는 동영상 한 개. takenMs 는 찍은 시각(없으면 추가된 시각), addedSec 은 정렬·커서에 쓰는 DATE_ADDED(초).
 * kind 는 photo·video, durationMs 는 동영상 길이(사진이거나 모르면 null).
 */
data class PhotoItem(
    val id: String,
    val name: String,
    val mime: String,
    val takenMs: Long,
    val size: Long,
    val width: Int,
    val height: Int,
    val addedSec: Long,
    val kind: Photos.Kind = Photos.Kind.PHOTO,
    val durationMs: Long? = null,
)

/** 앨범을 만들 때 쓰는 한 줄(PhotoLibrary 가 사진·동영상 모음에서 읽는다). bucket 이 null 이면 앨범 없음 */
data class AlbumRow(val id: Long, val addedSec: Long, val bucket: String?, val bucketName: String?)

/**
 * 맥에서 폰 사진을 둘러보는 규칙. Android 의존성이 없어서 JVM 테스트(PhotosTest)로 검사한다.
 *
 * PhotoLibrary 가 MediaStore 를 이 규칙대로 조회한다(정렬·커서·앨범 조건).
 * 사진(MediaStore.Images)과 동영상(MediaStore.Video)을 다룬다. 두 모음을 같은 조건으로 따로 조회한 뒤 merge 로 합친다.
 * 두 모음의 _id 는 MediaStore 파일 표 하나에서 나오므로 겹치지 않는다. 그래서 커서(«초.id»)도 그대로 쓴다.
 *
 * 구조는 Unison(MIT)의 PhotoLibrary·PhotoQueries 를 참고했다(NOTICE).
 */
object Photos {
    const val ALL = "all"
    const val ALL_NAME = "모든 사진·동영상"
    const val DEFAULT_LIMIT = 50
    const val MAX_LIMIT = 200
    const val THUMB_PX = 256
    const val THUMB_QUALITY = 80

    /** 최근에 추가된 것부터. 같은 초에 들어온 것은 id 가 큰 쪽이 먼저 */
    const val SORT = "date_added DESC, _id DESC"

    /** 항목 종류. 응답의 kind, 요청 ?kind= 와 같은 이름이다 */
    enum class Kind(val wire: String) {
        PHOTO("photo"), VIDEO("video");

        companion object {
            fun of(s: String?): Kind? = values().firstOrNull { it.wire == s }
        }
    }

    val BOTH: Set<Kind> = linkedSetOf(Kind.PHOTO, Kind.VIDEO)

    /** ?kind= 값 → 고를 종류. 없거나 all 이면 둘 다, 모르는 값이면 null(400) */
    fun kindFilter(param: String?): Set<Kind>? = when (param) {
        null, "all" -> BOTH
        "photo" -> setOf(Kind.PHOTO)
        "video" -> setOf(Kind.VIDEO)
        else -> null
    }

    /** «전체» 앨범 이름. 고른 종류에 맞춘다 */
    fun allName(kinds: Set<Kind>): String = when (kinds) {
        setOf(Kind.PHOTO) -> "모든 사진"
        setOf(Kind.VIDEO) -> "모든 동영상"
        else -> ALL_NAME
    }

    /** 앱이 사진·동영상을 읽을 수 있는 범위. partial 은 Android 14+ «선택한 사진·동영상만 허용» */
    enum class Access(val wire: String) { FULL("full"), PARTIAL("partial"), NONE("none") }

    /**
     * api: SDK_INT. images: READ_MEDIA_IMAGES, videos: READ_MEDIA_VIDEO, selected: READ_MEDIA_VISUAL_USER_SELECTED,
     * legacy: READ_EXTERNAL_STORAGE(Android 12 이하). Android 14+ 에서 «선택한 사진만»을 고르면
     * READ_MEDIA_IMAGES·READ_MEDIA_VIDEO 는 거절, VISUAL_USER_SELECTED 만 허용 상태가 된다.
     */
    fun access(api: Int, images: Boolean, selected: Boolean, legacy: Boolean, videos: Boolean = false): Access = when {
        api >= 33 && (images || videos) -> Access.FULL
        api >= 34 && selected -> Access.PARTIAL
        api < 33 && legacy -> Access.FULL
        else -> Access.NONE
    }

    /**
     * 지금 권한으로 읽을 수 있는 종류. Android 13+ 는 사진·동영상 권한이 따로이고, 14+ 의 «선택한 항목만»은
     * 고른 사진과 동영상을 둘 다 보여 준다. Android 12 이하는 저장소 읽기 하나로 둘 다 읽는다.
     */
    fun readable(api: Int, images: Boolean, videos: Boolean, selected: Boolean, legacy: Boolean): Set<Kind> {
        if (api < 33) return if (legacy) BOTH else emptySet()
        val out = LinkedHashSet<Kind>()
        if (images || (api >= 34 && selected)) out += Kind.PHOTO
        if (videos || (api >= 34 && selected)) out += Kind.VIDEO
        return out
    }

    /** Android 버전에 맞춰 요청할 권한 이름 */
    fun permissionsFor(api: Int): List<String> = when {
        api >= 34 -> listOf("android.permission.READ_MEDIA_IMAGES", "android.permission.READ_MEDIA_VIDEO",
            "android.permission.READ_MEDIA_VISUAL_USER_SELECTED")
        api >= 33 -> listOf("android.permission.READ_MEDIA_IMAGES", "android.permission.READ_MEDIA_VIDEO")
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

    /** 정렬 순서(최근 것 먼저, 같은 초면 id 가 큰 것 먼저)로 비교한다. SORT 와 같은 순서 */
    private val NEWEST_FIRST: Comparator<Pair<Long, Long>> =
        compareByDescending<Pair<Long, Long>> { it.first }.thenByDescending { it.second }

    /**
     * 사진 모음과 동영상 모음에서 같은 조건으로 따로 읽은 쪽들을 하나로 합친다. 각 목록은 SORT 순이고 limit 개 이하다.
     * 합친 뒤 SORT 순으로 limit 개만 남긴다. 각 모음에서 limit 개씩 읽었으므로 빠지는 항목이 없다.
     */
    fun merge(lists: List<List<PhotoItem>>, limit: Int): List<PhotoItem> =
        lists.flatten().sortedWith(compareBy(NEWEST_FIRST) { it.addedSec to (it.id.toLongOrNull() ?: 0L) }).take(limit)

    /**
     * 앨범 목록. 맨 앞은 «전체», 그다음은 최근에 항목이 들어온 앨범 순. 같은 폴더의 사진과 동영상은 BUCKET_ID 가 같아
     * 한 앨범으로 센다. cover 는 그 앨범의 가장 최근 항목 id.
     */
    fun buildAlbums(rows: List<AlbumRow>, kinds: Set<Kind>): List<PhotoAlbum> {
        val sorted = rows.sortedWith(compareBy(NEWEST_FIRST) { it.addedSec to it.id })
        data class B(val name: String, var count: Int, val cover: String)
        val buckets = LinkedHashMap<String, B>()
        for (r in sorted) {
            val b = r.bucket ?: continue
            buckets.getOrPut(b) { B(r.bucketName ?: "기타", 0, r.id.toString()) }.count++
        }
        return listOf(PhotoAlbum(ALL, allName(kinds), sorted.size, sorted.firstOrNull()?.id?.toString())) +
            buckets.map { (id, b) -> PhotoAlbum(id, b.name, b.count, b.cover) }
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
        data class Albums(val kinds: Set<Kind> = BOTH) : Route()
        data class Page(val album: String, val cursor: Cursor?, val limit: Int, val kinds: Set<Kind> = BOTH) : Route()
        data class Thumb(val id: String) : Route()
        data class Original(val id: String) : Route()
    }

    /**
     * 경로(쿼리 포함)를 읽는다. 형식이 틀리면 null(400 bad request).
     *   /photos/albums[?kind=photo|video|all]
     *   /photos?album=all&kind=photo|video|all&cursor=<초.id>&limit=<1..200>   (kind 를 빼면 all)
     *   /photos/<id>/thumb
     *   /photos/<id>
     */
    fun route(pathWithQuery: String): Route? {
        val path = pathWithQuery.substringBefore('?')
        val qs = pathWithQuery.substringAfter('?', "")
        if (path == "/photos/albums") {
            val p = query(qs, setOf("kind")) ?: return null
            return Route.Albums(kindFilter(p["kind"]) ?: return null)
        }
        if (path == "/photos") {
            val p = query(qs, setOf("album", "kind", "cursor", "limit")) ?: return null
            val kinds = kindFilter(p["kind"]) ?: return null
            val album = p["album"] ?: ALL
            if (!validAlbum(album)) return null
            val cursor = p["cursor"]?.let { decodeCursor(it) ?: return null }
            val limit = p["limit"]?.let { it.toIntOrNull() ?: return null } ?: DEFAULT_LIMIT
            if (limit !in 1..MAX_LIMIT) return null
            return Route.Page(album, cursor, limit, kinds)
        }
        if (!path.startsWith("/photos/") || qs.isNotEmpty()) return null
        val rest = path.removePrefix("/photos/").split('/')
        return when {
            rest.size == 1 && validId(rest[0]) -> Route.Original(rest[0])
            rest.size == 2 && rest[1] == "thumb" && validId(rest[0]) -> Route.Thumb(rest[0])
            else -> null
        }
    }

    /** 쿼리 문자열 → 값. 모르는 키·같은 키 두 번·꼴이 틀린 것은 null */
    private fun query(qs: String, allowed: Set<String>): Map<String, String>? {
        val p = HashMap<String, String>()
        for (kv in qs.split('&')) {
            if (kv.isEmpty()) continue
            val i = kv.indexOf('=')
            if (i <= 0) return null
            val k = kv.substring(0, i)
            val v = try { URLDecoder.decode(kv.substring(i + 1), "UTF-8") } catch (_: Exception) { return null }
            if (k !in allowed || k in p) return null
            p[k] = v
        }
        return p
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
