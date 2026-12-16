package kr.joonlab.clipbridge

import kr.joonlab.clipbridge.core.MediaOutcome
import kr.joonlab.clipbridge.core.PhoneBackend
import kr.joonlab.clipbridge.core.PhotoOriginal
import kr.joonlab.clipbridge.extras.BatteryState
import kr.joonlab.clipbridge.extras.CallInfo
import kr.joonlab.clipbridge.extras.Calls
import kr.joonlab.clipbridge.extras.Media
import kr.joonlab.clipbridge.extras.MediaInfo
import kr.joonlab.clipbridge.extras.AlbumRow
import kr.joonlab.clipbridge.extras.PhotoAlbum
import kr.joonlab.clipbridge.extras.PhotoItem
import kr.joonlab.clipbridge.extras.Photos
import kr.joonlab.clipbridge.wire.PhoneApi
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.CopyOnWriteArrayList

/**
 * JVM 테스트용 PhoneBackend. 폰 클립보드·「다운로드」·알림·통화 대신 메모리(와 journal 폴더)에 남긴다.
 *
 * journal 이 있으면 scripts/e2e.sh 가 바깥에서 확인할 수 있게 파일로도 쓴다:
 *   clipboard.txt · clipboard.png  마지막으로 받은 클립보드
 *   downloads/<이름>               「다운로드」에 넣은 파일
 *   events.jsonl                  한 줄에 하나(종류와 요약. 답장 글 같은 내용도 시험 값이라 그대로 쓴다)
 */
class FakePhoneBackend(private val journal: File? = null, private val parts: File) : PhoneBackend {

    val clips = CopyOnWriteArrayList<String>()
    val images = CopyOnWriteArrayList<ByteArray>()
    val opened = CopyOnWriteArrayList<String>()
    val saved = CopyOnWriteArrayList<Pair<String, ByteArray>>()
    val notifyCommands = CopyOnWriteArrayList<PhoneApi.NotifyCommand>()
    val callActions = CopyOnWriteArrayList<Pair<String, Calls.Action>>()
    val received = CopyOnWriteArrayList<String>()
    val warnings = CopyOnWriteArrayList<String>()

    /** 페어링한 맥 주소. null 이면 페어링 전 */
    @Volatile var mac: String? = null
    /** 첫 /fetch 만 이만큼 받고 끊긴 것처럼 한다(null 이면 끝까지) */
    @Volatile var cutFirstFetchAt: Long? = null
    /** 지금 폰에 떠 있는 통화 key. 없는 key 로 온 통화 명령은 gone */
    val liveCalls: MutableSet<String> = java.util.Collections.synchronizedSet(mutableSetOf())
    /** 사진·동영상 원본(아이디 → 바이트). 비어 있으면 접근 없음 */
    val photos = linkedMapOf<String, ByteArray>()
    /** 목록에 보일 항목(사진·동영상 섞어서). 원본 이름·MIME 도 여기서 찾는다 */
    val photoItems: MutableList<PhotoItem> = java.util.Collections.synchronizedList(mutableListOf())
    /** 지금 권한으로 읽을 수 있는 종류 */
    @Volatile var readable: Set<Photos.Kind> = Photos.BOTH

    init {
        journal?.let { File(it, "downloads").mkdirs() }
    }

    private fun event(kind: String, fill: JSONObject.() -> Unit = {}) {
        val dir = journal ?: return
        val line = JSONObject().put("kind", kind).apply(fill).toString()
        synchronized(this) { File(dir, "events.jsonl").appendText(line + "\n") }
    }

    override fun deviceModel() = "E2E 폰"
    override fun boundTo() = "127.0.0.1:0"
    override fun canOpenDirectly() = false
    override fun canSendSms() = false
    override fun canReadSms() = false
    /** 시험에서 바꿔 «전화 걸기» 권한이 있을 때·없을 때를 본다 */
    @Volatile var callPermission = false
    override fun canCall() = callPermission

    override fun setClipboard(text: String): Boolean {
        clips += text
        journal?.let { File(it, "clipboard.txt").writeText(text) }
        event("clip") { put("chars", text.length) }
        return true
    }

    override fun setClipboardImage(png: ByteArray): Boolean {
        images += png
        journal?.let { File(it, "clipboard.png").writeBytes(png) }
        event("clip-image") { put("bytes", png.size) }
        return true
    }

    override fun openLink(text: String): Pair<Boolean, String> {
        opened += text
        event("open")
        return false to "브라우저로 열었어요"
    }

    override fun saveDownload(name: String, mime: String, input: InputStream, expected: Long): Pair<Boolean, String> {
        val buf = ByteArray(expected.toInt())
        var n = 0
        while (n < buf.size) {
            val r = input.read(buf, n, buf.size - n)
            if (r < 0) break
            n += r
        }
        if (n.toLong() != expected) return false to "짧게 끝남 ($n/$expected)"
        val safe = name.substringAfterLast('/').ifEmpty { "mac-file" }
        saved += safe to buf
        journal?.let { File(File(it, "downloads"), safe).writeBytes(buf) }
        event("saved") { put("name", safe); put("bytes", expected) }
        return true to safe
    }

