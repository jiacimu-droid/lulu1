package com.jiacimu.lulu

import org.json.JSONObject
import java.io.File

/** Regression data only; never included in main APK. */
internal object Live2DCatalogTestFixture {
    fun rig(): JSONObject = JSONObject(javaClass.getResourceAsStream("/live2d-catalog.json")!!.bufferedReader().use { it.readText() })
    fun attach(settings: File) {
        val manifest = JSONObject(settings.readText())
        File(settings.parentFile, "test-rig.json").writeText(rig().toString())
        manifest.put("LuluRigProfile", JSONObject().put("version",1).put("rig","test-rig.json"))
        settings.writeText(manifest.toString())
    }
    fun catalog(available: List<Pair<String,Int>>): Live2DMotionCatalog.ModelCatalog {
        val groups = JSONObject()
        for ((group, ids) in available.groupBy { it.first }) {
            val list = org.json.JSONArray()
            for (i in 0..ids.maxOf { it.second }) list.put(JSONObject().put("File","m$i.motion3.json"))
            groups.put(group,list)
        }
        return Live2DMotionCatalog.fromManifest(JSONObject()
            .put("FileReferences",JSONObject().put("Motions",groups))
            .put("luluResolvedRigProfiles",JSONObject().put("rig",rig())),available)
    }
}
