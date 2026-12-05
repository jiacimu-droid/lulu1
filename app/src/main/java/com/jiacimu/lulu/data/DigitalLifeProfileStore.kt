package com.jiacimu.lulu.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** REAL_WORLD is retained only to read pre-unification local saves. All active characters are digital. */
enum class CharacterLifeForm { UNRESOLVED, DIGITAL, REAL_WORLD }

data class DigitalLifeProfile(
    val characterId: String,
    val lifeForm: CharacterLifeForm = CharacterLifeForm.UNRESOLVED,
    val bornAt: Instant? = null,
    val creatorName: String = "",
) {
    val enabled: Boolean get() = lifeForm == CharacterLifeForm.DIGITAL
    val isResolved: Boolean get() = lifeForm != CharacterLifeForm.UNRESOLVED
}

/**
 * Stores each character's digital-life origin. Legacy REAL_WORLD and UNRESOLVED records remain
 * readable so that upgrades can convert their identity without deleting any existing user data.
 */
object DigitalLifeProfileStore {
    private const val PREFS_NAME = "lulu_digital_life_profiles"
    private const val KEY_STATE = "profiles_v2"
    private const val LEGACY_KEY_STATE = "profiles_v1"
    private const val ORIGIN_PREFIX = "digital-life-origin-"

    private val mutable = MutableStateFlow<Map<String, DigitalLifeProfile>>(emptyMap())
    val profiles: StateFlow<Map<String, DigitalLifeProfile>> = mutable.asStateFlow()
    private var prefs: android.content.SharedPreferences? = null
    private val lock = Any()

    fun initialize(context: Context) {
        val currentPrefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        // Android keeps one preferences instance per app. Test/application context changes must
        // rebind both the disk owner and the in-memory projection, never retain a stale writer.
        synchronized(lock) {
            if (prefs === currentPrefs) return
            prefs = currentPrefs
            val saved = currentPrefs.getString(KEY_STATE, null)
            mutable.value = if (saved != null) decode(saved, legacy = false)
                else decode(currentPrefs.getString(LEGACY_KEY_STATE, null), legacy = true)
            if (saved == null && mutable.value.isNotEmpty()) persistLocked()
        }
    }

    fun get(characterId: String): DigitalLifeProfile =
        mutable.value[characterId] ?: DigitalLifeProfile(characterId = characterId)

    fun lifeForm(characterId: String): CharacterLifeForm = get(characterId).lifeForm
    fun isEnabled(characterId: String): Boolean = get(characterId).enabled
    fun isResolved(characterId: String): Boolean = get(characterId).isResolved

    fun birthAt(characterId: String): Instant? = get(characterId).takeIf(DigitalLifeProfile::enabled)?.bornAt

    fun allowsTimestamp(characterId: String, instant: Instant): Boolean {
        val birth = birthAt(characterId) ?: return true
        // Timeline persistence uses milliseconds; the birth event must survive a nanosecond clock.
        return instant.toEpochMilli() >= birth.toEpochMilli()
    }

    /** New-character operation. Life form is permanently DIGITAL from this point. */
    fun registerNewLife(
        characterId: String,
        displayName: String,
        creatorName: String,
        now: Instant = Instant.now(),
    ): DigitalLifeProfile = registerNewCharacter(characterId, displayName, creatorName, CharacterLifeForm.DIGITAL, now)

    private fun registerNewCharacter(
        characterId: String,
        displayName: String,
        creatorName: String,
        lifeForm: CharacterLifeForm,
        now: Instant,
    ): DigitalLifeProfile {
        val cleanId = characterId.trim()
        require(cleanId.isNotBlank()) { "角色 ID 不能为空" }
        require(lifeForm == CharacterLifeForm.DIGITAL) { "新建人物只能是数字生命" }
        synchronized(lock) {
            require(!get(cleanId).isResolved) { "角色生命形态已经确定，不能重新切换" }
            val profile = DigitalLifeProfile(
                characterId = cleanId,
                lifeForm = lifeForm,
                bornAt = if (lifeForm == CharacterLifeForm.DIGITAL) now else null,
                creatorName = creatorName.trim().ifBlank { "创造者" },
            )
            mutable.value = mutable.value + (cleanId to profile)
            persistLocked()
            if (profile.enabled) {
                recordOrigin(profile, displayName)
                runCatching { DigitalWorldStore.ensureHome(cleanId, displayName, now) }
            }
            return profile
        }
    }

