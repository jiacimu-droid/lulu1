package com.jiacimu.lulu.data

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class WorkshopGiftPublicationTest {
    @Test fun sameBytesAfterWithdrawalMustNotReopenOldClick() {
        val body = """{"workshopHtmlWorks":[{"id":"card","published":{"version":1,"title":"a","html":"<p>a</p>","updatedAt":"same"}}]}"""
        val root = JSONObject(body)
        val ref = WorkshopHtmlWorks.GiftRef("card", 1)
        val first = WorkshopHtmlWorks.giftViewSnapshot(body, root)
        val clicked = first.instances.getValue(ref)
        assertSame(clicked, WorkshopHtmlWorks.giftViewSnapshot(body, JSONObject(body), first).instances.getValue(ref))
        val unreleased = WorkshopHtmlWorks.giftViewSnapshot("{}", JSONObject(), first)
        assertTrue(unreleased.instances.isEmpty())
        val republished = WorkshopHtmlWorks.giftViewSnapshot(body, JSONObject(body), unreleased)
        assertNotSame(clicked, republished.instances.getValue(ref))
        assertEquals(body, republished.raw)
    }

    @Test fun fullShelfKeepsFirstActiveRowAndComparesPublicationWithoutSerializingHtml() {
        val rows = org.json.JSONArray()
        fun row(id: String, retired: Boolean, withPublication: Boolean) =
            JSONObject().put("id", id).put("retired", retired).apply {
                if (withPublication) put("published", JSONObject().put("version", 1)
                    .put("title", id).put("html", "x".repeat(48_000)))
            }
        repeat(160) { rows.put(row("archived-$it", true, false)) }
        repeat(36) { rows.put(row("active-$it", false, true)) }
        rows.put(row("active-0", false, true).apply { getJSONObject("published").put("html", "later duplicate") })
        rows.put(row("only-draft", false, false))
        rows.put(row("only-draft", false, true))
        rows.put(row("archived-0", false, true))
        val root = JSONObject().put("workshopHtmlWorks", rows)
        val first = WorkshopHtmlWorks.giftViewSnapshot(root.toString(), root)
        assertEquals(37, first.instances.size)
        assertFalse(first.instances.containsKey(WorkshopHtmlWorks.GiftRef("only-draft", 1)))
        assertTrue(first.instances.containsKey(WorkshopHtmlWorks.GiftRef("archived-0", 1)))
        rows.getJSONObject(196).getJSONObject("published").put("html", "edited ignored duplicate")
        rows.getJSONObject(160).put("draft", JSONObject().put("version", 2))
        val afterDraft = WorkshopHtmlWorks.giftViewSnapshot(root.toString(), root, first)
        first.instances.forEach { (ref, token) -> assertSame(token, afterDraft.instances[ref]) }
        rows.getJSONObject(160).getJSONObject("published").put("html", "changed")
        val changed = WorkshopHtmlWorks.giftViewSnapshot(root.toString(), root, afterDraft)
        val affected = WorkshopHtmlWorks.GiftRef("active-0", 1)
        assertNotSame(afterDraft.instances[affected], changed.instances[affected])
        afterDraft.instances.filterKeys { it != affected }.forEach { (ref, token) ->
            assertSame(token, changed.instances[ref])
        }
    }

    @Test fun successfulWorkshopOperationsUpdateTheObservedGiftWithoutTouchingItsCardIdentity() {
        CharacterLifeStore.initialize(RuntimeEnvironment.getApplication())
        val role = "local-gift-publication-fixture"
        fun op(operation: String, id: String = "") = JSONObject().put("op", operation).put("id", id)
        val made = CharacterLifeStore.executeWorkshop(role, op("work_create")
            .put("title","fixture").put("text","fixture").put("publish", true))
        val id = made.getString("id")
        val ref = WorkshopHtmlWorks.GiftRef(id, 1)
        assertNull(CharacterLifeStore.giftViews.value[role])
        CharacterLifeStore.subscribeGiftView(role)
        fun current() = CharacterLifeStore.giftViews.value[role]?.instances?.get(ref)
        val clicked = checkNotNull(current())
        CharacterLifeStore.executeWorkshop(role, op("work_publish", id).put("expectedVersion",1))
        assertSame(clicked, current())
        CharacterLifeStore.executeWorkshop(role, op("work_revise", id).put("expectedVersion",1)
            .put("title","new draft").put("text","fixture").put("publish",false))
        assertSame(clicked, current())
        CharacterLifeStore.executeWorkshop(role, op("work_unpublish", id))
        assertNull(current())
        // A new publication of a newer draft cannot authorize opening the v1 card.
        CharacterLifeStore.executeWorkshop(role, op("work_publish", id).put("expectedVersion",2))
        assertNull(current())
        assertNotNull(CharacterLifeStore.giftViews.value[role]?.instances?.get(WorkshopHtmlWorks.GiftRef(id,2)))
        CharacterLifeStore.executeWorkshop(role, op("work_retire", id))
        assertTrue(CharacterLifeStore.giftViews.value.getValue(role).instances.isEmpty())
        CharacterLifeStore.unsubscribeGiftView(role)
    }

    @Test fun failedCommitKeepsGestureAuthorityAndPreferenceRebindingRevokesIt() {
        val app = RuntimeEnvironment.getApplication()
        fun wrapper(name:String): android.content.Context = object:android.content.ContextWrapper(app) {
            override fun getApplicationContext()=this
            override fun getSharedPreferences(n:String?,m:Int)=app.getSharedPreferences(name,0)
        }
        val role="local-transaction"
        var reject=false
        val data=app.getSharedPreferences("synthetic-watch-transaction",0)
        val wrapped=object:android.content.SharedPreferences by data {
            override fun edit():android.content.SharedPreferences.Editor {
                val delegate=data.edit()
                return object:android.content.SharedPreferences.Editor by delegate {
                    override fun putString(key: String?, value: String?): android.content.SharedPreferences.Editor {
                        delegate.putString(key, value)
                        return this
                    }
                    override fun commit():Boolean = if(reject) false else delegate.commit()
                }
            }
        }
        val context=object:android.content.ContextWrapper(app) {
            override fun getApplicationContext()=this
            override fun getSharedPreferences(n:String?,m:Int)=wrapped
        }
        CharacterLifeStore.initialize(context)
        fun work(owner:String)=CharacterLifeStore.executeWorkshop(owner,JSONObject().put("op","work_create")
            .put("title","fixture").put("text","synthetic").put("publish",true)).getString("id")
        val id=work(role)
        val ref=WorkshopHtmlWorks.GiftRef(id,1)
        assertNull(CharacterLifeStore.giftViews.value[role])
        CharacterLifeStore.subscribeGiftView(role)
        CharacterLifeStore.subscribeGiftView(role)
        val clicked=CharacterLifeStore.giftViews.value.getValue(role).instances.getValue(ref)
        val other=work("another-role")
        assertSame(clicked,CharacterLifeStore.giftViews.value.getValue(role).instances.getValue(ref))
        assertFalse(CharacterLifeStore.giftViews.value.getValue(role).instances.containsKey(WorkshopHtmlWorks.GiftRef(other,1)))
        reject=true
        assertTrue(runCatching { CharacterLifeStore.executeWorkshop(role,JSONObject()
            .put("op","work_unpublish").put("id",id)) }.isFailure)
        assertSame(clicked,CharacterLifeStore.giftViews.value.getValue(role).instances.getValue(ref))
        CharacterLifeStore.initialize(wrapper("isolated-alternate-pref"))
        assertTrue(CharacterLifeStore.giftViews.value.getValue(role).instances.isEmpty())
        assertNull(CharacterLifeStore.giftViews.value["another-role"])
        reject=false
        CharacterLifeStore.initialize(context)
        assertNotSame(clicked,CharacterLifeStore.giftViews.value.getValue(role).instances.getValue(ref))
        CharacterLifeStore.unsubscribeGiftView(role)
        assertNotNull(CharacterLifeStore.giftViews.value[role])
        CharacterLifeStore.unsubscribeGiftView(role)
        assertNull(CharacterLifeStore.giftViews.value[role])
    }
}
