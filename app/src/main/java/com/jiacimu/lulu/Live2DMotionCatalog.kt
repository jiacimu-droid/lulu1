package com.jiacimu.lulu

import org.json.JSONObject

/** The imported skin owns descriptions, optional expression/face combinations,
 * grouping, and neutral fallback clips. No global model identity or motion IDs. */
internal object Live2DMotionCatalog {
    data class Entry(
        val name: String,
        val fits: String,
        val expression: String? = null,
        val touch: String? = null,
        val face: Map<String, Float> = emptyMap(),
        val faceNote: String? = null,
    )
    data class MotionSection(val title: String, val motions: List<Pair<String, Int>>,
        val supplementary: Boolean = false)
    data class ModelCatalog(
        val entries: Map<Pair<String, Int>, Entry> = emptyMap(),
        val sections: List<MotionSection> = emptyList(),
        val floor: List<Pair<String, Int>> = emptyList(),
        val kiss: Pair<String, Int>? = null,
    ) {
        val everydayIds: Set<Pair<String,Int>> get() = sections.flatMap { it.motions }.toSet()
        fun describe(group: String, index: Int): String? {
            val entry = entries[group to index] ?: return null
            return buildString {
                append("$group#$index=${entry.name}")
                if (entry.fits.isNotBlank()) {
                    append("（${entry.fits}")
                    entry.expression?.let { append("；配$it") }
                    entry.faceNote?.let { append("；神态：$it") }
                    append("）")
                }
            }
        }
        fun selectionSections(available: List<Pair<String, Int>>): List<MotionSection> {
            val actual = available.distinct()
            val present = actual.toSet()
            val seen = mutableSetOf<Pair<String,Int>>()
            val daily = sections.mapNotNull { section ->
                val matches = section.motions.filter { it in present && seen.add(it) }
                matches.takeIf { it.isNotEmpty() }?.let { section.copy(motions=it) }
            }
            val supplemental = actual.filterNot { it in seen }
            return daily + supplemental.takeIf { it.isNotEmpty() }?.let {
                listOf(MotionSection("补充·方向镜像、轻微姿态与导入动作", it, true))
            }.orEmpty()
        }
        fun selectionGuide(available: List<Pair<String,Int>>, compact: Boolean = false): String =
            selectionSections(available).joinToString("\n") { section ->
                val clips = section.motions.joinToString("、") { (group,index) ->
                    val entry = entries[group to index]
                    // Exceptional transport fallback only: retain EVERY real
                    // action identifier, its authored name and its semantic
                    // group. Optional long rig explanations need not be sent twice.
                    if ((compact || section.supplementary) && entry != null) "$group#$index=${entry.name}"
                    else describe(group,index) ?: "$group#$index"
                }
                "${section.title}：$clips"
            }
    }
    fun fromManifest(manifest: JSONObject, available: List<Pair<String,Int>>): ModelCatalog {
        val profiles = manifest.optJSONObject("luluResolvedRigProfiles")
        val rig = profiles?.optJSONObject("rig")
        val interaction = profiles?.optJSONObject("interaction")
        val group = rig?.optString("motionGroup").orEmpty()
        val groups = manifest.optJSONObject("FileReferences")?.optJSONObject("Motions")
        val present = available.toSet()
        val entries = linkedMapOf<Pair<String,Int>,Entry>()
        for ((g,i) in available) {
            val file = groups?.optJSONArray(g)?.optJSONObject(i)?.optString("File").orEmpty()
            val name = file.substringAfterLast('/').removeSuffix(".motion3.json").take(128)
            if (name.isNotBlank()) entries[g to i] = Entry(name,"")
        }
        val catalog = rig?.optJSONArray("motionCatalog")
        if (group.isNotBlank() && catalog != null) for (i in 0 until minOf(catalog.length(),3000)) {
            val item = catalog.optJSONObject(i) ?: continue
            val index = item.optInt("index",-1)
            val key = group to index
            if (key !in present) continue
            val expected = groups?.optJSONArray(group)?.optJSONObject(index)?.optString("File").orEmpty()
            if (expected.isBlank() || item.optString("file") != expected) continue
            val name = item.optString("name").trim().take(128)
            if (name.isBlank()) continue
            val face = linkedMapOf<String,Float>()
            item.optJSONObject("face")?.let { obj ->
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k=keys.next()
                    if (k !in Live2DVisualActionBus.faceChannels) continue
                    val v=obj.optDouble(k,Double.NaN)
                    val min=if (k in setOf("eyeOpen","eyeSmile","squint","cheekPuff","pout")) 0.0 else -1.0
                    if(v.isFinite() && v in min..1.0) face[k]=v.toFloat()
                }
            }
            fun optional(k:String,limit:Int)=item.optString(k).trim().take(limit).takeIf(String::isNotBlank)
            entries[key]=Entry(name, item.optString("fits").take(512), optional("expression",128),
                optional("touch",128),face,optional("faceNote",256))
        }
        val sections=mutableListOf<MotionSection>()
        rig?.optJSONArray("motionSections")?.let { a ->
            for(i in 0 until minOf(a.length(),128)) {
                val item=a.optJSONObject(i) ?: continue
                val title=item.optString("title").trim().take(128)
                val ids=item.optJSONArray("indices") ?: continue
                val motions=(0 until minOf(ids.length(),3000)).map { group to ids.optInt(it,-1) }
                    .filter { it in present }.distinct()
                if(title.isNotBlank() && motions.isNotEmpty()) sections.add(MotionSection(title,motions))
            }
        }
        val floor=rig?.optJSONArray("livenessFloorIndices")?.let { ids ->
            (0 until minOf(ids.length(),128)).map { group to ids.optInt(it,-1) }.filter { it in present }.distinct()
        }.orEmpty()
        val kiss=interaction?.takeIf { it.optString("motionGroup")==group }
            ?.optJSONObject("proximity")?.optJSONObject("kiss")?.let { group to it.optInt("index",-1) }
            ?.takeIf { it in present }
        return ModelCatalog(entries,sections,floor,kiss)
    }
}