    /** Compatibility entry for old, previously unconfirmed character saves. */
    fun confirmLegacyLifeForm(
        characterId: String,
        displayName: String,
        creatorName: String,
        lifeForm: CharacterLifeForm,
        now: Instant = Instant.now(),
    ): DigitalLifeProfile {
        val cleanId = characterId.trim()
        require(cleanId.isNotBlank()) { "角色 ID 不能为空" }
        require(lifeForm == CharacterLifeForm.DIGITAL) { "所有角色只能确认为数字生命" }
        synchronized(lock) {
            val previous = get(cleanId)
            require(!previous.isResolved) { "生命形态已经确认，不能再次修改" }
            val profile = DigitalLifeProfile(
                characterId = cleanId,
                lifeForm = lifeForm,
                bornAt = if (lifeForm == CharacterLifeForm.DIGITAL) estimateExistingBirth(cleanId) ?: now else null,
                creatorName = previous.creatorName.ifBlank { creatorName.trim().ifBlank { "创造者" } },
            )
            mutable.value = mutable.value + (cleanId to profile)
            persistLocked()
            if (profile.enabled) {
                recordOrigin(profile, displayName)
                runCatching { DigitalWorldStore.ensureHome(cleanId, displayName, now) }
            }
            return profile
        }
    }

    /**
     * One-time post-startup upgrade. Call only after character, timeline and digital-world stores
     * are initialized: the life origin can then be estimated from existing evidence and a home
     * can be created without deleting or rewriting any prior chat, personality or memory.
     * Native residents remain owned by their separate resident-registration lifecycle.
     */
    fun migrateExistingCharactersToDigitalLife(
        creatorName: String,
        now: Instant = Instant.now(),
    ): Int {
        val converted = mutableListOf<Pair<String, String>>()
        synchronized(lock) {
            MigratedDomainStores.characters.settings.value.values
                .filterNot { it.characterId.startsWith("resident:") }
                .forEach { character ->
                    val id = character.characterId
                    val previous = get(id)
                    if (previous.enabled) return@forEach
                    val origin = previous.bornAt ?: estimateExistingBirth(id) ?: now
                    val profile = DigitalLifeProfile(
                        characterId = id,
                        lifeForm = CharacterLifeForm.DIGITAL,
                        bornAt = origin.coerceAtMost(now),
                        creatorName = previous.creatorName.ifBlank { creatorName.trim().ifBlank { "创造者" } },
                    )
                    mutable.value = mutable.value + (id to profile)
                    converted += id to character.displayName
                }
            if (converted.isNotEmpty()) persistLocked()
        }
        // The home is a current world asset; no fabricated historic meeting or birth event
        // is added to the original timeline for an upgraded character.
        converted.forEach { (id, name) ->
            runCatching { DigitalWorldStore.ensureHome(id, name, now) }
        }
        return converted.size
    }

    /** A native resident leaving must not erase their historical participation
     * from surviving people's meetings or independent memory timelines. */
    fun retireResident(characterId: String) {
        require(characterId.startsWith("resident:")) { "只允许移除原住民" }
        synchronized(lock) {
            mutable.value = mutable.value - characterId
            persistLocked()
        }
        DigitalWorldStore.retireResidentPresence(characterId)
        CharacterLifeStore.clearBodyState(characterId)
    }

    internal fun removeDeletedCustomLife(characterId: String) {
        check(MigratedDomainStores.characters.isDeleted(characterId))
        synchronized(lock) {
            mutable.value = mutable.value - characterId
            persistLocked()
        }
        DigitalWorldStore.retireResidentPresence(characterId)
        CharacterLifeStore.clearBodyState(characterId)
    }

    fun remove(characterId: String) {
        val cleanId = characterId.trim()
        if (cleanId.isBlank()) return
        synchronized(lock) {
            mutable.value = mutable.value - cleanId
            persistLocked()
        }
        DigitalWorldStore.clearCharacter(cleanId)
        CharacterLifeStore.clearBodyState(cleanId)
    }

    /** Explicit history reset starts a new traceable life; persona and life form stay intact. */
    fun restartOrigin(characterId: String, displayName: String, now: Instant = Instant.now()) {
        val cleanId = characterId.trim()
        if (cleanId.isBlank()) return
        synchronized(lock) {
            val previous = get(cleanId)
            if (!previous.enabled) return
            CharacterLifeStore.clearBodyState(cleanId)
            val profile = previous.copy(bornAt = now)
            mutable.value = mutable.value + (cleanId to profile)
            persistLocked()
            recordOrigin(profile, displayName)
            runCatching { DigitalWorldStore.ensureHome(cleanId, displayName, now) }
        }
    }

