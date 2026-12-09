package kr.joonlab.clipbridge

import kr.joonlab.clipbridge.extras.PhotoItem
import kr.joonlab.clipbridge.extras.Photos
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 사진 둘러보기 규칙(extras/Photos.kt). 권한 범위·경로·커서·조회 조건·썸네일 크기·Range */
class PhotosTest {

    @Test fun accessByApiAndPermission() {
        // Android 14+: 전체 허용, «선택한 사진만», 거절
        assertEquals(Photos.Access.FULL, Photos.access(34, images = true, selected = true, legacy = false))
        assertEquals(Photos.Access.PARTIAL, Photos.access(34, images = false, selected = true, legacy = false))
        assertEquals(Photos.Access.NONE, Photos.access(34, images = false, selected = false, legacy = false))
        // Android 13 에는 «선택한 사진만» 권한이 없다
        assertEquals(Photos.Access.NONE, Photos.access(33, images = false, selected = true, legacy = false))
        assertEquals(Photos.Access.FULL, Photos.access(33, images = true, selected = false, legacy = false))
        // Android 12 이하는 저장소 읽기 권한
        assertEquals(Photos.Access.FULL, Photos.access(30, images = false, selected = false, legacy = true))
        assertEquals(Photos.Access.NONE, Photos.access(32, images = true, selected = false, legacy = false))
    }

    @Test fun permissionsAskedOnlyForImages() {
        val all = (30..36).flatMap { Photos.permissionsFor(it) }.toSet()
        assertTrue(all.none { it.contains("VIDEO") || it.contains("AUDIO") })
        assertEquals(listOf("android.permission.READ_MEDIA_IMAGES", "android.permission.READ_MEDIA_VISUAL_USER_SELECTED"),
            Photos.permissionsFor(34))
        assertEquals(listOf("android.permission.READ_EXTERNAL_STORAGE"), Photos.permissionsFor(32))
        // 매니페스트에 같은 권한이 있고, 동영상·전화 권한은 없어야 한다
        val manifest = File("src/main/AndroidManifest.xml").readText()
        for (p in all) assertTrue("매니페스트에 $p", manifest.contains("\"$p\""))
        assertFalse(manifest.contains("READ_MEDIA_VIDEO"))
        assertTrue("READ_EXTERNAL_STORAGE 는 32 이하에만", Regex("""READ_EXTERNAL_STORAGE"\s+android:maxSdkVersion="32"""").containsMatchIn(manifest))
    }

    @Test fun routes() {
        assertEquals(Photos.Route.Albums, Photos.route("/photos/albums"))
        assertEquals(Photos.Route.Page(Photos.ALL, null, Photos.DEFAULT_LIMIT), Photos.route("/photos"))
        assertEquals(Photos.Route.Page("-17", Photos.Cursor(5, 9), 10), Photos.route("/photos?album=-17&cursor=5.9&limit=10"))
        assertEquals(Photos.Route.Thumb("42"), Photos.route("/photos/42/thumb"))
        assertEquals(Photos.Route.Original("42"), Photos.route("/photos/42"))
        val bad = listOf("/photos/albums?x=1", "/photos?limit=0", "/photos?limit=201", "/photos?limit=abc",
            "/photos?album=../x", "/photos?cursor=5", "/photos?cursor=a.b", "/photos?cursor=-1.2", "/photos?other=1",
            "/photos?album=all&album=-1", "/photos?x", "/photos/abc", "/photos/42/full", "/photos/42/thumb/x",
            "/photos/", "/photos/42?x=1", "/photos/99999999999999999999")
        for (b in bad) assertNull("받으면 안 되는 경로: $b", Photos.route(b))
    }

    @Test fun cursorRoundTripAndPaging() {
        val c = Photos.Cursor(1_700_000_000, 42)
        assertEquals(c, Photos.decodeCursor(Photos.encodeCursor(c)))
        fun item(id: Long, added: Long) = PhotoItem("$id", "a.jpg", "image/jpeg", added * 1000, 1, 1, 1, added)
        val full = listOf(item(9, 100), item(8, 100))
        assertEquals("100.8", Photos.nextCursor(full, 2))
        assertNull("덜 찼으면 끝", Photos.nextCursor(full.take(1), 2))
        assertNull(Photos.nextCursor(emptyList(), 2))
    }

    @Test fun selectionForAlbumAndCursor() {
        assertEquals("", Photos.selection(Photos.ALL, null).first)
        val (sel, args) = Photos.selection("-17", Photos.Cursor(100, 8))
        assertEquals("bucket_id = ? AND (date_added < ? OR (date_added = ? AND _id < ?))", sel)
        assertArrayEquals(arrayOf("-17", "100", "100", "8"), args)
        // 같은 초에 들어온 사진을 건너뛰지 않는다: (100,8) 다음은 (100,7), (99,9)
        val rows = listOf(100L to 9L, 100L to 8L, 100L to 7L, 99L to 9L)
        val after = rows.filter { (a, id) -> a < 100 || (a == 100L && id < 8) }
        assertEquals(listOf(100L to 7L, 99L to 9L), after)
        assertTrue(Photos.SORT.startsWith("date_added DESC, _id DESC"))
    }

    @Test fun thumbnailSizeAndRange() {
        assertEquals(256 to 192, Photos.fit(4000, 3000))
        assertEquals(115 to 256, Photos.fit(1080, 2400))
        assertEquals(100 to 50, Photos.fit(100, 50))
        assertEquals(256 to 1, Photos.fit(10000, 10))
        assertEquals(10L, Photos.rangeStart("bytes=10-"))
        assertEquals(0L, Photos.rangeStart(" bytes=0- "))
        assertNull(Photos.rangeStart(null))
        assertNull("끝을 정한 Range 는 받지 않고 처음부터 준다", Photos.rangeStart("bytes=10-20"))
        assertNull(Photos.rangeStart("bytes=-5"))
        assertEquals(416, Photos.status("bad range"))
        assertEquals(503, Photos.status("no_access"))
    }
}
