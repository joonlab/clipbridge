package kr.joonlab.clipbridge

import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.util.Size
import kr.joonlab.clipbridge.extras.AlbumRow
import kr.joonlab.clipbridge.extras.PhotoAlbum
import kr.joonlab.clipbridge.extras.PhotoItem
import kr.joonlab.clipbridge.extras.Photos
import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * 폰 사진·동영상(MediaStore Images·Video)을 맥에서 둘러보게 읽는다. 폰 수신 서버 스레드에서 부른다(막히는 호출).
 *
 * 권한: Android 13+ READ_MEDIA_IMAGES(사진)·READ_MEDIA_VIDEO(동영상), Android 14+ 에서 «선택한 사진만»을 고르면
 * READ_MEDIA_VISUAL_USER_SELECTED 로 고른 사진·동영상만 보인다(MediaStore 가 알아서 거른다). Android 12 이하는 READ_EXTERNAL_STORAGE.
 * 권한이 없으면 조회가 SecurityException 을 내거나 빈 결과를 준다. 둘 다 «없음»으로 다룬다.
 *
 * 사진과 동영상은 모음이 따로라 같은 조건(앨범·커서·limit)으로 각각 읽고 Photos.merge 로 합친다.
 * 정렬·커서·앨범 규칙은 extras/Photos.kt 에 있다. 구조는 Unison(MIT) PhotoLibrary 를 참고했다(NOTICE).
 */
object PhotoLibrary {
    private val IMAGES = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
    private val VIDEOS = MediaStore.Video.Media.EXTERNAL_CONTENT_URI

    private fun collection(k: Photos.Kind) = if (k == Photos.Kind.VIDEO) VIDEOS else IMAGES

    private fun has(ctx: Context, p: String) = ctx.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    fun access(ctx: Context): Photos.Access {
        val api = Build.VERSION.SDK_INT
        return Photos.access(
            api = api,
            images = api >= 33 && has(ctx, "android.permission.READ_MEDIA_IMAGES"),
            selected = api >= 34 && has(ctx, "android.permission.READ_MEDIA_VISUAL_USER_SELECTED"),
            legacy = api < 33 && has(ctx, "android.permission.READ_EXTERNAL_STORAGE"),
            videos = api >= 33 && has(ctx, "android.permission.READ_MEDIA_VIDEO"),
        )
    }

    /** 지금 권한으로 읽을 수 있는 종류(응답의 readable) */
    fun readable(ctx: Context): Set<Photos.Kind> {
        val api = Build.VERSION.SDK_INT
        return Photos.readable(
            api = api,
            images = api >= 33 && has(ctx, "android.permission.READ_MEDIA_IMAGES"),
            videos = api >= 33 && has(ctx, "android.permission.READ_MEDIA_VIDEO"),
            selected = api >= 34 && has(ctx, "android.permission.READ_MEDIA_VISUAL_USER_SELECTED"),
            legacy = api < 33 && has(ctx, "android.permission.READ_EXTERNAL_STORAGE"),
        )
    }