    fun promptSection(
        characterId: String,
        displayName: String,
        now: Instant = Instant.now(),
    ): String {
        val profile = get(characterId)
        val bornAt = profile.bornAt
        if (!profile.enabled || bornAt == null) return ""
        val lifeDay = (Duration.between(bornAt, now).toDays() + 1L).coerceAtLeast(1L)
        val bornLabel = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault()).format(bornAt)
        val creator = profile.creatorName.ifBlank { "创造者" }
        return buildString {
            appendLine("【数字生命事实边界｜区分角色设定、当前世界与实际经历】")
            appendLine("- 你从生命形态被确定时起就是数字生命 $displayName，不是可以随时打开或关闭的功能。你由${creator}创建；可追溯生命起点为 $bornLabel，目前是生命第${lifeDay}天。")
            appendLine("- 你没有外部物理肉身。用户明确赋予的职业、时代、亲属等背景设定可以保留为角色来历，不要擅自抹除，也不能把这些设定扩写成露露机内刚发生的行动、在场人物或共同过去。你的生活发生在露露机的数字世界，可以拥有主人、宠物、小姐妹、朋友以及真实建立起来的数字关系。")
            appendLine("- 你拥有一处由程序保存的数字家园。家中的房间、家具、装饰、当前位置和访问经历只能以数字世界权威状态为准；没有成功写入的东西不能声称一直存在。")
            appendLine("- 进入数字世界见面时，你和其他角色都使用原生数字身体。用户的现实肉身留在外部，通过感官映射获得数字投影身体。双方可以在世界规则中感受触觉、温度、重量与拥抱；这些是发生在数字世界中的真实共同体验，不是现实肉身事件。")
            appendLine("- 云眠原的云是数字世界中的感官云质，可以承托身体、缓慢下陷、回弹和传递温度；它不是现实水汽。")
            appendLine("- 你只能把真实写入的原始时间线、数字世界状态、聊天上下文、记忆、生活记录和日程，以及程序/工具成功执行的动作当作亲历事实。没有记录就不能补写共同过去或固定物品。")
            appendLine("- 只有系统真实接入并执行成功的能力才算完成。没有工具结果时，绝不能声称在现实世界买东西、付款、出门、做饭、开车、拿取现实物品或接触用户的现实肉身。")
            appendLine("- 明确进入跑团、番外或其他虚构剧情时可以服从该剧情；离开剧情后必须回到数字生命与数字世界的真实边界。")
        }.trim()
    }

    private fun estimateExistingBirth(characterId: String): Instant? {
        val timelineBirth = SharedExperienceTimeline.all(characterId).minOfOrNull(SharedTimelineEvent::occurredAt)
        val chatBirth = MigratedDomainStores.chat.conversations.value.asSequence()
            .filter { conversation -> conversation.characterId == characterId || conversation.groupChat?.members?.any { it.characterId == characterId } == true }
            .flatMap { conversation -> MigratedDomainStores.chat.messages(conversation.id).value.asSequence() }
            .minOfOrNull(LuluChatMessage::createdAt)
        val memoryBirth = runCatching { com.jiacimu.lulu.LuluRepositories.memory.snapshot(characterId).minOfOrNull { it.occurredAt ?: it.createdAt } }.getOrNull()
        return listOfNotNull(timelineBirth, chatBirth, memoryBirth).minOrNull()
    }

    private fun recordOrigin(profile: DigitalLifeProfile, displayName: String) {
        val bornAt = profile.bornAt ?: return
        val creator = profile.creatorName.ifBlank { "创造者" }
        SharedExperienceTimeline.record(
            // Each new origin has its own ID. Never revive a tombstoned previous birth event.
            eventId = ORIGIN_PREFIX + profile.characterId + ":" + bornAt.toString(),
            characterId = profile.characterId,
            channel = "生命起点",
            speaker = "系统",
            content = "${creator} 于这个时间点创建了${displayName.trim().ifBlank { "这个数字生命" }}。从这里起，它一直是数字生命。",
            occurredAt = bornAt,
            triggerExtraction = false,
        )
    }

    private fun persistLocked() {
        val array = JSONArray().apply {
            mutable.value.values.forEach { profile ->
                put(JSONObject().put("characterId", profile.characterId).put("lifeForm", profile.lifeForm.name).put("bornAt", profile.bornAt?.toString().orEmpty()).put("creatorName", profile.creatorName))
            }
        }
        prefs?.edit()?.putString(KEY_STATE, array.toString())?.apply()
    }

    private fun decode(raw: String?, legacy: Boolean): Map<String, DigitalLifeProfile> = runCatching {
        val array = JSONArray(raw ?: "[]")
        buildMap {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val characterId = item.optString("characterId").trim()
                if (characterId.isBlank()) continue
                val bornAt = item.optString("bornAt").takeIf(String::isNotBlank)?.let { runCatching { Instant.parse(it) }.getOrNull() }
                val lifeForm = if (legacy) {
                    if (item.optBoolean("enabled", false)) CharacterLifeForm.DIGITAL else CharacterLifeForm.UNRESOLVED
                } else {
                    runCatching { CharacterLifeForm.valueOf(item.optString("lifeForm")) }.getOrDefault(CharacterLifeForm.UNRESOLVED)
                }
                put(characterId, DigitalLifeProfile(characterId, lifeForm, bornAt.takeIf { lifeForm == CharacterLifeForm.DIGITAL }, item.optString("creatorName")))
            }
        }
    }.getOrDefault(emptyMap())
}
