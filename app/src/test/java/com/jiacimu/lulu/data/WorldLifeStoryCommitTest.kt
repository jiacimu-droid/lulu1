package com.jiacimu.lulu.data

import android.content.Context
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class WorldLifeStoryCommitTest {
    private fun story(a: String, b: String, status: String = "成为合作伙伴"): JSONObject =
        JSONObject("""
        {"plot":{"events":[{"actorId":"$a","dialogue":"我们一起做这件事吧","action":""},
        {"actorId":"$b","dialogue":"好，我也愿意","action":"笑了"}],
        "outcome":"双方约定合作",
        "roles":[{"characterId":"$a","innerThought":"原来他挺可靠的","emotion":{"feeling":"开心","cause":"对方答应"},
        "relationships":[{"targetId":"$b","interpretation":"可靠","reason":"愿意合作","dimensions":{"trust":"up"}}]},
        {"characterId":"$b","innerThought":"其实刚才有点紧张","emotion":{"feeling":"放松","cause":"谈开了"},
        "relationships":[{"targetId":"$a","interpretation":"好相处","reason":"主动提出合作"}]}],
        "publicRelationships":[{"firstId":"$a","secondId":"$b","status":"$status","basis":"两人公开同意"}]}}
        """.trimIndent())

    @Test fun plotRequiresAllActualRolesAndRejectsUnknownActorOrTarget() {
        val names = mapOf("a" to "甲", "b" to "乙")
        val root = story("a","b")
        val plot = WorldLifeStoryCommit.parse(root, names.keys, names)!!
        assertTrue(plot.publicText.contains("甲：我们一起做这件事吧"))
        assertFalse(plot.publicText.contains("原来他挺可靠的"))
        assertFalse(plot.publicText.contains("其实刚才有点紧张"))
        assertEquals("成为合作伙伴", plot.relationships.single().status)
        val badActor = story("a","b").apply {
            getJSONObject("plot").getJSONArray("events").getJSONObject(0).put("actorId","user")
        }
        assertNull(WorldLifeStoryCommit.parse(badActor, names.keys, names))
        val badTarget = story("a","b").apply {
            getJSONObject("plot").getJSONArray("roles").getJSONObject(0)
                .getJSONArray("relationships").getJSONObject(0).put("targetId","outsider")
        }
        assertNull(WorldLifeStoryCommit.parse(badTarget, names.keys, names))
        val missing = story("a","b").apply { getJSONObject("plot").getJSONArray("roles").remove(1) }
        assertNull(WorldLifeStoryCommit.parse(missing, names.keys, names))
        assertNull(WorldLifeEpisodeComposer.parseCanonicalComposition("这段小说有完整正文，但是没有可以提交的结构化剧情。".repeat(4),"","a","甲"))
    }

    @Test fun twoSuccessivePlotsPersistSeparateMindsAndLatestMutualRelationship() {
        val context = RuntimeEnvironment.getApplication() as Context
        MemoryTestEnvironment.release()
        com.jiacimu.lulu.LuluRepositories.initialize(context)
        SharedExperienceTimeline.initialize(context)
        CharacterInnerLifeStore.initialize(context)
        WorldLifeEpisodeStore.initialize(context)
        val a = "story-a-" + UUID.randomUUID()
        val b = "story-b-" + UUID.randomUUID()
        val names = mapOf(a to "甲", b to "乙")
        val start = Instant.now().minusSeconds(120)
        val firstSession = "story-test-" + UUID.randomUUID()
        val secondSession = "story-test-" + UUID.randomUUID()
        fun anchors(session: String, at: Instant): Map<String,List<SharedTimelineEvent>> =
            names.keys.associateWith { role ->
                val id = "anchor-$session-$role"
                SharedExperienceTimeline.record(id, role, "数字世界", "世界", "两人在场", at,
                    triggerExtraction = false, sessionId = session, evidenceKind = EventEvidenceKind.Observation)
                SharedExperienceTimeline.eventsByIds(role, listOf(id))
            }
        try {
            val first = anchors(firstSession, start)
            val raw = story(a,b).toString()
            val plot = WorldLifeStoryCommit.parse(JSONObject(raw), names.keys, names)!!
            val prepared = WorldLifeEpisodeStore.prepareStory(firstSession, first, raw, start)!!
            assertEquals(raw, WorldLifeEpisodeStore.pendingStory(firstSession, first)?.raw)
            val links = WorldLifeStoryCommit.commit(plot, first, firstSession, prepared.at)!!
            assertEquals(links, WorldLifeStoryCommit.commit(plot, first, firstSession, prepared.at))
            assertEquals("可靠", CharacterSocialRelationship.perspective(a,b)?.impression)
            assertEquals("好相处", CharacterSocialRelationship.perspective(b,a)?.impression)
            assertEquals("开心", CharacterInnerLifeStore.snapshot(a).optJSONObject("emotion")?.optString("feeling"))
            assertEquals("放松", CharacterInnerLifeStore.snapshot(b).optJSONObject("emotion")?.optString("feeling"))
            assertTrue(CharacterInnerLifeStore.snapshot(a).toString().contains("原来他挺可靠的"))
            assertFalse(CharacterInnerLifeStore.snapshot(a).toString().contains("其实刚才有点紧张"))
            assertEquals("成为合作伙伴", WorldLifeStoryCommit.currentRelationship(a,b,listOf(firstSession)))
            assertEquals(plot.publicText, WorldLifeStoryCommit.sharedContext(firstSession,listOf(a,b)))
            assertEquals("", WorldLifeStoryCommit.sharedContext(firstSession,listOf(a,"absent")))
            val second = anchors(secondSession,start.plusSeconds(60))
            val next = WorldLifeStoryCommit.parse(story(a,b,"成为互相信任的朋友"),names.keys,names)!!
            assertNotNull(WorldLifeStoryCommit.commit(next,second,secondSession,start.plusSeconds(60)))
            assertEquals("成为互相信任的朋友", WorldLifeStoryCommit.currentRelationship(a,b,listOf(firstSession,secondSession)))
            SharedExperienceTimeline.deleteEvent(second.getValue(a).first().id)
            assertEquals("成为合作伙伴", WorldLifeStoryCommit.currentRelationship(a,b,listOf(firstSession,secondSession)))
            assertEquals("", WorldLifeStoryCommit.sharedContext(secondSession,listOf(a,b)))
        } finally {
            WorldLifeEpisodeStore.finishStory(firstSession)
            WorldLifeEpisodeStore.clear(a)
            WorldLifeEpisodeStore.clear(b)
            CharacterInnerLifeStore.clear(a)
            CharacterInnerLifeStore.clear(b)
            MemoryTestEnvironment.release()
        }
    }
}
