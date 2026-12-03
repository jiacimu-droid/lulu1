package com.jiacimu.lulu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(manifest = org.robolectric.annotation.Config.NONE, sdk = [28])
class Live2DMotionCatalogTest {
    private val available = (0..49).map { "LuluWolf" to it }
    private val catalog = Live2DCatalogTestFixture.catalog(available)
    private val entries = catalog.entries.filterKeys { it.first == "LuluWolf" }.mapKeys { it.key.second }

    private val realExpressions = setOf("兽耳", "吐舌", "星星眼", "流泪", "爱心眼", "耳机", "脸红", "脸黑", "麦")
    private val realTouches = setOf(
        "beast-ear:stroke", "hair:stroke", "cheek:stroke", "cheek:slap",
        "nose:tap", "forehead:stroke", "chest:tap",
    )

    @Test fun catalogCoversWholeWolfPackExactlyOnce() {
        assertEquals((0..49).toSet(), entries.keys)
        assertEquals(50, entries.values.distinctBy { it.name }.size)
    }

    @Test fun kissIsAnExplicitCharacterSelectableWolfMotion() {
        val kiss = entries[48]
        assertEquals("贴屏亲亲", kiss?.name)
        assertTrue(kiss?.fits?.contains("镜头") == true)
        assertTrue((kiss?.face?.get("pout") ?: 0f) > 0.8f)
    }

    @Test fun approachIsNeutralAndSeparateFromKiss() {
        val approach = entries[49]
        assertEquals("靠近屏幕", approach?.name)
        assertTrue(approach?.fits?.contains("动作本身没有预设情绪") == true)
        assertEquals(null, approach?.expression)
        assertTrue(approach?.face?.isEmpty() == true)
        assertTrue(entries[48]?.name != approach?.name)
        assertTrue(catalog.describe("LuluWolf", 49)?.contains("打量") == true)
    }

    @Test fun everyEntryHasUsableNameFitsAndRealReferences() {
        for ((_, entry) in entries) {
            assertTrue(entry.name.isNotBlank())
            assertTrue(entry.fits.isNotBlank())
            // Same emotion, different clips: the fits text must say what the
            // body actually does, or the role cannot tell the clips apart.
            assertTrue(entry.fits.contains("动作是"))
            entry.expression?.let { assertTrue(it in realExpressions) }
            entry.touch?.let { assertTrue(it in realTouches) }
        }
    }

    @Test fun describeNamesWolfMotionsAndPassesOthersThrough() {
        assertEquals(
            "LuluWolf#19=咯咯笑轻颤（被逗笑、忍不住噗嗤笑时；动作是下巴轻轻点动几下，躯干慢半拍跟着细颤，越笑越轻，头不机械地左右摇；神态：笑眯眯、忍笑时眼角轻弯）",
            catalog.describe("LuluWolf", 19),
        )
        assertEquals(
            "LuluWolf#20=难过垂头（难过、低落、叹气时；动作是头慢慢垂下去停住，半天才抬回来，幅度深；配流泪；神态：眉眼低垂、嘴角下压）",
            catalog.describe("LuluWolf", 20),
        )
        assertNull(catalog.describe("LuluWolf", 99))
        assertNull(catalog.describe("Lulu", 0))
    }

    @Test fun everydayEmotionalRepertoireStillKeepsAllOriginalMotionIdsAvailable() {
        val available = (0..49).map { "LuluWolf" to it }
        val sections = catalog.selectionSections(available)
        val primary = sections.filterNot { it.supplementary }
        assertEquals(6, primary.size)
        assertEquals(25, primary.sumOf { it.motions.size })
        assertEquals(25, catalog.everydayIds.size)
        assertEquals(50, sections.flatMap { it.motions }.distinct().size)
        assertEquals(available.toSet(), sections.flatMap { it.motions }.toSet())
        assertTrue(sections.last().supplementary)
        // "Change of head direction" alone is not an everyday emotional cue.
        assertTrue(("LuluWolf" to 18) in sections.last().motions)
        assertTrue(("LuluWolf" to 10) in sections.last().motions)
        assertTrue(("LuluWolf" to 34) in primary.flatMap { it.motions })
        assertTrue(("LuluWolf" to 35) in sections.last().motions)
        assertTrue(("LuluWolf" to 24) in sections.last().motions)
        assertTrue(("LuluWolf" to 48) in primary.flatMap { it.motions })
        assertTrue(("LuluWolf" to 49) in primary.flatMap { it.motions })
    }

