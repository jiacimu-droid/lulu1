package com.jiacimu.lulu.data

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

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
}
