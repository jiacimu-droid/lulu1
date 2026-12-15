package com.jiacimu.lulu.data

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class WorkshopHtmlWorksTest {
    private fun create(title: String = "给你的一封信", html: String = "<article><h1>你好</h1><p style=\"color:#655080\">一封信<br/>第二行</p></article>", publish: Boolean = false) =
        JSONObject().put("op","work_create").put("title",title).put("html",html).put("publish",publish)
    private fun op(name: String, id: String, version: Int = 1) =
        JSONObject().put("op",name).put("id",id).put("expectedVersion",version)
    @Test fun draftModificationShowsLocalDateAndMinuteWithoutInventingLegacyTimes() {
        val modified = "2026-12-07T18:05:56.123Z"
        assertEquals("2026-12-08 02:05",
            WorkshopHtmlWorks.formatDraftModificationTime(modified, ZoneId.of("Asia/Shanghai")))
        assertEquals("2026-12-07 18:05",
            WorkshopHtmlWorks.formatDraftModificationTime(modified, ZoneOffset.UTC))
        assertNull(WorkshopHtmlWorks.formatDraftModificationTime("", ZoneOffset.UTC))
        assertNull(WorkshopHtmlWorks.formatDraftModificationTime("无效日期", ZoneOffset.UTC))
    }

    @Test fun workshopUsesDraftTimeAfterPublishingAndNoOpEdits() {
        val draftTime = "2026-12-07T10:40:00Z"
        val root = JSONObject()
        val draft = WorkshopHtmlWorks.execute(root, create()).first
        val id = draft.getString("id")
        root.getJSONArray("workshopHtmlWorks").getJSONObject(0).getJSONObject("draft")
            .put("updatedAt", draftTime)
        WorkshopHtmlWorks.execute(root, op("work_publish", id))
        val noOp = op("work_revise", id)
            .put("title", create().getString("title")).put("html", create().getString("html"))
        assertFalse(WorkshopHtmlWorks.execute(root, noOp).second)
        val shownDraft = WorkshopHtmlWorks.visible(JSONObject(root.toString()), publishedOnly = false).single()
        assertEquals(draftTime, shownDraft.getString("updatedAt"))
        assertNotEquals(draftTime, WorkshopHtmlWorks.visible(root, publishedOnly = true)
            .single().getString("updatedAt"))

        WorkshopHtmlWorks.execute(root, noOp.put("title", "改好标题"))
        val revised = WorkshopHtmlWorks.visible(root, publishedOnly = false).single()
        assertEquals(2, revised.getInt("version"))
        assertNotEquals(draftTime, revised.getString("updatedAt"))
        assertNotNull(WorkshopHtmlWorks.formatDraftModificationTime(revised.getString("updatedAt"), ZoneOffset.UTC))
    }

    @Test fun stringsCannotSilentlyTurnAPublishRequestIntoADraft() {
        val root = JSONObject()
        assertTrue(runCatching { WorkshopHtmlWorks.execute(root, create().put("publish", "true")) }.isFailure)
        assertTrue(WorkshopHtmlWorks.visible(root, false).isEmpty())
        WorkshopHtmlWorks.execute(root, create())
        assertEquals(1, WorkshopHtmlWorks.visible(root, false).size)
        assertTrue(WorkshopHtmlWorks.visible(root, true).isEmpty())
    }

    @Test fun fullscreenBodyStyleSurvivesOuterHtmlNormalization() {
        val raw = """<html><body style="background:#234567;min-height:100vh"><main>作品</main></body></html>"""
        val clean = WorkshopHtmlWorks.sanitize(raw)
        assertTrue(clean.contains("body{background:#234567;min-height:100vh}"))
        assertEquals(clean, WorkshopHtmlWorks.sanitize(clean))
        assertTrue(WorkshopHtmlWorks.document(clean).contains("min-height:100dvh"))
    }

    @Test fun onlyPersistedRoleAuthoredCardsProveDelivery() {
        val role = "role-work"
        val card = "[作品|${UUID.randomUUID()}|1]"
        val ref = requireNotNull(WorkshopHtmlWorks.giftRef(card))
        val actual = LuluChatMessage(conversationId = "private", sender = LuluChatMessage.Sender.Character,
            content = card, authorCharacterId = role)
        assertTrue(WorkshopHtmlWorks.deliveredCards(role, emptyList()).isEmpty())
        assertTrue(WorkshopHtmlWorks.deliveredCards(role, listOf(
            actual.copy(status = LuluChatMessage.Status.Failed),
            actual.copy(onBehalfByOwner = true), actual.copy(authorCharacterId = "other")
        )).isEmpty())
        assertEquals(setOf(ref), WorkshopHtmlWorks.deliveredCards(role, listOf(actual)))
    }

    @Test fun offlineArtworkSupportsLocalInteractionWhileKeepingItsExportIsolated() {
        val clean = WorkshopHtmlWorks.sanitize(create().getString("html"))
        assertEquals(clean, WorkshopHtmlWorks.sanitize(clean))
        assertTrue(clean.contains("color:#655080"))
        assertTrue(clean.contains("<br/>"))
        val artwork = """<button id="draw">抽签</button><script>document.getElementById('draw').textContent='好运'</script>"""
        val preview = WorkshopHtmlWorks.document(artwork)
        assertTrue(preview.contains(artwork))
        assertTrue(preview.contains("connect-src 'none'"))
        assertTrue(preview.contains("form-action 'none'"))
        val exported = WorkshopHtmlWorks.exportDocument(artwork)
        assertTrue(exported.contains("sandbox=\"allow-scripts\""))
        assertFalse(exported.contains("allow-same-origin"))
        assertTrue(exported.contains("frame-src about:"))
        assertTrue(exported.contains("&lt;script&gt;"))
        assertFalse(exported.contains("<script>"))
        for (blocked in listOf(
            "<iframe><p>嵌入</p></iframe>",
            "<base href=\"https://example.com/\">",
            "<p style=\"background:url(https://example.com/image.png)\">正文</p>",
            "<p>正文</p><script>fetch('/asset')</script>",
        )) assertTrue(blocked, runCatching { WorkshopHtmlWorks.sanitize(blocked) }.isFailure)
    }
    @Test fun interactiveCanvasAndButtonSurvivePublishingAndReloadWithOfflineBoundaries() {
        val root = JSONObject()
        val html = """<style>button{color:#835}</style><svg viewBox="0 0 10 10"><circle cx="5" cy="5" r="4"/></svg><canvas id="art" width="20" height="20"></canvas><button onclick="draw()">画画</button><script>function draw(){document.getElementById('art').getContext('2d').fillRect(1,1,8,8)}</script>"""
        val result = SelfWorkshop.execute("owner", root, create(html = html, publish = true)).first
        val ref = requireNotNull(WorkshopHtmlWorks.giftRef(result.getString("chatCard")))
        val saved = requireNotNull(WorkshopHtmlWorks.published(JSONObject(root.toString()), ref)).getString("html")
        assertEquals(html, saved)
        val preview = WorkshopHtmlWorks.document(saved)
        assertTrue(preview.contains(html))
        assertTrue(preview.contains("script-src 'unsafe-inline'"))
        assertTrue(preview.contains("default-src 'none'"))
        assertTrue(preview.contains("connect-src 'none'"))
        val exported = WorkshopHtmlWorks.exportDocument(saved)
        assertTrue(exported.contains("sandbox=\"allow-scripts\""))
        assertTrue(exported.contains("&lt;canvas"))
        assertTrue(exported.contains("&lt;script&gt;"))
        assertFalse(exported.contains("allow-same-origin"))
        assertNull(WorkshopHtmlWorks.published(JSONObject(), ref))
    }
    @Test fun completeHtmlGiftWithOrdinaryMetadataAndSvgCanBePublished() {
        val root = JSONObject()
        val html = """<!DOCTYPE html><html><head><meta charset="UTF-8"><meta content="width=device-width, initial-scale=1.0" name="viewport"><style>button{color:#835}</style></head><body><svg xmlns="http://www.w3.org/2000/svg" xmlns:xlink="http://www.w3.org/1999/xlink" viewBox="0 0 10 10"><circle cx="5" cy="5" r="4"/></svg><button onclick="this.textContent='惊喜'">打开</button></body></html>"""
        val result = SelfWorkshop.execute("owner", root, create(html = html, publish = true)).first
        val ref = requireNotNull(WorkshopHtmlWorks.giftRef(result.getString("chatCard")))
        val saved = requireNotNull(WorkshopHtmlWorks.published(JSONObject(root.toString()), ref)).getString("html")
        assertFalse(saved.contains("<meta"))
        assertTrue(saved.contains("http://www.w3.org/2000/svg"))
        assertTrue(saved.contains("http://www.w3.org/1999/xlink"))
        assertTrue(saved.contains("onclick="))
        assertEquals(saved, WorkshopHtmlWorks.sanitize(saved))
        val preview = WorkshopHtmlWorks.document(saved)
        assertTrue(preview.contains(saved))
        assertTrue(preview.contains("connect-src 'none'"))
        assertTrue(WorkshopHtmlWorks.exportDocument(saved).contains("sandbox=\"allow-scripts\""))
    }

    @Test fun harmlessMetadataAndSvgExceptionDoNotAllowExternalResourcesOrRedirects() {
        val blocked = listOf(
            """<meta http-equiv="refresh" content="0;url=/other"><p>作品</p>""",
            """<meta charset="utf-8" http-equiv="refresh"><p>作品</p>""",
            """<meta name="viewport" content="width=device-width" http-equiv="refresh"><p>作品</p>""",
            """<link rel="stylesheet" href="/other.css"><p>作品</p>""",
            """<svg xmlns="http://example.com/"><circle/></svg>""",
            """<svg xmlns="http://www.w3.org/2000/svg"><image href="https://example.com/image.png"/></svg>""",
            """<svg xmlns="http://www.w3.org/2000/svg" href="http://www.w3.org/2000/svg"></svg>""",
            """<p>作品</p><script>fetch('/other')</script>"""
        )
        for (html in blocked) {
            val root = JSONObject()
            assertTrue(html, runCatching { SelfWorkshop.execute("owner", root, create(html = html, publish = true)) }.isFailure)
            assertTrue(WorkshopHtmlWorks.visible(root, false).isEmpty())
        }
    }

    @Test fun commonBorderAndLayoutStylesCanBePublished() {
        val root = JSONObject()
        val html = """<article style="display:flex;flex-direction:column;row-gap:12px"><h1 style="border-bottom:1px solid #dedede;padding-bottom:8px">标题</h1><p style="border-left:2px solid #655080;border-top-right-radius:8px">正文</p></article>"""
        val result = SelfWorkshop.execute("owner",root,create(html = html, publish = true)).first
        val ref = requireNotNull(WorkshopHtmlWorks.giftRef(result.getString("chatCard")))
        val body = requireNotNull(WorkshopHtmlWorks.published(root,ref)).getString("html")
        assertTrue(body.contains("border-bottom:1px solid #dedede"))
        assertTrue(body.contains("border-left:2px solid #655080"))
        assertEquals(body,WorkshopHtmlWorks.sanitize(body))

    }
    @Test fun draftAndGiftAreSeparateAndVersionCheckedAcrossReload() {
        val root = JSONObject()
        val draft = SelfWorkshop.execute("owner",root,create()).first
        val id = draft.getString("id")
        assertEquals(1, WorkshopHtmlWorks.visible(root,false).size)
        assertTrue(WorkshopHtmlWorks.visible(root,true).isEmpty())
        val published = SelfWorkshop.execute("owner",root,op("work_publish",id)).first
        val ref = requireNotNull(WorkshopHtmlWorks.giftRef(published.getString("chatCard")))
        assertEquals("给你的一封信",WorkshopHtmlWorks.published(root,ref)?.getString("title"))
        assertNull(WorkshopHtmlWorks.published(JSONObject(),ref))
        assertFalse(SelfWorkshop.execute("owner",root,op("work_publish",id)).second)
        val revise = op("work_revise",id).put("title","第二版").put("html","<p>修订后的文字</p>")
        val newVersion = SelfWorkshop.execute("owner",root,revise).first
        assertEquals(2,newVersion.getInt("version"))
        assertEquals(1,WorkshopHtmlWorks.visible(root,true).single().getInt("version"))
        assertTrue(runCatching { SelfWorkshop.execute("owner",root,op("work_publish",id)) }.isFailure)
        val restored = JSONObject(root.toString())
        val newGift = SelfWorkshop.execute("owner",restored,op("work_publish",id,2)).first
        val newRef = requireNotNull(WorkshopHtmlWorks.giftRef(newGift.getString("chatCard")))
        assertNull(WorkshopHtmlWorks.published(restored,ref))
        assertEquals("第二版",WorkshopHtmlWorks.published(restored,newRef)?.getString("title"))
        SelfWorkshop.execute("owner",restored,op("work_unpublish",id))
        assertNull(WorkshopHtmlWorks.published(restored,newRef))
        assertEquals(1,WorkshopHtmlWorks.visible(restored,false).size)
        SelfWorkshop.execute("owner",restored,op("work_retire",id))
        assertTrue(WorkshopHtmlWorks.visible(restored,false).isEmpty())
    }
    @Test fun realLifeRecordPersistsAndOtherRolesCannotReadOrPublish() {
        val context = RuntimeEnvironment.getApplication()
        CharacterLifeStore.initialize(context)
        val a = "work-a-${UUID.randomUUID()}"
        val b = "work-b-${UUID.randomUUID()}"
        val published = CharacterLifeStore.executeWorkshop(a,create(publish = true))
        val id = published.getString("id")
        val ref = requireNotNull(WorkshopHtmlWorks.giftRef(published.getString("chatCard")))
        assertNotNull(WorkshopHtmlWorks.published(CharacterLifeStore.state(a),ref))
        assertTrue(runCatching { CharacterLifeStore.executeWorkshop(b,op("work_read",id)) }.isFailure)
        assertTrue(runCatching { CharacterLifeStore.executeWorkshop(b,op("work_publish",id)) }.isFailure)
        CharacterLifeStore.javaClass.getDeclaredField("prefs").apply { isAccessible = true }.set(CharacterLifeStore,null)
        CharacterLifeStore.initialize(context)
        assertNotNull(WorkshopHtmlWorks.published(CharacterLifeStore.state(a),ref))
    }
    private fun removal(role: String, publishedOnly: Boolean): WorkshopHtmlWorks.Removal {
        val shown = WorkshopHtmlWorks.visible(CharacterLifeStore.state(role), publishedOnly).single()
        return WorkshopHtmlWorks.Removal(role, publishedOnly, shown)
    }

    private fun staleConfirmation(publishedOnly: Boolean) {
        val context = RuntimeEnvironment.getApplication()
        CharacterLifeStore.initialize(context)
        val role = "work-${UUID.randomUUID()}"
        val id = CharacterLifeStore.executeWorkshop(role, create(publish = true)).getString("id")
        val pending = removal(role, publishedOnly)
        val job = FutureTask { runCatching { CharacterLifeStore.confirmWorkshopRemoval(role, pending) } }
        val worker = Thread(job)
        // The user confirmed v1. Queue the actual IO writer on the store's
        // monitor, then let the role publish v2 before that writer can lock.
        val versionTwo = synchronized(CharacterLifeStore) {
            worker.start()
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (worker.state != Thread.State.BLOCKED && System.nanoTime() < until) Thread.yield()
            assertEquals(Thread.State.BLOCKED, worker.state)
            val revised = CharacterLifeStore.executeWorkshop(role, op("work_revise", id)
                .put("title", "第二版").put("text", "新内容").put("publish", true))
            assertEquals(2, revised.getInt("publishedVersion"))
            CharacterLifeStore.state(role).toString()
        }
        val refused = job.get(5, TimeUnit.SECONDS)
        assertTrue(refused.exceptionOrNull() is IllegalArgumentException)
        assertEquals(versionTwo, CharacterLifeStore.state(role).toString())
        CharacterLifeStore.javaClass.getDeclaredField("prefs").apply { isAccessible = true }
            .set(CharacterLifeStore, null)
        CharacterLifeStore.initialize(context)
        assertEquals(versionTwo, CharacterLifeStore.state(role).toString())
        assertEquals(2, removal(role, true).version)
        assertEquals(2, removal(role, false).version)
    }

    @Test fun oldGiftConfirmationCannotWithdrawTheNextPublication() = staleConfirmation(true)
    @Test fun oldArchiveConfirmationCannotRetireTheNextPublication() = staleConfirmation(false)

    @Test fun currentGiftCanBeWithdrawnOnceEvenWithANewerDraft() {
        CharacterLifeStore.initialize(RuntimeEnvironment.getApplication())
        val role = "work-${UUID.randomUUID()}"
        val id = CharacterLifeStore.executeWorkshop(role, create(publish = true)).getString("id")
        val gift = removal(role, true)
        val archive = removal(role, false)
        CharacterLifeStore.executeWorkshop(role, op("work_revise", id)
            .put("title", "新草稿").put("text", "尚未发布"))
        assertTrue(runCatching { CharacterLifeStore.confirmWorkshopRemoval(role, archive) }.isFailure)
        assertTrue(CharacterLifeStore.confirmWorkshopRemoval(role, gift).getBoolean("success"))
        assertTrue(runCatching { CharacterLifeStore.confirmWorkshopRemoval(role, gift) }.isFailure)
        assertTrue(WorkshopHtmlWorks.visible(CharacterLifeStore.state(role), true).isEmpty())
        val draft = removal(role, false)
        assertEquals(2, draft.version)
        assertTrue(CharacterLifeStore.confirmWorkshopRemoval(role, draft).getBoolean("success"))
        assertTrue(WorkshopHtmlWorks.visible(CharacterLifeStore.state(role), false).isEmpty())
        assertTrue(runCatching { CharacterLifeStore.confirmWorkshopRemoval(role, draft) }.isFailure)
    }

    @Test fun sameDraftButNewlyPublishedAlsoInvalidatesArchiveAndRoleIsBound() {
        val role = "work-${UUID.randomUUID()}"
        val root = JSONObject()
        val id = WorkshopHtmlWorks.execute(root, create()).first.getString("id")
        val seen = WorkshopHtmlWorks.visible(root, false).single()
        val archive = WorkshopHtmlWorks.Removal(role, false, seen)
        assertTrue(runCatching { archive.checkedArgs("other", root) }.isFailure)
        assertTrue(runCatching { WorkshopHtmlWorks.Removal(role, true, seen).checkedArgs(role, root) }.isFailure)
        WorkshopHtmlWorks.execute(root, op("work_publish", id))
        assertTrue(runCatching { archive.checkedArgs(role, root) }.isFailure)
        assertNotNull(WorkshopHtmlWorks.published(root, WorkshopHtmlWorks.GiftRef(id, 1)))
    }

    @Test fun republishingTheSameVersionDoesNotReuseThePreviousConfirmation() {
        val root = JSONObject()
        val id = WorkshopHtmlWorks.execute(root, create(publish = true)).first.getString("id")
        // Old records may lack publication time. They remain operable, but a
        // genuine new publication now has a separate stamp.
        root.getJSONArray("workshopHtmlWorks").getJSONObject(0).getJSONObject("published").remove("updatedAt")
        val target = WorkshopHtmlWorks.Removal("role", true, WorkshopHtmlWorks.visible(root, true).single())
        assertTrue(WorkshopHtmlWorks.execute(root, target.checkedArgs("role", root)).second)
        WorkshopHtmlWorks.execute(root, op("work_publish", id))
        assertTrue(runCatching { target.checkedArgs("role", root) }.isFailure)
        assertNotNull(WorkshopHtmlWorks.published(root, WorkshopHtmlWorks.GiftRef(id, 1)))
    }

    @Test fun receiptContainsExactContentIdentityWithoutCopyingTheFullHtml() {
        val a = create()
        val fingerprint = ToolRouter.requestFingerprint("self_workshop",a)
        assertFalse(fingerprint.contains("一封信<br"))
        assertTrue(fingerprint.contains("workHtmlSha256"))
        assertEquals(fingerprint,ToolRouter.requestFingerprint("self_workshop",JSONObject(fingerprint.substringAfter(':'))))
        assertNotEquals(fingerprint,ToolRouter.requestFingerprint("self_workshop",create(html = "<p>别的作品</p>")))
    }
    @Test fun plainTextCanBeCreatedAndPublishedInOneActionWithoutMarkupInjection() {
        val root = JSONObject()
        val args = JSONObject().put("op","work_create").put("title","给你")
            .put("text","第一行\n第二行\n\n<script>不是脚本</script>").put("publish",true)
        val result = SelfWorkshop.execute("owner",root,args).first
        val ref = requireNotNull(WorkshopHtmlWorks.giftRef(result.getString("chatCard")))
        val body = requireNotNull(WorkshopHtmlWorks.published(root,ref)).getString("html")
        assertTrue(body.contains("第一行<br/>第二行"))
        assertTrue(body.contains("&lt;script&gt;"))
        assertFalse(body.contains("<script>"))
        val viewer = WorkshopHtmlWorks.document(body)
        assertTrue(viewer.contains("class=\"wk-letter\""))
        assertTrue(viewer.contains("听一声轻铃"))
        assertTrue(viewer.contains("addEventListener('click'"))
        assertTrue(viewer.contains("&lt;script&gt;不是脚本&lt;/script&gt;"))
        assertFalse(viewer.contains("<script>不是脚本</script>"))
        assertTrue(viewer.contains("media-src data:"))
        assertTrue(viewer.contains("connect-src 'none'"))
        assertEquals(body, WorkshopHtmlWorks.sanitize(body))
        val fingerprint = ToolRouter.requestFingerprint("self_workshop",args)
        assertTrue(fingerprint.contains("workTextSha256"))
        assertFalse(fingerprint.contains("第一行"))
        assertNotEquals(fingerprint, ToolRouter.requestFingerprint("self_workshop",JSONObject(args.toString()).put("text","另一封信")))
        assertEquals(fingerprint, ToolRouter.requestFingerprint("self_workshop",JSONObject(fingerprint.substringAfter(':'))))
        assertTrue(SearchReceiptFeedback.requestsPrivateReply("self_workshop",args))
        assertFalse(SearchReceiptFeedback.requestsPrivateReply("self_workshop",JSONObject(args.toString()).put("reportToUser",false)))
        assertFalse(SearchReceiptFeedback.requestsPrivateReply("self_workshop",JSONObject(args.toString()).put("publish",false)))
        assertTrue(runCatching { WorkshopHtmlWorks.artworkBody(JSONObject(args.toString()).put("html","<p>另一份</p>")) }.isFailure)
    }
    @Test fun authoredHtmlIsNotWrappedInTheFallbackLetterAndOldLongTextStillWorks() {
        val customized = """<style>body{background:#321}</style><article><h1>亲手设计</h1><p>这一页由角色自己排版。</p></article>"""
        val html = WorkshopHtmlWorks.document(customized)
        assertTrue(html.contains(customized))
        assertFalse(html.contains("id=\"wk-note-sound\""))
        val old = "<article><h1>老信</h1><p>" + "正文<br/>".repeat(5600) + "</p></article>"
        assertTrue(WorkshopHtmlWorks.document(old).contains("class=\"wk-letter\""))
    }

    @Test fun automaticSpeechOmitsOnlyCompleteArtworkCardsAfterDirectiveCleanup() {
        val root = JSONObject()
        val card = WorkshopHtmlWorks.execute(root, create(publish = true)).first.getString("chatCard")
        fun speech(text: String) = com.jiacimu.lulu.ChatAutoVoicePlayback.automaticSpeechText(text)
        assertNull(speech(card))
        assertNull(speech(" ⟪QUOTE:123⟫$card "))
        assertNull(speech("⟪POKE_USER⟫"))
        assertEquals("你好", speech("⟪QUOTE:123⟫你好"))
        assertEquals("$card 这是一句说明", speech("$card 这是一句说明"))
        assertEquals("[作品|草稿|1]", speech("[作品|草稿|1]"))
        assertNotNull(WorkshopHtmlWorks.published(root, requireNotNull(WorkshopHtmlWorks.giftRef(card))))
    }

    @Test fun readAndReceiptRoundTripEachUtf8PageWithoutSplittingEmoji() {
        val root = JSONObject()
        val html = "<p>" + "甲".repeat(1796) + "🌙" + "乙".repeat(1797) + "🌊尾声</p>"
        val id = WorkshopHtmlWorks.execute(root, create(html = html)).first.getString("id")
        fun utf8(text: String) = String(text.toByteArray(Charsets.UTF_8), Charsets.UTF_8)
        val rebuilt = StringBuilder()
        for ((start, end) in listOf(0 to 1799, 1799 to 3598, 3598 to html.length)) {
            val (page, changed) = WorkshopHtmlWorks.execute(root, op("work_read", id).put("offset", start))
            assertFalse(changed)
            assertEquals(start, page.getInt("offset"))
            if (end == html.length) assertTrue(page.has("nextOffset") && page.isNull("nextOffset"))
            else assertEquals(end, page.getInt("nextOffset"))
            val delivered = JSONObject(utf8(page.toString())).getString("html")
            assertEquals(html.substring(start, end), delivered)
            rebuilt.append(delivered)
            page.remove("html")
            val receipt = utf8(WorkshopHtmlWorks.readFeedback(root, page))
            assertEquals(delivered, receipt.substringAfter('\n').substringBefore("\n下一页"))
            if (end < html.length) assertTrue(receipt.endsWith("nextOffset=$end"))
        }
        assertEquals(html, rebuilt.toString())
    }

    @Test fun legacySplitOffsetsAndStaleNextOffsetsRealignWithoutChangingTheDraft() {
        val root = JSONObject()
        val html = "<p>" + "甲".repeat(1796) + "🌙后文</p>"
        val id = WorkshopHtmlWorks.execute(root, create(html = html)).first.getString("id")
        val saved = root.toString()
        fun read(at: Int) = WorkshopHtmlWorks.execute(root, op("work_read", id).put("offset", at)).first
        val legacy = read(0).apply { remove("html"); put("nextOffset", 1800) }
        assertTrue(WorkshopHtmlWorks.readFeedback(root, legacy).endsWith("nextOffset=1799"))
        assertEquals(1799, read(1800).getInt("offset"))
        assertEquals("🌙后文</p>", read(1800).getString("html"))
        assertTrue(WorkshopHtmlWorks.readFeedback(root, legacy.put("offset", 1800)).contains("🌙后文</p>"))
        assertEquals(0, read(-1).getInt("offset"))
        assertEquals(html.length, read(Int.MAX_VALUE).getInt("offset"))
        assertEquals("", read(html.length).getString("html"))
        assertEquals(saved, root.toString())
    }

    @Test fun readFeedbackRequiresCurrentExactVersionAndProvidesOnlyRequestedPage() {
        val root = JSONObject()
        val html = "<p>" + "甲".repeat(2500) + "尾部</p>"
        val draft = SelfWorkshop.execute("owner",root,create(html = html)).first
        val id = draft.getString("id")
        val read = SelfWorkshop.execute("owner",root,op("work_read",id)).first
        assertEquals(1800,read.getString("html").length)
        val receipt = JSONObject(read.toString()).apply { remove("html") }
        assertTrue(WorkshopHtmlWorks.readFeedback(root,receipt).contains("甲".repeat(100)))
        val next = SelfWorkshop.execute("owner",root,op("work_read",id).put("offset",read.getInt("nextOffset"))).first
        assertTrue(next.getString("html").contains("尾部"))
        SelfWorkshop.execute("owner",root,op("work_revise",id).put("title","新").put("html","<p>新内容</p>"))
        assertFalse(WorkshopHtmlWorks.readFeedback(root,receipt).contains("甲"))
    }

    @Test fun catalogueSeparatesPublishedWorksFromActualPrivateChatDelivery() {
        val root = JSONObject()
        val created = SelfWorkshop.execute("owner", root, create(publish = true)).first
        val id = created.getString("id")
        val ref = requireNotNull(WorkshopHtmlWorks.giftRef(created.getString("chatCard")))
        val listArgs = JSONObject().put("op", "work_list")
        fun entry(delivered: Set<WorkshopHtmlWorks.GiftRef>): JSONObject =
            WorkshopHtmlWorks.addDeliveryFacts(SelfWorkshop.execute("owner", root, listArgs).first, delivered)
                .getJSONArray("works").getJSONObject(0)
        assertEquals("not_delivered", entry(emptySet()).getString("deliveryStatus"))
        assertTrue(WorkshopHtmlWorks.context(root).contains("已发布但未送达私聊"))
        assertEquals("delivered", entry(setOf(ref)).getString("deliveryStatus"))
        assertEquals("unknown", entry(setOf(ref)).getString("openedStatus"))
        assertTrue(WorkshopHtmlWorks.context(root, setOf(ref)).contains("已送达私聊（是否打开未知）"))
        val revise = op("work_revise", id).put("title", "新版作品").put("html", "<p>新内容</p>")
        SelfWorkshop.execute("owner", root, revise)
        val newer = entry(setOf(ref))
        assertEquals("not_delivered", newer.getString("deliveryStatus"))
        assertTrue(newer.getString("deliveryFact").contains("旧版v1已送达"))
        val read = SelfWorkshop.execute("owner", root, op("work_read", id, 2)).first
        assertEquals("not_delivered", WorkshopHtmlWorks.addDeliveryFacts(read, setOf(ref)).getString("deliveryStatus"))
    }
}
