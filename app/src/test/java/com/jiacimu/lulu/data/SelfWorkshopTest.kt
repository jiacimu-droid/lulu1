package com.jiacimu.lulu.data

import com.jiacimu.lulu.core.MemoryEntry
import com.jiacimu.lulu.core.MemoryKind
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class SelfWorkshopTest {
    private fun create(expected: Int = 7) = JSONObject("""{"op":"create","title":"sum","purpose":"add values","program":["a","b","+"],"tests":[{"inputs":{"a":2,"b":5},"expected":$expected},{"inputs":{"a":0,"b":1},"expected":1}]}""")

    @Test fun actualComputationAndVersioning() {
        val root = JSONObject()
        val saved = SelfWorkshop.execute("role", root, create()).first
        val id = saved.getString("id")
        val run = JSONObject("""{"op":"run","id":"$id","inputs":{"a":9,"b":4}}""")
        assertEquals(13.0, SelfWorkshop.execute("role",root,run).first.getDouble("value"),0.0)
        assertTrue(runCatching { SelfWorkshop.execute("other",JSONObject(),run) }.isFailure)
        val revision = create().put("op","revise").put("id",id)
        assertEquals(2, SelfWorkshop.execute("role",root,revision).first.getInt("version"))
        val rollback = JSONObject().put("op","rollback").put("id",id).put("version",1)
        assertEquals(3,SelfWorkshop.execute("role",root,rollback).first.getInt("version"))
        SelfWorkshop.execute("role",root,JSONObject().put("op","retire").put("id",id))
        assertTrue(runCatching { SelfWorkshop.execute("role",root,run) }.isFailure)
    }

    @Test fun rejectUntestedOrUnsafeProgramsWithoutPersisting() {
        val root = JSONObject()
        assertTrue(runCatching { SelfWorkshop.execute("role",root,create(8)) }.isFailure)
        assertFalse(root.has("workshopTools"))
        assertTrue(runCatching { SelfWorkshop.calculate(JSONArray("[1,0,\"/\"]"),JSONObject()) }.isFailure)
        assertTrue(runCatching { SelfWorkshop.calculate(JSONArray("[\"os.system\"]"),JSONObject()) }.isFailure)
        assertTrue(runCatching { SelfWorkshop.calculate(JSONArray("[1,2]"),JSONObject()) }.isFailure)
    }

    @Test fun candidateTestsReturnActualOutputAndErrorWithoutChangingActiveVersion() {
        val root = JSONObject()
        val id = SelfWorkshop.execute("role", root, create()).first.getString("id")
        val before = root.toString()
        val candidate = create().put("op", "test").put("id", id)
            .put("program", JSONArray("""["b","a","/"]"""))
        val (result, changed) = SelfWorkshop.execute("role", root, candidate)
        assertFalse(changed)
        assertFalse(result.getBoolean("passed"))
        val samples = result.getJSONArray("samples")
        assertEquals(2.5, samples.getJSONObject(0).getDouble("actual"), 0.0)
        assertTrue(samples.getJSONObject(1).getString("error").isNotBlank())
        assertEquals(before, root.toString())
        val run = JSONObject("""{"op":"run","id":"$id","inputs":{"a":2,"b":5}}""")
        assertEquals(7.0, SelfWorkshop.execute("role", root, run).first.getDouble("value"), 0.0)
    }

    @Test fun compositeConditionsRequireEvidenceAndInhibitionWins() {
        val a = SelfWorkshop.ReceiptCondition("capture_screen","","succeeded")
        val b = SelfWorkshop.ReceiptCondition("background_phone","action=observe","failed")
        val c = SelfWorkshop.ReceiptCondition("background_phone","action=observe","succeeded")
        assertFalse(SelfWorkshop.matchConditions("all",listOf(a,b),emptyList(),listOf(a)))
        assertTrue(SelfWorkshop.matchConditions("all",listOf(a,b),emptyList(),listOf(b,a)))
        assertTrue(SelfWorkshop.matchConditions("any",listOf(a,b),emptyList(),listOf(b)))
        assertFalse(SelfWorkshop.matchConditions("sequence",listOf(a,b),emptyList(),listOf(b,a)))
        assertTrue(SelfWorkshop.matchConditions("sequence",listOf(a,b),emptyList(),listOf(a,b)))
        assertFalse(SelfWorkshop.matchConditions("all",listOf(a,b),listOf(c),listOf(a,b,c)))
        assertFalse(SelfWorkshop.matchConditions("sequence",listOf(a,a),emptyList(),listOf(a)))
        assertFalse(SelfWorkshop.matchConditions("all",listOf(a,a),emptyList(),listOf(a)))
    }

    @Test fun oldConditionsAloneCannotTriggerCrossFrameAdvice() {
        val a = SelfWorkshop.ReceiptCondition("capture_screen","","succeeded")
        val b = SelfWorkshop.ReceiptCondition("web_search","","succeeded")
        val inhibit = SelfWorkshop.ReceiptCondition("capture_screen","","failed")
        assertTrue(SelfWorkshop.windowMatches("sequence",listOf(a,b),emptyList(),listOf(b),listOf(a,b)))
        assertFalse(SelfWorkshop.windowMatches("sequence",listOf(a,b),emptyList(),emptyList(),listOf(a,b)))
        assertFalse(SelfWorkshop.windowMatches("sequence",listOf(a,b),emptyList(),listOf(b),listOf(b,a)))
        assertFalse(SelfWorkshop.windowMatches("all",listOf(a,b),listOf(inhibit),listOf(b),listOf(a,b,inhibit)))
    }

    @Test fun contextualHintDoesNotResurrectDeletedMemory() {
        val now = Instant.parse("2026-11-30T00:00:00Z")
        val memory = MemoryEntry("a", "role", "old experience", MemoryKind.Timeline,
            "evidence:a", now, now, 3, false, true, sourceRevisions = mapOf("a" to 1L))
        val root = JSONObject()
        SelfWorkshop.observeRead(root,memory,now)
        val revision = root.getJSONObject("workshopLastRead").getString("revision")
        root.put("workshopMemoryCues",JSONArray().put(JSONObject().put("id","a")
            .put("revision",revision).put("when","preparing a birthday surprise")))
        assertEquals(listOf("a"),SelfWorkshop.contextMatches(root,listOf(memory),"preparing a birthday surprise").map { it.id })
        assertTrue(SelfWorkshop.contextMatches(root,emptyList(),"preparing a birthday surprise").isEmpty())
        assertTrue(SelfWorkshop.contextMatches(root,listOf(memory.copy(sourceRevisions=mapOf("a" to 2L))),"preparing a birthday surprise").isEmpty())
        assertTrue(SelfWorkshop.contextMatches(root,listOf(memory),"weather forecast").isEmpty())
    }

    @Test fun withdrawnAssociationDoesNotRelearnUntilEvidenceChanges() {
        val now = Instant.parse("2026-11-30T00:00:00Z")
        fun memory(id: String) = MemoryEntry(id, "role", "memory $id", MemoryKind.Timeline,
            "evidence:$id", now, now, 3, false, true, sourceRevisions = mapOf(id to 1L))
        val from = memory("a")
        val to = memory("b")
        fun readPair(root: JSONObject, target: MemoryEntry, offset: Long) {
            SelfWorkshop.observeRead(root, from, now.plusSeconds(offset))
            SelfWorkshop.observeRead(root, target, now.plusSeconds(offset + 1))
        }
        val root = JSONObject()
        readPair(root, to, 0)
        readPair(root, to, 360)
        assertEquals(listOf("b"), SelfWorkshop.associations(root, listOf(from, to), listOf(from),
            now.plusSeconds(361)).map { it.memory.id })
        assertTrue(SelfWorkshop.removeAssociation(root, "a", "b", listOf(from, to).associateBy { it.id }))

        val restored = JSONObject(root.toString())
        readPair(restored, to, 720)
        readPair(restored, to, 1080)
        assertTrue(SelfWorkshop.associations(restored, listOf(from, to), listOf(from), now.plusSeconds(1081)).isEmpty())

        val revised = to.copy(sourceRevisions = mapOf("b" to 2L))
        readPair(restored, revised, 1440)
        readPair(restored, revised, 1800)
        assertEquals(listOf("b"), SelfWorkshop.associations(restored, listOf(from, revised), listOf(from),
            now.plusSeconds(1801)).map { it.memory.id })
    }
    @Test fun memoryReceiptReferencesCannotReturnRevisedOrMissingContent() {
        val now = Instant.parse("2026-11-30T00:00:00Z")
        val memory = MemoryEntry("a","role","private original",MemoryKind.Timeline,
            "evidence:a",now,now,3,false,true,sourceRevisions=mapOf("a" to 1L))
        val root = JSONObject()
        SelfWorkshop.observeRead(root,memory,now)
        val revision = root.getJSONObject("workshopLastRead").getString("revision")
        val refs = JSONArray().put(JSONObject().put("id","a").put("revision",revision))
        assertTrue(SelfWorkshop.renderMemoryRefs(refs,listOf(memory)).contains("private original"))
        assertFalse(SelfWorkshop.renderMemoryRefs(refs,emptyList()).contains("private original"))
        assertFalse(SelfWorkshop.renderMemoryRefs(refs,listOf(memory.copy(sourceRevisions=mapOf("a" to 2L)))).contains("private original"))
    }

    @Test fun jointUseRequiresExplicitDeliveredIdsAndRepeatedSeparatedObservations() {
        val now = Instant.parse("2026-11-30T00:00:00Z")
        fun memory(id: String) = MemoryEntry(id,"role","memory " + id,MemoryKind.Timeline,
            "evidence:" + id,now,now,3,false,true,sourceRevisions=mapOf(id to 1L))
        val a = memory("a")
        val b = memory("b")
        val raw = JSONObject().put("memoryUseIds",JSONArray(listOf("a","b"))).toString()
        assertEquals(listOf("a","b"),SelfWorkshop.reportedMemoryIds(raw,listOf("memory:a","memory:b")))
        assertTrue(SelfWorkshop.reportedMemoryIds(raw,listOf("memory:a")).isEmpty())
        assertTrue(SelfWorkshop.reportedMemoryIds("{}",listOf("memory:a","memory:b")).isEmpty())
        val root = JSONObject()
        assertTrue(SelfWorkshop.observeJointUse(root,listOf(a,b),now))
        assertTrue(SelfWorkshop.associations(root,listOf(a,b),listOf(a),now).isEmpty())
        assertFalse(SelfWorkshop.observeJointUse(root,listOf(a,b),now.plusSeconds(1)))
        assertTrue(SelfWorkshop.observeJointUse(root,listOf(a,b),now.plusSeconds(360)))
        assertEquals(listOf("b"),SelfWorkshop.associations(root,listOf(a,b),listOf(a),now.plusSeconds(361)).map { it.memory.id })
        assertTrue(SelfWorkshop.removeAssociation(root,"a","b",listOf(a,b).associateBy { it.id }))
        SelfWorkshop.observeJointUse(root,listOf(a,b),now.plusSeconds(720))
        assertTrue(SelfWorkshop.associations(root,listOf(a,b),listOf(a),now.plusSeconds(721)).isEmpty())
    }

}
