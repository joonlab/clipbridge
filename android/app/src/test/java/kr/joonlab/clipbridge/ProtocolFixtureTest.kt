package kr.joonlab.clipbridge

import kr.joonlab.clipbridge.extras.BatteryState
import kr.joonlab.clipbridge.extras.CallInfo
import kr.joonlab.clipbridge.extras.Calls
import kr.joonlab.clipbridge.extras.Media
import kr.joonlab.clipbridge.extras.MediaInfo
import kr.joonlab.clipbridge.extras.PhotoAlbum
import kr.joonlab.clipbridge.extras.PhotoItem
import kr.joonlab.clipbridge.extras.Photos
import kr.joonlab.clipbridge.extras.Ring
import kr.joonlab.clipbridge.extras.RingSession
import kr.joonlab.clipbridge.notify.NotifyActions
import kr.joonlab.clipbridge.wire.FileTransfer
import kr.joonlab.clipbridge.wire.MacApi
import kr.joonlab.clipbridge.wire.PhoneApi
import kr.joonlab.clipbridge.wire.UrlPick
import kr.joonlab.clipbridge.wire.WireRequest
import kr.joonlab.clipbridge.wire.WireResponse
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * 프로토콜 계약 테스트(폰 앱 쪽). protocol/fixtures 폴더의 json 을 읽어 wire/ 코드와 맞춘다.
 * 맥 쪽은 server/tests/test_protocol_fixtures.py 가 같은 파일을 읽는다. 규칙은 protocol/PROTOCOL.md.
 *
 * - server=mac, client=phone-app: MacApi 가 만든 요청이 fixture 요청과 같고, fixture 응답을 MacApi 가 읽어 낸다.
 * - server=phone: fixture 요청을 PhoneApi 로 읽고, PhoneApi 가 만든 응답이 fixture 응답과 맞는다.
 * - fixture 를 새로 넣으면 아래 표(macCases·phoneCases)에 처리를 넣어야 통과한다.
 * - ClipServerService 의 경로마다 phone fixture 가 있어야 한다.
 *
 * Gradle 단위 테스트의 작업 폴더는 android/app 이다.
 */
class ProtocolFixtureTest {

    private val dir = File("../../protocol/fixtures")
    private val KEY = "0|com.example.chat|7|null|10001"
    private val token = "k".repeat(43)

