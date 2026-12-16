package kr.joonlab.clipbridge.core

import kr.joonlab.clipbridge.extras.BatteryState
import kr.joonlab.clipbridge.extras.CallInfo
import kr.joonlab.clipbridge.extras.Calls
import kr.joonlab.clipbridge.extras.Media
import kr.joonlab.clipbridge.extras.MediaInfo
import kr.joonlab.clipbridge.extras.PhotoAlbum
import kr.joonlab.clipbridge.extras.PhotoItem
import kr.joonlab.clipbridge.extras.Photos
import kr.joonlab.clipbridge.wire.PhoneApi
import org.json.JSONArray
import java.io.File
import java.io.InputStream

/**
 * 폰 수신 서버(PhoneHttpCore)가 폰에 시키는 일. 클립보드·MediaStore·알림·통화·SMS 처럼 Android 가 있어야
 * 되는 동작만 여기로 모았다. 앱에서는 ClipServerService 가 실제 구현을 주고, JVM 테스트(PhoneHttpCoreTest·
 * PhoneCoreE2ETest)는 가짜를 준다. 이 파일과 PhoneHttpCore.kt 는 android.* 를 import 하지 않는다.
 */
interface PhoneBackend {
    // ── 상태(GET /health 는 토큰이 맞을 때만 이 값을 준다) ───────────────
    fun deviceModel(): String
    fun boundTo(): String
    fun canOpenDirectly(): Boolean
    fun canSendSms(): Boolean
    fun canReadSms(): Boolean
    /** «전화 걸기»(CALL_PHONE) 권한. 없으면 /call/dial 이 다이얼러로 폴백한다 */
    fun canCall(): Boolean

    // ── 클립보드·열기 ─────────────────────────────────────────────────
    fun setClipboard(text: String): Boolean
    fun setClipboardImage(png: ByteArray): Boolean
    /** (앱을 바로 띄웠는지, 메시지) */
    fun openLink(text: String): Pair<Boolean, String>

    // ── 파일 ────────────────────────────────────────────────────────
    /** 받은 파일을 「다운로드」에 넣는다. (성공여부, 저장된 이름 또는 오류) */
    fun saveDownload(name: String, mime: String, input: InputStream, expected: Long): Pair<Boolean, String>
    /** 맥에서 받아 오는 중인 .part 파일을 둘 폴더(앱 캐시) */
    fun partsDir(): File
    /** 페어링한 맥 주소(http://host:port). 페어링 전이면 NotPairedException */
    fun macBase(): String
    /**
     * 이번 /fetch 에서 받을 최대 바이트. 앱은 끝까지(Long.MAX_VALUE). E2E 의 가짜 구현만 줄여서
     * 망이 끊긴 것과 같은 상태(504)를 만들고, 맥이 다시 부를 때 이어 받는지 본다.
     */
    fun fetchBudget(id: String): Long = Long.MAX_VALUE

    // ── 알림·통화 ─────────────────────────────────────────────────────
    /** 맥 알림에서 한 답장·버튼·닫기. 성공이면 null, 실패면 error 코드 */
    fun notifyCommand(cmd: PhoneApi.NotifyCommand): String?
    /** 폰이 잠겨 있는지(/notify/open 응답의 locked) */
    fun phoneLocked(): Boolean
    fun callListener(): Boolean
    fun currentCalls(): List<CallInfo>
    /** 받기·거절·끊기. 성공이면 null, 실패면 error 코드 */
    fun callAction(key: String, action: Calls.Action): String?
    /** 맥에서 건 전화. 권한이 있으면 바로 걸고(mode=call), 없으면 다이얼러에 번호만 채운다(mode=dial) */
    fun dial(number: String): Calls.DialResult

    // ── 배터리·벨·미디어·SMS·사진 ────────────────────────────────────
    fun battery(): BatteryState?
    /** (울리는 중인지, 남은 초) */
    fun ringStatus(): Pair<Boolean, Int>
    /** 울리기 시작하고 남은 초를 돌려준다 */
    fun ringStart(seconds: Int): Int
    fun ringStop()
    /** (알림 접근이 있는지, 세션 목록) */
    fun mediaList(): Pair<Boolean, List<MediaInfo>>
    fun mediaCommand(action: Media.Action, pkg: String?): MediaOutcome
    fun smsQuery(limit: Int, q: String?, with: String?): JSONArray
    /** (성공여부, 메시지) */
    fun smsSend(to: String, text: String): Pair<Boolean, String>
    fun photoAccess(): Photos.Access
    /** 지금 권한으로 읽을 수 있는 종류(사진·동영상). 응답의 readable */
    fun photoReadable(): Set<Photos.Kind>
    fun photoAlbums(kinds: Set<Photos.Kind>): List<PhotoAlbum>
    fun photoPage(album: String, cursor: Photos.Cursor?, limit: Int, kinds: Set<Photos.Kind>): List<PhotoItem>
    fun photoThumbnail(id: String): ByteArray?
    fun photoOriginal(id: String): PhotoOriginal?

    // ── 기록 ────────────────────────────────────────────────────────
    /** 받은 것 한 줄(상주 알림의 «마지막:»). 내용 전체를 넘기지 않는다 */
    fun received(summary: String)
    fun info(msg: String)
    fun warn(msg: String)
}

/** 미디어 명령 결과 */
sealed class MediaOutcome {
    data class Ok(val pkg: String, val action: Media.Action) : MediaOutcome()
    data class Fail(val code: String) : MediaOutcome()
}

/** 사진 원본 한 장. open 은 열 때마다 새 스트림(못 열면 null) */
class PhotoOriginal(val name: String, val mime: String, val size: Long, val open: () -> InputStream?)