    override fun partsDir() = parts
    override fun macBase() = mac ?: throw NotPairedException()

    private var fetches = 0
    override fun fetchBudget(id: String): Long = synchronized(this) {
        fetches++
        val cut = cutFirstFetchAt
        val budget = if (fetches == 1 && cut != null) cut else Long.MAX_VALUE
        event("fetch") { put("n", fetches); put("budget", if (budget == Long.MAX_VALUE) JSONObject.NULL else budget) }
        budget
    }

    override fun notifyCommand(cmd: PhoneApi.NotifyCommand): String? {
        notifyCommands += cmd
        event("notify") {
            put("key", cmd.key)
            when (cmd) {
                is PhoneApi.NotifyCommand.Reply -> put("do", "reply").put("text", cmd.text)
                is PhoneApi.NotifyCommand.Action -> put("do", "action").put("index", cmd.index)
                is PhoneApi.NotifyCommand.Dismiss -> put("do", "dismiss")
                is PhoneApi.NotifyCommand.Open -> put("do", "open")
            }
        }
        if (cmd is PhoneApi.NotifyCommand.Open && cmd.key in noIntentKeys) return "no_intent"
        return null
    }

    /** /notify/open 응답의 locked 값 */
    @Volatile var locked = false
    /** 열 화면(contentIntent)이 없는 알림 key */
    val noIntentKeys: MutableSet<String> = java.util.Collections.synchronizedSet(mutableSetOf())
    override fun phoneLocked() = locked

    override fun callListener() = true
    override fun currentCalls(): List<CallInfo> = emptyList()
    override fun callAction(key: String, action: Calls.Action): String? {
        if (key !in liveCalls) return "gone"
        callActions += key to action
        event("call") { put("key", key); put("action", action.wire) }
        return null
    }
    override fun dial(number: String): Calls.DialResult {
        val mode = Calls.dialMode(callPermission)
        return Calls.DialResult(false, mode, if (mode == Calls.DialMode.CALL) "전화를 걸었어요" else "다이얼러를 열었어요")
    }

    override fun battery(): BatteryState? = BatteryState(50, true, "usb", 30.0)
    override fun ringStatus() = false to 0
    override fun ringStart(seconds: Int) = seconds
    override fun ringStop() {}
    override fun mediaList(): Pair<Boolean, List<MediaInfo>> = false to emptyList()
    override fun mediaCommand(action: Media.Action, pkg: String?): MediaOutcome =
        MediaOutcome.Fail(Media.Failure.NO_ACCESS.code)
    override fun smsQuery(limit: Int, q: String?, with: String?) = JSONArray()
    override fun smsSend(to: String, text: String) = false to "권한 없음"
    override fun photoAccess() = if (photos.isEmpty()) Photos.Access.NONE else Photos.Access.FULL
    override fun photoReadable() = readable
    override fun photoAlbums(kinds: Set<Photos.Kind>): List<PhotoAlbum> =
        Photos.buildAlbums(photoItems.filter { it.kind in kinds && it.kind in readable }
            .map { AlbumRow(it.id.toLong(), it.addedSec, "1", "가짜 앨범") }, kinds)
    /** 앱처럼 종류별로 따로 «조회»(정렬·커서·limit)한 뒤 Photos.merge 로 합친다 */
    override fun photoPage(album: String, cursor: Photos.Cursor?, limit: Int, kinds: Set<Photos.Kind>): List<PhotoItem> {
        val snapshot = synchronized(photoItems) { photoItems.toList() }
        return Photos.merge(kinds.filter { it in readable }.map { k ->
            snapshot.filter { it.kind == k }
                .filter { cursor == null || it.addedSec < cursor.addedSec ||
                    (it.addedSec == cursor.addedSec && it.id.toLong() < cursor.id) }
                .sortedWith(compareByDescending<PhotoItem> { it.addedSec }.thenByDescending { it.id.toLong() })
                .take(limit)
        }, limit)
    }
    override fun photoThumbnail(id: String): ByteArray? = null
    override fun photoOriginal(id: String): PhotoOriginal? {
        val b = photos[id] ?: return null
        val item = synchronized(photoItems) { photoItems.firstOrNull { it.id == id } }
        return PhotoOriginal(item?.name ?: "$id.jpg", item?.mime ?: "image/jpeg", b.size.toLong()) { ByteArrayInputStream(b) }
    }

    override fun received(summary: String) { received += summary }
    override fun info(msg: String) {}
    override fun warn(msg: String) { warnings += msg }
}