    @Test fun compactMotionCatalogueRetainsEveryRealMotionAndItsName() {
        val actual = listOf("Rig" to 0, "Rig" to 1, "Extra" to 5)
        val details = "细节说明、动作适用情境、身体姿态以及附加神态。".repeat(60)
        val model = Live2DMotionCatalog.ModelCatalog(
            entries = mapOf(
                ("Rig" to 0) to Live2DMotionCatalog.Entry("开心", details),
                ("Rig" to 1) to Live2DMotionCatalog.Entry("认真倾听", details),
            ),
            sections = listOf(Live2DMotionCatalog.MotionSection("情绪与互动", actual.take(2))),
        )
        val full = model.selectionGuide(actual)
        val compact = model.selectionGuide(actual, compact = true)
        assertTrue(full.length > compact.length)
        assertTrue(compact.contains("情绪与互动"))
        assertTrue(compact.contains("Rig#0=开心"))
        assertTrue(compact.contains("Rig#1=认真倾听"))
        assertTrue(compact.contains("Extra#5"))
        assertFalse(compact.contains(details))
        assertFalse(compact.contains("Rig#2"))
    }

    @Test fun motionGuideDescribesEmotionAndStatesBeforeOptionalVariants() {
        val guide = catalog.selectionGuide((0..49).map { "LuluWolf" to it })
        assertTrue(guide.contains("情绪·开心与亲近："))
        assertTrue(guide.contains("交互·距离与注视："))
        assertTrue(guide.contains("LuluWolf#49=靠近屏幕"))
        assertTrue(guide.contains("情绪·害羞、失落与担忧："))
        assertTrue(guide.contains("情绪·受惊与抗拒："))
        assertTrue(guide.contains("交流·倾听与回应："))
        assertTrue(guide.contains("状态·休息与放松："))
        assertTrue(guide.contains("LuluWolf#34=认真侧耳倾听"))
        assertTrue(guide.contains("LuluWolf#18=舒展换姿势"))
        assertTrue(guide.indexOf("情绪·开心与亲近") < guide.indexOf("补充·方向镜像"))
        assertTrue(guide.contains("\n"))
    }

    @Test fun motionGroupingPreservesThirdPartyAndPartialModelManifest() {
        val available = listOf("Other" to 7, "LuluWolf" to 34,
            "LuluWolf" to 48, "LuluWolf" to 10)
        val sections = catalog.selectionSections(available)
        assertEquals(available.toSet(), sections.flatMap { it.motions }.toSet())
        assertTrue(sections.last().supplementary)
        assertTrue(("Other" to 7) in sections.last().motions)
        assertTrue(("LuluWolf" to 10) in sections.last().motions)
        val unrelated = Live2DMotionCatalog.ModelCatalog().selectionGuide(listOf("Custom" to 2))
        assertTrue(unrelated.contains("Custom#2"))
        assertTrue(!unrelated.contains("LuluWolf"))
    }

    @Test fun facePresetsOnlyUseRealChannelsInRangeAndMatchTheirNotes() {
        val positive = setOf("eyeOpen", "eyeSmile", "squint", "cheekPuff", "pout")
        val channels = Live2DVisualActionBus.faceChannels.keys
        for ((_, entry) in entries) {
            assertEquals(entry.face.isNotEmpty(), entry.faceNote != null)
            for ((key, value) in entry.face) {
                assertTrue(key in channels)
                val min = if (key in positive) 0f else -1f
                assertTrue(value in min..1f)
            }
        }
    }
}
