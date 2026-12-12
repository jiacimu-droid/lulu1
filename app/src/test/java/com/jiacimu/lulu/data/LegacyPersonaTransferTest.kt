package com.jiacimu.lulu.data

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Real stores and codec, private synthetic preferences. No actual owner data. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class LegacyPersonaTransferTest {
    private val people = MigratedDomainStores.characters
    private val life = CharacterLifeStore
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private val roles get() = app.getSharedPreferences("lulu_character_store", 0)
    private val lives get() = app.getSharedPreferences("lulu_character_life", 0)
    private val id = "role-A"
    private val state = "state_v1"
    private val core = "  保持原样的手写设定。\n"
    private val line = "  不能擅自改写。\n次行 🐾  "

    private fun person(id: String, text: String) = JSONObject().put("characterId", id)
        .put("persona", text).put("displayName", "name-$id").put("avatarUri", "avatar-$id")
        .put("defaultWorldBookIds", JSONArray().put("book-$id")).put("older-unknown-key", "retained")
    private fun root() = JSONObject().put("profile", JSONObject().put("traits", "unchanged").put("values", line))
        .put("phoneMemos", JSONArray().put("real note")).put("unknown", JSONObject().put("keep", true))
    private fun source() = JSONObject(requireNotNull(lives.getString(id, null)))
    private fun characters() = JSONArray(requireNotNull(roles.getString(state, null)))
    private fun putSource(json: JSONObject) = lives.edit().putString(id, json.toString()).commit()
    private fun reload(context: Context = app) {
        listOf(people, life).forEach { store ->
            store.javaClass.getDeclaredField("prefs").apply { isAccessible = true }.set(store, null)
        }
        people.initialize(context)
        life.initialize(context)
    }

    @Before fun setup() {
        roles.edit().clear().putString(state,
            JSONArray().put(person(id, core)).put(person("role-B", "same role? no")).toString()).commit()
        lives.edit().clear().putString(id, root().toString()).commit()
        reload()
    }
    @After fun release() {
        lives.edit().clear().commit()
        roles.edit().clear().commit()
        reload()
        listOf(people, life).forEach { store ->
            store.javaClass.getDeclaredField("prefs").apply { isAccessible = true }.set(store, null)
        }
    }

    @Test fun carriesAllTwelveVerbatimAndPreservesSiblingsAndPrivateNotes() {
        val original = root()
        val labels = CharacterProfileSchema.retiredLegacyLabels
        assertEquals(12, labels.size)
        for (key in labels.keys) original.getJSONObject("profile").put(key, "$key:$line")
        putSource(original)
        val sibling = characters().getJSONObject(1).toString()
        reload()
        assertTrue(life.mergeLegacyProfileIntoPersona(id))
        reload()
        val expected = core + "\n\n【已合并的原分类设定】\n" +
            labels.entries.joinToString("\n") { (key, label) -> "【$label】$key:$line" }
        assertEquals(expected, people.get(id).persona)
        assertEquals(sibling, characters().getJSONObject(1).toString())
        assertEquals("retained", characters().getJSONObject(0).getString("older-unknown-key"))
        assertEquals(setOf("book-$id"), people.get(id).defaultWorldBookIds)
        assertEquals("real note", source().getJSONArray("phoneMemos").getString(0))
        assertTrue(source().getJSONObject("unknown").getBoolean("keep"))
        assertEquals("unchanged", source().getJSONObject("profile").getString("traits"))
        assertEquals(1, source().getJSONObject("profile").length())
        assertTrue(source().getBoolean("legacyProfileMergedV2"))
        assertFalse(life.mergeLegacyProfileIntoPersona(id))
        val key = roles.all.keys.single { it != state }
        assertFalse(key.contains(id))
        val receipt = requireNotNull(roles.getStringSet(key, null))
        assertEquals(12, receipt.size)
        assertTrue(receipt.all { it.matches(Regex("[0-9a-f]{64}")) })
    }

    @Test fun restartBetweenStoresHonorsAnOwnerWhoDeletedTheNewParagraph() {
        val before = source()
        assertTrue(life.mergeLegacyProfileIntoPersona(id))
        putSource(before) // only the first commit survived
        val edit = people.get(id).copy(persona = "我现在选择这个。", avatarUri = "later",
            displayName = "edited", defaultWorldBookIds = setOf("updated"))
        people.update(edit)
        reload()
        assertTrue(life.mergeLegacyProfileIntoPersona(id))
        reload()
        assertEquals(edit, people.get(id))
        assertFalse(source().getJSONObject("profile").has("values"))
        assertFalse(life.mergeLegacyProfileIntoPersona(id))
    }

    @Test fun aChangedFieldIsNotRetiredUnderAnOlderReceipt() {
        val both = root()
        both.getJSONObject("profile").put("motives", "旧驱动")
        putSource(both)
        reload()
        assertTrue(life.mergeLegacyProfileIntoPersona(id))
        val once = people.get(id)
        both.getJSONObject("profile").put("motives", "新驱动").put("social", "新项目")
        putSource(both)
        reload()
        assertTrue(life.mergeLegacyProfileIntoPersona(id))
        reload()
        val profile = source().getJSONObject("profile")
        assertEquals("新驱动", profile.getString("motives"))
        assertEquals("新项目", profile.getString("social"))
        assertFalse(profile.has("values"))
        assertFalse(source().optBoolean("legacyProfileMergedV2"))
        assertFalse(life.mergeLegacyProfileIntoPersona(id))
        assertEquals(once, people.get(id))
    }

    @Test fun priorExactBlockIsNotRepeatedAndPartialMatchesAreNotTrusted() {
        val exact = core + "\n\n【已合并的原分类设定】\n【原则底线】$line"
        people.update(people.get(id).copy(persona = exact.dropLast(3)))
        assertFalse(life.mergeLegacyProfileIntoPersona(id))
        assertEquals(line, source().getJSONObject("profile").getString("values"))
        people.update(people.get(id).copy(persona = exact))
        assertTrue(life.mergeLegacyProfileIntoPersona(id))
        reload()
        assertEquals(exact, people.get(id).persona)
    }

    @Test fun absentAndPermanentlyRetiredPeopleNeverMaterializeOrLoseSource() {
        val orphan = root().toString()
        lives.edit().putString("orphan", orphan).commit()
        reload()
        assertTrue(people.deleteUserCharacter(id))
        listOf(id, "orphan").forEach { role ->
            assertFalse(life.mergeLegacyProfileIntoPersona(role))
            assertEquals(orphan, lives.getString(role, null))
            assertFalse(people.settings.value.containsKey(role))
        }
        assertTrue(people.isDeleted(id))
    }

    @Test fun completedFlagAndMalformedInputAreNotReinterpreted() {
        val before = roles.all.toMap()
        val invalid = root().apply { getJSONObject("profile").put("antiOoc", JSONArray().put("odd")) }
        listOf("broken", "{\"profile\":8}", invalid.toString(),
            root().put("legacyProfileMergedV2", true).toString()).forEach { raw ->
            lives.edit().putString(id, raw).commit()
            reload()
            assertFalse(life.mergeLegacyProfileIntoPersona(id))
            assertEquals(raw, lives.getString(id, null))
            assertEquals(before, roles.all)
        }
    }

    @Test fun wrongLiveStorageOrAmbiguousRoleRowNeverGetsOverwritten() {
        val before = source().toString()
        roles.edit().putString(state, JSONArray().put(person(id, "one")).put(person(id, "two")).toString()).commit()
        reload()
        assertFalse(life.mergeLegacyProfileIntoPersona(id))
        assertEquals(2, characters().length())
        assertEquals(before, source().toString())
        roles.edit().putString(state, JSONArray().put(person(id, "another")).toString()).commit()
        assertFalse(life.mergeLegacyProfileIntoPersona(id))
        assertEquals("another", characters().getJSONObject(0).getString("persona"))
        assertEquals(before, source().toString())
    }

    @Test fun identicalFieldsInDifferentRolesDoNotShareReceipts() {
        lives.edit().putString("role-B", root().toString()).commit()
        reload()
        assertTrue(life.mergeLegacyProfileIntoPersona(id))
        assertTrue(life.mergeLegacyProfileIntoPersona("role-B"))
        val sets = roles.all.filterKeys { it != state }.values.toList()
        assertEquals(2, sets.size)
        assertNotEquals(sets[0], sets[1])
        assertTrue(people.get(id).persona.startsWith(core))
        assertTrue(people.get("role-B").persona.startsWith("same role? no"))
    }

    /** Simulates a write visible to the process that reported no durable success. */
    private fun failFirstWrite(name: String): Context = object : ContextWrapper(app) {
        var armed = true
        override fun getApplicationContext() = this
        override fun getSharedPreferences(key: String, mode: Int): SharedPreferences {
            val delegate = super.getSharedPreferences(key, mode)
            if (name != key) return delegate
            return object : SharedPreferences by delegate {
                override fun edit(): SharedPreferences.Editor {
                    val edit = delegate.edit()
                    return object : SharedPreferences.Editor by edit {
                        override fun putString(k: String, v: String?) = apply { edit.putString(k, v) }
                        override fun putStringSet(k: String, v: MutableSet<String>?) = apply { edit.putStringSet(k, v) }
                        override fun commit(): Boolean {
                            val written = edit.commit()
                            if (!armed) return written
                            armed = false
                            return false
                        }
                    }
                }
            }
        }
    }

    @Test fun failedDestinationCommitDoesNotAuthorizeSourceCleanup() {
        val old = source().toString()
        reload(failFirstWrite("lulu_character_store"))
        assertFalse(life.mergeLegacyProfileIntoPersona(id))
        assertEquals(old, source().toString())
        assertEquals(core, people.get(id).persona)
        assertEquals(core, characters().getJSONObject(0).getString("persona"))
        assertEquals(setOf(state), roles.all.keys)
        assertTrue(life.mergeLegacyProfileIntoPersona(id))
        reload()
        assertTrue(people.get(id).persona.endsWith(line))
        assertFalse(life.mergeLegacyProfileIntoPersona(id))
    }

    @Test fun failedCleanupRetainsOneCopyAcrossRetry() {
        val old = source().toString()
        reload(failFirstWrite("lulu_character_life"))
        assertFalse(life.mergeLegacyProfileIntoPersona(id))
        assertEquals(old, source().toString())
        val accepted = people.get(id).persona
        assertTrue(accepted.endsWith(line))
        assertTrue(life.mergeLegacyProfileIntoPersona(id))
        reload()
        assertEquals(accepted, people.get(id).persona)
        assertFalse(life.mergeLegacyProfileIntoPersona(id))
    }

    @Test fun externallyCorruptedPreferenceTypesAreNotInterpretedOrRewritten() {
        val before = source().toString()
        val original = roles.getString(state, null)
        roles.edit().putInt(state, 42).commit()
        assertFalse(life.mergeLegacyProfileIntoPersona(id))
        assertEquals(42, roles.getInt(state, 0))
        roles.edit().putString(state, original).putString("deleted_user_character_ids_v1", "bad").commit()
        assertFalse(life.mergeLegacyProfileIntoPersona(id))
        assertEquals("bad", roles.getString("deleted_user_character_ids_v1", null))
        assertEquals(before, source().toString())
        assertEquals(core, people.get(id).persona)
    }
}