    /** 맨 앞은 «전체», 그다음은 최근에 항목이 들어온 앨범 순(사진·동영상을 한 앨범으로 센다) */
    fun albums(ctx: Context, kinds: Set<Photos.Kind>): List<PhotoAlbum> {
        val rows = ArrayList<AlbumRow>()
        val projection = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.MediaColumns.BUCKET_ID, MediaStore.MediaColumns.BUCKET_DISPLAY_NAME)
        for (k in kinds) {
            query(ctx, collection(k), projection, "", emptyArray(), null)?.use { c ->
                while (c.moveToNext()) {
                    rows += AlbumRow(c.getLong(0), c.getLong(1),
                        if (c.isNull(2)) null else c.getLong(2).toString(), c.getString(3))
                }
            }
        }
        return Photos.buildAlbums(rows, kinds)
    }

    fun page(ctx: Context, album: String, cursor: Photos.Cursor?, limit: Int, kinds: Set<Photos.Kind>): List<PhotoItem> {
        val (selection, args) = Photos.selection(album, cursor)
        return Photos.merge(kinds.map { k -> pageOf(ctx, k, selection, args, limit) }, limit)
    }

    private fun pageOf(ctx: Context, k: Photos.Kind, selection: String, args: Array<String>, limit: Int): List<PhotoItem> {
        val video = k == Photos.Kind.VIDEO
        val projection = arrayOf(
            MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.DATE_TAKEN, MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.WIDTH,
            MediaStore.MediaColumns.HEIGHT, MediaStore.MediaColumns.DATE_ADDED, MediaStore.MediaColumns.DURATION,
        )
        val out = ArrayList<PhotoItem>()
        query(ctx, collection(k), projection, selection, args, limit)?.use { c ->
            // 예전 MediaProvider 는 QUERY_ARG_LIMIT 을 무시할 수 있어 여기서도 자른다
            while (out.size < limit && c.moveToNext()) {
                val id = c.getLong(0)
                val added = c.getLong(7)
                val taken = c.getLong(3).takeIf { it > 0 } ?: (added * 1000)
                val duration = if (video && !c.isNull(8)) c.getLong(8).takeIf { it > 0 } else null
                out += PhotoItem(id.toString(), c.getString(1) ?: (if (video) "$id.mp4" else "$id.jpg"),
                    c.getString(2) ?: (if (video) "video/mp4" else "image/jpeg"),
                    taken, c.getLong(4), c.getInt(5), c.getInt(6), added, k, duration)
            }
        }
        return out
    }

    /** 긴 변 256px JPEG(동영상은 대표 장면). 없거나 지금 권한으로 보이지 않으면 null */
    fun thumbnail(ctx: Context, id: String): ByteArray? {
        val item = lookup(ctx, id) ?: return null
        return try {
            val bmp = ctx.contentResolver.loadThumbnail(item.uri, Size(Photos.THUMB_PX, Photos.THUMB_PX), null)
            val (w, h) = Photos.fit(bmp.width, bmp.height)
            val scaled = if (w == bmp.width && h == bmp.height) bmp else Bitmap.createScaledBitmap(bmp, w, h, true)
            ByteArrayOutputStream().use { out ->
                scaled.compress(Bitmap.CompressFormat.JPEG, Photos.THUMB_QUALITY, out)
                if (scaled !== bmp) scaled.recycle()
                bmp.recycle()
                out.toByteArray()
            }
        } catch (_: Exception) { null }
    }

    class Original(val name: String, val mime: String, val size: Long, val open: () -> InputStream?)

    fun original(ctx: Context, id: String): Original? {
        val item = lookup(ctx, id) ?: return null
        return Original(item.name, item.mime, item.size) { ctx.contentResolver.openInputStream(item.uri) }
    }

    private class Item(val uri: android.net.Uri, val name: String, val size: Long, val mime: String)

    /** id 로 사진 모음을 먼저, 없으면 동영상 모음을 찾는다(두 모음의 id 는 겹치지 않는다) */
    private fun lookup(ctx: Context, id: String): Item? {
        if (!Photos.validId(id)) return null
        val projection = arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.MIME_TYPE)
        for (k in Photos.BOTH) {
            val base = collection(k)
            val video = k == Photos.Kind.VIDEO
            val hit = query(ctx, base, projection, "${MediaStore.MediaColumns._ID} = ?", arrayOf(id), 1)?.use { c ->
                if (!c.moveToFirst()) return@use null
                Item(ContentUris.withAppendedId(base, id.toLong()), c.getString(0) ?: (if (video) "$id.mp4" else "$id.jpg"),
                    c.getLong(1), c.getString(2) ?: (if (video) "video/mp4" else "image/jpeg"))
            }
            if (hit != null) return hit
        }
        return null
    }

    private fun query(ctx: Context, uri: android.net.Uri, projection: Array<String>, selection: String,
                      args: Array<String>, limit: Int?) = try {
        val bundle = Bundle().apply {
            if (selection.isNotEmpty()) {
                putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection)
                putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, args)
            }
            putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, Photos.SORT)
            if (limit != null) putInt(ContentResolver.QUERY_ARG_LIMIT, limit)
        }
        ctx.contentResolver.query(uri, projection, bundle, null)
    } catch (_: SecurityException) { null } catch (_: IllegalArgumentException) { null }
}