    private val fixtures: Map<String, JSONObject> by lazy {
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".json") }?.sortedBy { it.name }.orEmpty()
        assertTrue("fixture 를 못 찾았다: ${dir.absolutePath}", files.size > 10)
        files.map { JSONObject(it.readText()) }.filter { it.has("request") }.associateBy { it.getString("id") }
    }

    // ── 맥 clipd (폰 앱이 보내는 요청) ─────────────────────────────────────

    private val macCases: Map<String, (JSONObject) -> Unit> = mapOf(
        "mac.health.anon" to { fx ->
            assertRequest(fx, MacApi.health(null))
            val h = MacApi.parseHealth(sampleBody(fx))
            assertTrue(h.ok); assertNull(h.host)
        },
        "mac.health.auth" to { fx ->
            assertRequest(fx, MacApi.health(token))
            assertEquals("sample", MacApi.parseHealth(sampleBody(fx)).host)
        },
        "mac.watch.get" to { fx ->
            assertRequest(fx, MacApi.watch(token))
            val w = MacApi.parseWatch(sampleBody(fx))
            assertTrue(w.on); assertNull("phone_reachable null 은 «모름»", w.phoneReachable)
            assertEquals(false, MacApi.parseWatch("""{"ok":true,"watch":true,"phone":"x","phone_reachable":false}""").phoneReachable)
        },
        "mac.clip.post.text" to { fx ->
            val text = fx.req().getJSONObject("body").getString("text")
            assertRequest(fx, MacApi.clipPost(token, text))
            val r = MacApi.parseClipReply(sampleBody(fx))
            assertTrue(r.ok); assertEquals(fx.resJson().getInt("chars"), r.chars)
        },
        "mac.clip.get" to { fx ->
            assertRequest(fx, MacApi.clipGet(token))
            assertEquals(fx.resJson().getString("text"), MacApi.parseClipText(sampleBody(fx)).text)
        },
        "mac.file.post" to { fx ->
            val name = fx.getJSONObject("effect").getJSONObject("inbox_file").getString("name")
            val body = fx.req().getJSONObject("body").getString("text").toByteArray(Charsets.UTF_8)
            assertRequest(fx, MacApi.filePost(token, name, body))
            val r = MacApi.parseFileReply(sampleBody(fx))
            assertTrue(r.ok); assertEquals(name, r.saved); assertEquals(body.size.toLong(), r.bytes)
        },
        "mac.notify.post" to { fx ->
            val n = notice(fx)
            assertTrue(n.actions.isEmpty()); assertFalse(n.reply)
            assertRequest(fx, MacApi.notifyPost(token, n))
            assertTrue(MacApi.parseNotifyReply(sampleBody(fx)).shown)
        },
        "mac.notify.post.actions" to { fx ->
            val n = notice(fx)
            assertTrue(n.reply); assertEquals(listOf(1, 2), n.actions.map { it.index })
            assertRequest(fx, MacApi.notifyPost(token, n))
            // 폰이 실제로 고르는 규칙(NotifyActions)으로 만든 버튼이 표본과 같아야 한다
            val s = NotifyActions.summarize(listOf(
                NotifyActions.ActionInfo("답장", listOf(NotifyActions.InputInfo("reply", true))),
                NotifyActions.ActionInfo(n.actions[0].title, emptyList()),
                NotifyActions.ActionInfo(n.actions[1].title, emptyList())))
            assertEquals(n.actions, s.buttons.map { MacApi.NoticeAction(it.index, it.title) })
            assertEquals(n.reply, s.replyIndex != null)
            assertTrue(MacApi.parseNotifyReply(sampleBody(fx)).shown)
        },
        "mac.notify-removed.post" to { fx ->
            val key = fx.req().getJSONObject("body").getJSONObject("json").getString("key")
            assertRequest(fx, MacApi.notifyRemovedPost(token, key))
            val r = MacApi.parseNotifyRemoved(sampleBody(fx))
            assertTrue(r.ok); assertTrue(r.closed)
        },
        "mac.pair.code" to { fx ->
            val j = fx.req().getJSONObject("body").getJSONObject("json")
            assertRequest(fx, MacApi.pairPost(j.getString("code"), j.getString("name")))
            val r = MacApi.parsePair(sampleBody(fx))
            assertTrue(r.ok); assertNotNull(r.deviceId)
            assertEquals(fx.getJSONObject("effect").getString("device_token"), r.token)
            assertTrue("맥이 준 토큰이 PairUri.validToken 을 통과해야 한다", PairUri.validToken(r.token!!))
        },
        "mac.pair.bad-code" to { fx ->
            val j = fx.req().getJSONObject("body").getJSONObject("json")
            assertRequest(fx, MacApi.pairPost(j.getString("code"), j.getString("name")))
            val r = MacApi.parsePair(sampleBody(fx))
            assertFalse(r.ok); assertEquals("bad_code", r.error)
            assertNotEquals("화면 문구가 기본 문구로 빠진다", PairUri.reason("unknown-xyz").substringBefore("("),
                PairUri.reason(r.error!!).substringBefore("("))
        },
        "mac.error.forbidden" to { fx ->
            assertEquals("forbidden", MacApi.parseError(sampleBody(fx)))
        },
        // 이어받기 파일
        "mac.files.head" to { fx ->
            assertRequest(fx, MacApi.filesHead(token, fileId(fx)))
            assertEquals(15L, MacApi.uploadOffset(sampleResponse(fx)))
            assertNull(MacApi.uploadSaved(sampleResponse(fx)))
        },
        "mac.files.head.none" to { fx ->
            assertRequest(fx, MacApi.filesHead(token, fileId(fx)))
            assertNull(MacApi.uploadOffset(sampleResponse(fx)))
        },
        "mac.files.put.part" to { fx ->
            assertPut(fx)
            val r = MacApi.parseUpload(sampleBody(fx))
            assertTrue(r.ok); assertFalse(r.done); assertEquals(15L, r.offset)
        },
        "mac.files.put.done" to { fx ->
            assertPut(fx)
            val r = MacApi.parseUpload(sampleBody(fx))
            assertTrue(r.done); assertEquals(fileId(fx), r.sha256)
            assertEquals(fx.getJSONObject("effect").getJSONObject("inbox_file").getString("name"), r.saved)
            // 표본의 id 가 정말 그 내용의 SHA-256 인지
            val text = fx.getJSONObject("effect").getJSONObject("inbox_file").getString("text")
            assertEquals(fileId(fx), FileTransfer.sha256Hex(text.byteInputStream(Charsets.UTF_8)).first)
        },
        "mac.files.put.offset" to { fx ->
            assertPut(fx)
            val r = MacApi.parseUpload(sampleBody(fx))
            assertFalse(r.ok); assertEquals(15L, r.offset); assertEquals(15L, MacApi.uploadOffset(sampleResponse(fx)))
        },
        "mac.files.put.bad-hash" to { fx ->
            assertPut(fx)
            assertEquals("sha256 mismatch", MacApi.parseUpload(sampleBody(fx)).error)
        },
        "mac.files.get.range" to { fx ->
            assertRequest(fx, MacApi.filesGet(token, fileId(fx), 10))
            val h = sampleResponse(fx).headers
            assertEquals(fileId(fx), h["x-file-sha256"])
            assertTrue(h.getValue("content-range").startsWith("bytes 10-"))
            val all = fx.getJSONObject("setup").getJSONObject("offer").getString("text").toByteArray(Charsets.UTF_8)
            assertEquals(fileId(fx), FileTransfer.sha256Hex(all.inputStream()).first)
            assertEquals(String(all.copyOfRange(10, all.size), Charsets.UTF_8), fx.getJSONObject("response").getString("text"))
            assertEquals(MacApi.filesGet(token, fileId(fx), 0).headers.keys, setOf(MacApi.TOKEN_HEADER))
        },
        "mac.files.get.missing" to { fx ->
            assertRequest(fx, MacApi.filesGet(token, fileId(fx), 0))
            assertEquals("not found", MacApi.parseError(sampleBody(fx)))
        },
        // 클립보드 이미지
        "mac.clip-image.post" to { fx ->
            val png = bodyBytes(fx)
            assertTrue(MacApi.isPng(png))
            assertRequest(fx, MacApi.clipImagePost(token, png))
            assertEquals(png.size.toLong(), MacApi.parseClipImage(sampleBody(fx)).bytes)
        },
        "mac.clip-image.not-png" to { fx ->
            val body = bodyBytes(fx)
            assertFalse(MacApi.isPng(body))
            assertRequest(fx, MacApi.clipImagePost(token, body))
            assertFalse(MacApi.parseClipImage(sampleBody(fx)).ok)
        },
        // 맥에서 열기
        "mac.open.post" to { fx ->
            val url = fx.req().getJSONObject("body").getString("text")
            assertEquals(url, UrlPick.pick("표본 글 제목\n$url"))
            assertRequest(fx, MacApi.openPost(token, url))
            val r = MacApi.parseOpen(sampleBody(fx))
            assertTrue(r.ok); assertTrue(r.opened)
        },
        // 폰 배터리
        "mac.battery.post" to { fx ->
            val b = batteryOf(fx.req().getJSONObject("body").getJSONObject("json"))
            assertRequest(fx, MacApi.batteryPost(token, b))
            val r = MacApi.parseBattery(sampleBody(fx))
            assertTrue(r.ok); assertFalse(r.low)
        },
        "mac.battery.post.low" to { fx ->
            val b = batteryOf(fx.req().getJSONObject("body").getJSONObject("json"))
            assertNull("온도를 모르면 temp_c 는 null 로 보낸다", b.tempC)
            assertRequest(fx, MacApi.batteryPost(token, b))
            assertTrue(MacApi.parseBattery(sampleBody(fx)).low)
        },
        // 통화
        "mac.call.post.ringing" to { fx -> callMacCase(fx) },
        "mac.call.post.active" to { fx -> callMacCase(fx) },
        "mac.call.post.ended" to { fx -> callMacCase(fx) },
        "mac.call.post.bad" to { fx ->
            val j = fx.req().getJSONObject("body").getJSONObject("json")
            assertNull("앱은 이 상태를 만들지 않는다", Calls.State.of(j.getString("state")))
            assertFalse(MacApi.parseCall(sampleBody(fx)).ok)
        },
        "mac.open.bad-scheme" to { fx ->
            val url = fx.req().getJSONObject("body").getString("text")
            assertNull("앱은 맥에서 파일·코드를 여는 스킴을 고르지 않는다", UrlPick.pick(url))
            assertTrue(UrlPick.blocked(url.substringBefore(':')))
            assertRequest(fx, MacApi.openPost(token, url))
            assertEquals("blocked scheme", MacApi.parseOpen(sampleBody(fx)).error)
        },
        "mac.open.app-scheme" to { fx ->
            val url = fx.req().getJSONObject("body").getString("text")
            assertEquals("앱 주소는 http 주소가 없을 때 고른다", url, UrlPick.pick("회의 참가\n$url"))
            assertRequest(fx, MacApi.openPost(token, url))
            assertTrue(MacApi.parseOpen(sampleBody(fx)).opened)
        },
        "mac.open.scheme-not-allowed" to { fx ->
            val url = fx.req().getJSONObject("body").getString("text")
            assertEquals("폰은 막는 목록만 거르고 나머지는 맥이 정한다", url, UrlPick.pick(url))
            assertRequest(fx, MacApi.openPost(token, url))
            assertEquals("scheme not allowed", MacApi.parseOpen(sampleBody(fx)).error)
        },
    )

    // ── 폰 수신 서버(맥이 보내는 요청) ───────────────────────────────────────

    private val phoneCases: Map<String, (JSONObject) -> Unit> = mapOf(
        "phone.health.anon" to { fx -> assertReply(fx, """{"ok":true}""") },
        "phone.health.auth" to { fx -> assertReply(fx, PhoneApi.health("Fixture Phone", "100.64.0.1:8788", true, false, true, false)) },
        "phone.clip.post" to { fx ->
            val text = fx.req().getJSONObject("body").getString("text")
            assertReply(fx, PhoneApi.clipReply(true, text.length))
        },
        "phone.open.post" to { fx -> assertReply(fx, PhoneApi.openReply(false, "알림으로 띄움")) },
        "phone.file.post" to { fx ->
            val name = PhoneApi.decodeFileName(fx.req().getJSONObject("headers").getString("X-Filename"))
            assertEquals(fx.getJSONObject("effect").getString("phone_file_name"), name)
            assertReply(fx, PhoneApi.fileReply(true, name))
        },
        "phone.sms.post" to { fx ->
            val sms = PhoneApi.parseSmsSend(fx.req().getJSONObject("body").getJSONObject("json").toString())
            val want = fx.getJSONObject("effect").getJSONObject("sms")
            assertEquals(want.getString("to"), sms.to); assertEquals(want.getString("text"), sms.text)
            assertReply(fx, PhoneApi.smsSendReply(true, "보냄"))
        },
        "phone.sms.get" to { fx ->
            val q = PhoneApi.parseSmsQuery(fx.req().getString("path"))
            val want = fx.getJSONObject("effect").getJSONObject("sms_query")
            assertEquals(want.getInt("limit"), q.limit)
            assertEquals(want.getString("q"), q.q)
            assertNull(q.with)
            assertReply(fx, PhoneApi.smsList(true, fx.resJson().getJSONArray("messages")))
        },
        "phone.error.forbidden" to { fx -> assertReply(fx, PhoneApi.error("forbidden")) },
        "phone.media.get" to { fx ->
            val arr = fx.resJson().getJSONArray("sessions")
            assertReply(fx, PhoneApi.mediaList(true, (0 until arr.length()).map { mediaOf(arr.getJSONObject(it)) }))
            JSONObject(PhoneApi.mediaList(false, emptyList())).let {
                assertFalse(it.getBoolean("access")); assertEquals(0, it.getJSONArray("sessions").length())
            }
        },
        "phone.media.post" to { fx -> mediaCase(fx) },
        "phone.media.post.package" to { fx -> mediaCase(fx) },
        "phone.media.no-access" to { fx -> mediaCase(fx) },
        "phone.media.no-session" to { fx -> mediaCase(fx) },
        "phone.media.bad" to { fx -> mediaCase(fx) },
        "phone.ring.post" to { fx -> ringCase(fx) },
        "phone.ring.post.long" to { fx -> ringCase(fx) },
        "phone.ring.stop" to { fx -> ringCase(fx) },
        "phone.ring.bad" to { fx -> ringCase(fx) },
        "phone.ring.get" to { fx ->
            val s = RingSession()
            s.start(0, 20)
            assertReply(fx, PhoneApi.ringReply(s.ringing, s.remaining(5_000)))
        },
        "phone.battery.get" to { fx ->
            assertReply(fx, PhoneApi.battery(batteryOf(fx.getJSONObject("effect").getJSONObject("battery"))))
        },
        "phone.notify-reply.post" to { fx ->
            val c = notifyCommand(fx)
            assertEquals(PhoneApi.NotifyCommand.Reply(KEY, "지어낸 답장입니다"), c)
            assertNotifyReply(fx, null)
        },
        "phone.notify-action.post" to { fx ->
            assertEquals(PhoneApi.NotifyCommand.Action(KEY, 2), notifyCommand(fx))
            assertNotifyReply(fx, null)
        },
        "phone.notify-dismiss.post" to { fx ->
            assertEquals(PhoneApi.NotifyCommand.Dismiss(KEY), notifyCommand(fx))
            assertNotifyReply(fx, null)
        },
        "phone.clip-image.post" to { fx ->
            val png = bodyBytes(fx)
            assertTrue(MacApi.isPng(png))
            assertReply(fx, PhoneApi.clipImageReply(png.size))
        },
        "phone.fetch.post" to { fx ->
            val f = PhoneApi.parseFetch(fx.req().getJSONObject("body").getJSONObject("json").toString())
            val want = fx.getJSONObject("effect").getJSONObject("phone_fetch")
            assertEquals(PhoneApi.Fetch(want.getString("id"), want.getString("name"), want.getLong("size"), want.getString("mime")), f)
            assertReply(fx, PhoneApi.fetchReply(f!!.name, f.size, 0))
        },
        "phone.fetch.bad" to { fx ->
            assertNull(PhoneApi.parseFetch(fx.req().getJSONObject("body").getJSONObject("json").toString()))
            assertEquals(400, fx.getJSONObject("response").getInt("status"))
            assertReply(fx, PhoneApi.error("bad request"))
        },
        // 사진
        "phone.photos.albums" to { fx ->
            val route = Photos.route(fx.req().getString("path")) as Photos.Route.Albums
            val arr = fx.resJson().getJSONArray("albums")
            val albums = (0 until arr.length()).map { arr.getJSONObject(it).let { a ->
                PhotoAlbum(a.getString("id"), a.getString("name"), a.getInt("count"), if (a.isNull("cover")) null else a.getString("cover")) } }
            assertEquals(Photos.ALL, albums[0].id); assertEquals(Photos.allName(route.kinds), albums[0].name)
            assertTrue(albums.all { Photos.validAlbum(it.id) })
            assertReply(fx, PhoneApi.photoAlbums(Photos.Access.FULL, readableOf(fx.resJson()), albums))
        },
        "phone.photos.list" to { fx -> photoPageCase(fx) },
        "phone.photos.list.next" to { fx -> photoPageCase(fx) },
        "phone.photos.list.video" to { fx ->
            photoPageCase(fx)
            assertEquals(setOf(Photos.Kind.VIDEO), (Photos.route(fx.req().getString("path")) as Photos.Route.Page).kinds)
        },
        "phone.photos.bad" to { fx ->
            assertNull(Photos.route(fx.req().getString("path")))
            assertEquals(fx.getJSONObject("response").getInt("status"), Photos.status("bad request"))
            assertReply(fx, PhoneApi.error("bad request"))
        },
        "phone.photos.thumb" to { fx ->
            assertEquals(Photos.Route.Thumb("42"), Photos.route(fx.req().getString("path")))
            val res = fx.getJSONObject("response")
            val jpg = java.util.Base64.getDecoder().decode(res.getString("base64"))
            assertEquals(0xFF.toByte(), jpg[0]); assertEquals(0xD8.toByte(), jpg[1])
            assertEquals("image/jpeg", res.getJSONObject("headers").getString("Content-Type"))
            assertEquals(jpg.size.toString(), res.getJSONObject("headers").getString("Content-Length"))
        },
        "phone.photos.original" to { fx -> photoOriginalCase(fx) },
        "phone.photos.original.range" to { fx -> photoOriginalCase(fx) },
        "phone.photos.gone" to { fx ->
            assertEquals(Photos.Route.Original("99"), Photos.route(fx.req().getString("path")))
            assertEquals(fx.getJSONObject("response").getInt("status"), Photos.status("gone"))
            assertReply(fx, PhoneApi.error("gone"))
        },
        // 통화
        "phone.call.get" to { fx ->
            val arr = fx.resJson().getJSONArray("calls")
            assertReply(fx, PhoneApi.callList(true, (0 until arr.length()).map { callOf(arr.getJSONObject(it)) }))
        },
        "phone.call-action.post" to { fx ->
            val (key, action) = PhoneApi.parseCallAction(fx.req().getJSONObject("body").getJSONObject("json").toString())!!
            assertEquals(CALL_KEY, key); assertEquals(Calls.Action.ANSWER, action)
            assertEquals(fx.getJSONObject("response").getInt("status"), PhoneApi.callStatus(null))
            assertReply(fx, PhoneApi.callReply(null))
        },
        "phone.call-action.close" to { fx ->
            // 수신 중 맥 알림을 닫으면 clipd 가 거절을 보낸다. 폰 쪽에서는 거절 버튼과 같은 요청이다
            val (key, action) = PhoneApi.parseCallAction(fx.req().getJSONObject("body").getJSONObject("json").toString())!!
            assertEquals(CALL_KEY, key); assertEquals(Calls.Action.DECLINE, action)
            assertReply(fx, PhoneApi.callReply(null))
        },
        "phone.call-action.gone" to { fx ->
            val (_, action) = PhoneApi.parseCallAction(fx.req().getJSONObject("body").getJSONObject("json").toString())!!
            assertEquals(Calls.Action.DECLINE, action)
            assertEquals(fx.getJSONObject("response").getInt("status"), PhoneApi.callStatus("gone"))
            assertReply(fx, PhoneApi.callReply("gone"))
        },
        "phone.call-dial.post" to { fx ->
            assertEquals("12345", PhoneApi.parseDial(fx.req().getJSONObject("body").getJSONObject("json").toString()))
            assertReply(fx, PhoneApi.dialReply(Calls.DialResult(true, Calls.DialMode.CALL, "전화를 걸었다")))
            assertReply(fx, PhoneApi.dialReply(Calls.DialResult(false, Calls.DialMode.CALL, "알림으로 보냄")))
        },
        "phone.call-dial.fallback" to { fx ->
            assertEquals("12345", PhoneApi.parseDial(fx.req().getJSONObject("body").getJSONObject("json").toString()))
            assertReply(fx, PhoneApi.dialReply(Calls.DialResult(true, Calls.DialMode.DIAL, "다이얼러를 열었다")))
            assertTrue("권한이 없을 때 mode 는 dial 이어야 한다", match(fx.resJson(),
                JSONObject(PhoneApi.dialReply(Calls.DialResult(true, Calls.DialMode.CALL, "x"))), "$").isNotEmpty())
        },
        "phone.call-dial.bad" to { fx ->
            assertNull(PhoneApi.parseDial(fx.req().getJSONObject("body").getJSONObject("json").toString()))
            assertEquals(fx.getJSONObject("response").getInt("status"), PhoneApi.callStatus("bad number"))
            assertReply(fx, PhoneApi.error("bad number"))
        },
        "phone.notify-open.post" to { fx ->
            assertEquals(PhoneApi.NotifyCommand.Open(KEY), notifyCommand(fx))
            assertNull(NotifyActions.planOpen(exists = true, hasContentIntent = true))
            assertEquals(200, fx.getJSONObject("response").getInt("status"))
            assertReply(fx, PhoneApi.notifyOpenReply(locked = false, direct = true))
        },
        "phone.notify-open.locked" to { fx ->
            assertEquals(PhoneApi.NotifyCommand.Open(KEY), notifyCommand(fx))
            assertEquals(200, fx.getJSONObject("response").getInt("status"))
            assertReply(fx, PhoneApi.notifyOpenReply(locked = true, direct = true))
        },
        "phone.notify-open.no-intent" to { fx ->
            assertEquals(PhoneApi.NotifyCommand.Open(KEY), notifyCommand(fx))
            val why = NotifyActions.planOpen(exists = true, hasContentIntent = false)!!.code
            assertNotifyReply(fx, why)
            assertEquals("gone", NotifyActions.planOpen(exists = false, hasContentIntent = true)!!.code)
        },
        "phone.notify-action.gone" to { fx ->
            assertEquals(PhoneApi.NotifyCommand.Action(KEY, 1), notifyCommand(fx))
            // NotifyActions 가 «알림 없음»을 돌려줄 때의 코드와 응답
            val why = (NotifyActions.planAction(null, 1) as NotifyActions.Outcome.Fail).why.code
            assertNotifyReply(fx, why)
        },
    )

    @Test fun notifyCommandRejectsBadBodies() {
        assertNull(PhoneApi.parseNotifyCommand("/notify/reply", "not json"))
        assertNull(PhoneApi.parseNotifyCommand("/notify/reply", """{"key":"k"}"""))
        assertNull(PhoneApi.parseNotifyCommand("/notify/reply", """{"text":"x"}"""))
        assertNull(PhoneApi.parseNotifyCommand("/notify/action", """{"key":"k","index":"1"}"""))
        assertNull(PhoneApi.parseNotifyCommand("/notify/other", """{"key":"k"}"""))
        assertEquals(400, PhoneApi.notifyCommandStatus("bad request"))
        assertEquals(503, PhoneApi.notifyCommandStatus("no_listener"))
        for (f in NotifyActions.Failure.values()) assertTrue(PhoneApi.notifyCommandStatus(f.code) in setOf(404, 422))
    }

    @Test fun macFixturesMatchMacApi() {
        val ids = fixtures.values.filter { it.getString("server") == "mac" && it.getString("client") == "phone-app" }
            .map { it.getString("id") }
        val missing = ids.filter { it !in macCases }
        assertTrue("폰 앱이 보내는 fixture 인데 처리가 없다(macCases 에 추가): $missing", missing.isEmpty())
        for (id in ids) runCase(id, macCases.getValue(id))
        val stale = macCases.keys - fixtures.keys
        assertTrue("fixture 파일이 없는 항목: $stale", stale.isEmpty())
    }

    @Test fun phoneFixturesMatchPhoneApi() {
        val ids = fixtures.values.filter { it.getString("server") == "phone" }.map { it.getString("id") }
        val missing = ids.filter { it !in phoneCases }
        assertTrue("폰 수신 서버 fixture 인데 처리가 없다(phoneCases 에 추가): $missing", missing.isEmpty())
        for (id in ids) runCase(id, phoneCases.getValue(id))
        val stale = phoneCases.keys - fixtures.keys
        assertTrue("fixture 파일이 없는 항목: $stale", stale.isEmpty())
    }

    @Test fun everyPhoneServerRouteHasFixture() {
        // 폰 수신 서버의 경로 처리는 core/PhoneHttpCore.kt 에 있다
        val src = File("src/main/java/kr/joonlab/clipbridge/core/PhoneHttpCore.kt").readText()
        val routes = HashSet<String>()
        Regex("""path\s*==\s*"(/[^"]*)"""").findAll(src).forEach { routes += it.groupValues[1] }
        Regex("""path\.startsWith\("(/[^"]*)"\)""").findAll(src).forEach { routes += it.groupValues[1] }
        Regex("""^\s*((?:"/[^"]*"\s*,\s*)*"/[^"]*")\s*->""", RegexOption.MULTILINE).findAll(src).forEach { m ->
            Regex(""""(/[^"]*)"""").findAll(m.groupValues[1]).forEach { routes += it.groupValues[1] }
        }
        assertTrue("경로를 못 읽었다: $routes", routes.size >= 5)
        val covered = fixtures.values.filter { it.getString("server") == "phone" }
            .map { it.req().getString("path").substringBefore('?') }.toSet()
        val missing = routes.filter { it !in covered }.sorted()
        assertTrue("fixture 가 없는 폰 수신 서버 경로 — protocol/fixtures 에 추가할 것: $missing", missing.isEmpty())
    }

    @Test fun pairingUriFixture() {
        val fx = JSONObject(File(dir, "pairing-uri.json").readText())
        val cases = fx.getJSONArray("cases")
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val info = PairInfo(c.getString("host"), c.getInt("port"), c.getString("code"))
            assertEquals(c.getString("uri"), PairUri.encode(info))
            assertEquals(info, PairUri.parse(c.getString("uri")))
        }
        val bad = fx.getJSONArray("invalid")
        for (i in 0 until bad.length()) {
            val uri = bad.getString(i)
            try {
                PairUri.parse(uri); fail("받으면 안 되는 URI: $uri")
            } catch (_: IllegalArgumentException) {}
        }
    }

    // ── 도우미 ────────────────────────────────────────────────────────────

    private val CALL_KEY = "0|com.example.dialer|1|null|10002"

    private fun callOf(j: JSONObject): CallInfo {
        val acts = j.getJSONArray("actions")
        return CallInfo(j.getString("key"), j.getString("pkg"), Calls.State.of(j.getString("state"))!!,
            if (j.isNull("name")) null else j.getString("name"), if (j.isNull("number")) null else j.getString("number"),
            (0 until acts.length()).map { Calls.Action.of(acts.getString(it))!! }.toSet())
    }

    /** 폰 앱이 만든 POST /call 이 표본과 같고, 상태에 맞는 동작만 실렸는지 */
    private fun callMacCase(fx: JSONObject) {
        val c = callOf(fx.req().getJSONObject("body").getJSONObject("json"))
        assertEquals("상태에 맞는 동작만", Calls.offered(c.state, Calls.Action.values().toSet()).filter { it in c.actions }.toSet(), c.actions)
        assertRequest(fx, MacApi.callPost(token, c))
        assertEquals(fx.resJson().getBoolean("shown"), MacApi.parseCall(sampleBody(fx)).shown)
    }

    private fun photoItemOf(j: JSONObject, addedSec: Long) = PhotoItem(j.getString("id"), j.getString("name"),
        j.getString("mime"), j.getLong("taken_ms"), j.getLong("size"), j.getInt("width"), j.getInt("height"), addedSec,
        Photos.Kind.of(j.getString("kind"))!!, if (j.isNull("duration_ms")) null else j.getLong("duration_ms"))

    private fun readableOf(res: JSONObject): Set<Photos.Kind> =
        res.getJSONArray("readable").let { a -> (0 until a.length()).map { Photos.Kind.of(a.getString(it))!! }.toSet() }

    /** GET /photos 쪽: 경로를 Photos.route 로 읽고, 같은 항목으로 PhoneApi 가 만든 응답(next 포함)이 표본과 같은지 */
    private fun photoPageCase(fx: JSONObject) {
        val r = Photos.route(fx.req().getString("path")) as Photos.Route.Page
        val res = fx.resJson()
        val arr = res.getJSONArray("items")
        val added = fx.getJSONObject("effect").getJSONArray("added_sec")
        val items = (0 until arr.length()).map { photoItemOf(arr.getJSONObject(it), added.getLong(it)) }
        val access = Photos.Access.values().first { it.wire == res.getString("access") }
        assertTrue("쪽의 항목은 요청한 종류만", items.all { it.kind in r.kinds })
        assertEquals("앱이 종류별로 읽어 합친 순서와 같다", Photos.merge(r.kinds.map { k -> items.filter { it.kind == k } }, r.limit), items)
        assertReply(fx, PhoneApi.photoPage(access, readableOf(res), items, Photos.nextCursor(items, r.limit)))
        if (!res.isNull("next")) {
            // 표본의 next 로 다음 쪽을 부르면 커서가 그대로 읽혀야 한다
            val next = Photos.route("/photos?album=${r.album}&cursor=${res.getString("next")}&limit=${r.limit}") as Photos.Route.Page
            assertEquals(Photos.Cursor(items.last().addedSec, items.last().id.toLong()), next.cursor)
        }
    }

    /** GET /photos/<id>: 응답 헤더가 PhoneApi.photoOriginalHeaders 와 같고, 본문이 Range 자리부터인지 */
    private fun photoOriginalCase(fx: JSONObject) {
        val r = Photos.route(fx.req().getString("path")) as Photos.Route.Original
        assertEquals("42", r.id)
        val reqH = fx.req().getJSONObject("headers")
        val start = Photos.rangeStart(if (reqH.has("Range")) reqH.getString("Range") else null) ?: 0L
        val file = fx.getJSONObject("effect").getJSONObject("photo_file")
        val all = file.getString("text").toByteArray(Charsets.UTF_8)
        val res = fx.getJSONObject("response")
        assertEquals(if (start > 0) 206 else 200, res.getInt("status"))
        val h = res.getJSONObject("headers")
        assertEquals(PhoneApi.photoOriginalHeaders(file.getString("name"), "image/jpeg", all.size.toLong(), start),
            h.keyList().associateWith { h.getString(it) })
        assertTrue(all.copyOfRange(start.toInt(), all.size).contentEquals(res.getString("text").toByteArray(Charsets.UTF_8)))
    }

    private fun notice(fx: JSONObject): MacApi.Notice {
        val j = fx.req().getJSONObject("body").getJSONObject("json")
        val acts = j.getJSONArray("actions")
        return MacApi.Notice(j.getString("pkg"), j.getString("app"), j.getString("title"), j.getString("text"),
            j.getString("category"), j.getLong("when"), j.getString("key"),
            (0 until acts.length()).map { acts.getJSONObject(it).let { a -> MacApi.NoticeAction(a.getInt("index"), a.getString("title")) } },
            j.getBoolean("reply"))
    }

    private fun mediaOf(j: JSONObject) = MediaInfo(j.getString("package"), j.getString("app"), j.getString("title"),
        j.getString("artist"), j.getString("state"), j.getBoolean("can_next"), j.getBoolean("can_previous"))

    /** POST /media 표본: PhoneApi 로 읽고, effect.sessions 상황에서 Media.plan 이 낸 결과가 표본 응답과 같은지 */
    private fun mediaCase(fx: JSONObject) {
        val status = fx.getJSONObject("response").getInt("status")
        val cmd = PhoneApi.parseMediaCommand(fx.req().getJSONObject("body").getJSONObject("json").toString())
        if (cmd == null) {
            assertEquals(400, status)
            assertEquals(400, PhoneApi.mediaStatus("bad request"))
            assertReply(fx, PhoneApi.error("bad request"))
            return
        }
        val eff = fx.getJSONObject("effect")
        val sessions = if (eff.isNull("sessions")) null
            else eff.getJSONArray("sessions").let { a -> (0 until a.length()).map { mediaOf(a.getJSONObject(it)) } }
        when (val p = Media.plan(sessions, cmd.action, cmd.pkg)) {
            is Media.Plan.Fail -> {
                assertEquals("status", status, PhoneApi.mediaStatus(p.why.code))
                assertReply(fx, PhoneApi.error(p.why.code))
            }
            is Media.Plan.Run -> {
                assertEquals(200, status)
                assertReply(fx, PhoneApi.mediaReply(p.pkg, p.action))
                val sent = eff.getJSONObject("sent")
                assertEquals(sent.getString("package"), p.pkg)
                assertEquals(sent.getString("action"), p.action.wire)
            }
        }
    }

    /** POST /ring 표본: PhoneApi.parseRing 결과가 effect.ring 과 같고, Ring 규칙으로 만든 응답이 표본과 같은지 */
    private fun ringCase(fx: JSONObject) {
        val cmd = PhoneApi.parseRing(fx.req().getJSONObject("body").getJSONObject("json").toString())
        if (cmd == null) {
            assertEquals(400, fx.getJSONObject("response").getInt("status"))
            assertReply(fx, PhoneApi.error("bad request"))
            return
        }
        val want = fx.getJSONObject("effect").getJSONObject("ring")
        assertEquals(want.getBoolean("start"), cmd.start)
        if (cmd.start) {
            val sec = Ring.seconds(cmd.seconds)
            assertEquals(want.getInt("seconds"), sec)
            val s = RingSession()
            assertTrue(s.start(1_000, sec))
            assertReply(fx, PhoneApi.ringReply(s.ringing, s.remaining(1_000)))
        } else {
            assertTrue(want.isNull("seconds"))
            assertReply(fx, PhoneApi.ringReply(false, 0))
        }
    }

    private fun batteryOf(j: JSONObject) = BatteryState(j.getInt("level"), j.getBoolean("charging"),
        j.getString("plugged"), if (j.isNull("temp_c")) null else j.getDouble("temp_c"))

    private fun fileId(fx: JSONObject): String = fx.req().getString("path").removePrefix("/files/")

    private fun bodyBytes(fx: JSONObject): ByteArray {
        val b = fx.req().getJSONObject("body")
        return if (b.has("base64")) java.util.Base64.getDecoder().decode(b.getString("base64"))
        else b.getString("text").toByteArray(Charsets.UTF_8)
    }

    /** PUT 표본: MacApi.filesPut 이 같은 요청을 만드는지 */
    private fun assertPut(fx: JSONObject) {
        val h = fx.req().getJSONObject("headers")
        val (range, total) = h.getString("Content-Range").removePrefix("bytes ").split("/")
        val start = range.substringBefore('-').toLong()
        val name = java.net.URLDecoder.decode(h.getString("X-Filename"), "UTF-8")
        assertRequest(fx, MacApi.filesPut(token, fileId(fx), name, start, total.toLong(), bodyBytes(fx)))
    }

    /** 표본 응답(상태·헤더·본문)을 WireResponse 로. 헤더 이름은 MacClient 처럼 소문자 */
    private fun sampleResponse(fx: JSONObject): WireResponse {
        val res = fx.getJSONObject("response")
        val h = res.optJSONObject("headers") ?: JSONObject()
        return WireResponse(res.getInt("status"), if (res.isNull("json")) res.optString("text") else sampleBody(fx),
            h.keyList().associate { it.lowercase() to h.getString(it) })
    }

    private fun notifyCommand(fx: JSONObject): PhoneApi.NotifyCommand? =
        PhoneApi.parseNotifyCommand(fx.req().getString("path"), fx.req().getJSONObject("body").getJSONObject("json").toString())

    private fun assertNotifyReply(fx: JSONObject, failure: String?) {
        assertEquals("status", fx.getJSONObject("response").getInt("status"), PhoneApi.notifyCommandStatus(failure))
        assertReply(fx, PhoneApi.notifyCommandReply(failure))
    }

    private fun runCase(id: String, case: (JSONObject) -> Unit) {
        try {
            case(fixtures.getValue(id))
        } catch (e: AssertionError) {
            throw AssertionError("$id: ${e.message}", e)
        }
    }

    /** android.jar 의 org.json 에는 keySet() 이 없어 keys() 로 모은다 */
    private fun JSONObject.keyList(): Set<String> = keys().asSequence().toSet()
    private fun JSONObject.req() = getJSONObject("request")
    private fun JSONObject.resJson(): JSONObject =
        getJSONObject("response").let { if (it.isNull("json") || !it.has("json")) JSONObject() else it.getJSONObject("json") }

    /** 요청 모양(메서드·경로·헤더·본문)이 fixture 와 같은지. 헤더 이름은 대소문자를 가리지 않는다. */
    private fun assertRequest(fx: JSONObject, r: WireRequest) {
        val want = fx.req()
        assertEquals("method", want.getString("method"), r.method)
        assertEquals("path", want.getString("path"), r.path)
        val wh = want.getJSONObject("headers")
        val wantHeaders = wh.keyList().associate { it.lowercase() to wh.getString(it).replace("{{TOKEN}}", token) }
        val gotHeaders = r.headers.mapKeys { it.key.lowercase() }
        assertEquals("headers", wantHeaders, gotHeaders)
        if (want.isNull("body")) {
            assertNull("본문이 없어야 한다", r.body)
            return
        }
        val body = want.getJSONObject("body")
        val got = String(r.body ?: ByteArray(0), Charsets.UTF_8)
        when {
            body.has("base64") -> assertTrue("body bytes", java.util.Base64.getDecoder().decode(body.getString("base64"))
                .contentEquals(r.body ?: ByteArray(0)))
            body.has("text") -> assertEquals("body", body.getString("text"), got)
            body.has("json") -> {
                val probs = match(body.getJSONObject("json"), JSONObject(got), "$")
                assertTrue("body json: $probs", probs.isEmpty())
            }
            else -> fail("모르는 body 형식: $body")
        }
    }

    /** PhoneApi 가 만든 응답이 fixture 응답(자리표시 포함)과 맞는지 */
    private fun assertReply(fx: JSONObject, json: String) {
        val probs = match(fx.resJson(), JSONObject(json), "$")
        assertTrue("응답이 fixture 와 다르다: $probs", probs.isEmpty())
    }

    /** fixture 응답의 자리표시를 예시 값으로 채운 본문. MacApi 응답 해석을 볼 때 쓴다. */
    private fun sampleBody(fx: JSONObject): String = fill(fx.resJson()).toString()

    private fun fill(v: Any?): Any? = when (v) {
        is JSONObject -> JSONObject().also { o -> v.keyList().forEach { k -> o.put(k, fill(v.get(k))) } }
        is JSONArray -> JSONArray().also { a -> for (i in 0 until v.length()) a.put(fill(v.get(i))) }
        "<string>" -> "sample"
        "<bool>" -> true
        "<int>" -> 1
        "<bool|null>" -> JSONObject.NULL
        "<object>" -> JSONObject()
        "<list>" -> JSONArray()
        is String -> v.replace("{{TOKEN}}", token)
        else -> v
    }

    /** server/tests/test_protocol_fixtures.py 의 match 와 같은 규칙 */
    private fun match(expected: Any?, actual: Any?, where: String): List<String> = when {
        expected == "<string>" -> if (actual is String) emptyList() else listOf("$where: 문자열 ($actual)")
        expected == "<bool>" -> if (actual is Boolean) emptyList() else listOf("$where: 참/거짓 ($actual)")
        expected == "<int>" -> if (actual is Int || actual is Long) emptyList() else listOf("$where: 정수 ($actual)")
        expected == "<bool|null>" -> if (actual is Boolean || actual == JSONObject.NULL) emptyList() else listOf("$where: 참/거짓/null ($actual)")
        expected == "<object>" -> if (actual is JSONObject) emptyList() else listOf("$where: 객체 ($actual)")
        expected == "<list>" -> if (actual is JSONArray) emptyList() else listOf("$where: 배열 ($actual)")
        expected is String -> {
            val e = expected.replace("{{TOKEN}}", token)
            if (actual == e) emptyList() else listOf("$where: \"$e\" 이어야 하는데 $actual")
        }
        expected is JSONObject -> {
            if (actual !is JSONObject) listOf("$where: 객체 ($actual)")
            else {
                val out = ArrayList<String>()
                if (expected.keyList() != actual.keyList())
                    out += "$where: 키가 다르다 — 빠짐 ${expected.keyList() - actual.keyList()}, 남음 ${actual.keyList() - expected.keyList()}"
                for (k in expected.keyList()) if (actual.has(k)) out += match(expected.get(k), actual.get(k), "$where.$k")
                out
            }
        }
        expected is JSONArray -> {
            if (actual !is JSONArray || actual.length() != expected.length()) listOf("$where: 배열 길이 ($actual)")
            else (0 until expected.length()).flatMap { match(expected.get(it), actual.get(it), "$where[$it]") }
        }
        expected is Number && actual is Number && expected !is Boolean ->
            if (expected.toLong() == actual.toLong() && expected.toDouble() == actual.toDouble()) emptyList()
            else listOf("$where: $expected 이어야 하는데 $actual")
        else -> if (expected == actual) emptyList() else listOf("$where: $expected 이어야 하는데 $actual")
    }
}
