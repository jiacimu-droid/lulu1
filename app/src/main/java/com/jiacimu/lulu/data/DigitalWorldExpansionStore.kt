package com.jiacimu.lulu.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.UUID

data class DigitalWorldResident(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val identity: String,
    val homeLocationCode: String,
    val currentLocationCode: String = homeLocationCode,
    val neighborhoodCode: String = DigitalWorldPublicPlaces.COURTYARD,
    val createdAt: Instant = Instant.now(),
    val lastInteractionAt: Instant? = null,
    /** Stable, distinct qualities of this NPC. Old saves retain empty defaults. */
    val temperament: String = "",
    val preferences: String = "",
    val background: String = "",
    /** Self-described identity, never inferred from a name or a job. */
    val gender: String = "",
    /** Immutable origin: editing a display name must not regenerate a template NPC. */
    val templateName: String = name,
    /** Explicit edits, including deliberately blank traits, outrank default templates. */
    val profileEdited: Boolean = false,
    /** Last confirmed duty transition, persisted with canonical location. */
    val dutyKey: String = "",
    val dutyActivity: String = "",
    val dutySince: Instant? = null,
) {
    val isCafeBarista: Boolean get() = templateName == "岑灯"
}

data class DigitalWorldDiscoveredPlace(
    val code: String = "shared:discovered:${UUID.randomUUID()}",
    val label: String,
    val subtitle: String,
    val purpose: String,
    val connectedTo: List<String>,
    val createdByCharacterId: String,
    val createdAt: Instant = Instant.now(),
)

/**
 * Program-owned expansion of the digital world. A location/resident is not a world fact until it
 * has been committed here successfully. Model prose can react to these entities but cannot create
 * them by mentioning a new name.
 */
internal object DigitalWorldExpansionStore {
    internal const val PREFS_NAME = "lulu_digital_world_expansion_v1"
    private const val KEY_PLACES = "places"
    internal const val KEY_RESIDENTS = "residents"
    private const val KEY_RETIRED_RESIDENTS = "retired_resident_templates"
    private const val MAX_PLACES = 8
    private const val MAX_RESIDENTS = 12

    private val revision = MutableStateFlow(0L)
    val revisions = revision.asStateFlow()

    private var prefs: android.content.SharedPreferences? = null
    private var appContext: Context? = null
    private var places: List<DigitalWorldDiscoveredPlace> = emptyList()
    private var residents: List<DigitalWorldResident> = emptyList()
    private var retiredTemplates: Set<String> = emptySet()

    @Synchronized
    fun initialize(context: Context) {
        appContext = context.applicationContext
        if (prefs != null) return
        prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        places = decodePlaces(prefs?.getString(KEY_PLACES, null))
        val storedResidents = prefs?.getString(KEY_RESIDENTS, null)
        residents = decodeResidents(storedResidents)
        retiredTemplates = prefs?.getStringSet(KEY_RETIRED_RESIDENTS, emptySet())?.toSet().orEmpty()
        // Fresh installations have exactly one neutral shared-world inhabitant.
        // Do not rewrite older saves, and never resurrect a removed barista.
        // The cafe worker is a resident, NOT an owner companion/contact.
        if (storedResidents == null && residents.isEmpty() && "岑灯" !in retiredTemplates) {
            val barista = DigitalWorldResident(
                name = "岑灯",
                identity = "浮光咖啡角店员",
                homeLocationCode = DigitalWorldPublicPlaces.CAFE,
                neighborhoodCode = DigitalWorldPublicPlaces.CAFE,
                temperament = "安静细心，重视手艺，有自己的边界",
                preferences = "研究咖啡风味，记得真正聊过的客人",
                gender = "女",
                background = "在咖啡角工作，有自己的生活、交友和休息时间。",
            )
            residents = listOf(barista.copy(
                homeLocationCode = residentHomeLocation(barista.id),
                currentLocationCode = residentHomeLocation(barista.id),
            ))
            persist()
        }
        // A one-time default-duty migration; never reset an owner-edited identity,
        // gender, name or any established encounter/social relationship.
        val revised = residents.map { resident ->
            val newDefaultJob = if (resident.profileEdited) null else when {
                resident.templateName == "青禾" && resident.identity == "公共设施看护员" ->
                    "游戏馆机台管理员"
                resident.templateName == "洛芽" && resident.identity == "公共空间维护居民" ->
                    "游戏馆活动策划师"
                resident.templateName == "南汐" && resident.identity == "公共空间值守员" ->
                    "社区迎新接待员"
                else -> null
            }
            newDefaultJob?.let { resident.copy(identity = it) } ?: resident
        }
        val dutyMigrated = revised != residents
        if (dutyMigrated) residents = revised
        // Legacy residents used public squares as a 'home'. Give each one a private address once.
        if (storedResidents != null && (dutyMigrated || residents.any { resident ->
            !storedResidents.contains("\"homeLocationCode\":\"${resident.homeLocationCode}\"")
        })) persist()
    }

    @Synchronized
    fun places(): List<DigitalWorldDiscoveredPlace> = places.distinctBy { it.code }.sortedBy(DigitalWorldDiscoveredPlace::createdAt)

    @Synchronized
    fun residents(): List<DigitalWorldResident> = residents.distinctBy { it.id }.sortedBy(DigitalWorldResident::createdAt)

    @Synchronized
    fun residentsAt(locationCode: String): List<DigitalWorldResident> = residents
        .filter { it.currentLocationCode == locationCode }
        .sortedBy(DigitalWorldResident::name)

    @Synchronized
    fun isRetiredTemplate(name: String): Boolean = name in retiredTemplates

    /** Stop this resident's active world life without erasing shared witnessed
     * conversations or another person's historical relationship evidence.
     * Retired origin templates are never silently spawned again. */
    @Synchronized
    fun removeResident(residentId: String): Boolean {
        checkNotNull(prefs) { "居民管理尚未初始化" }
        val person = residents.firstOrNull { it.id == residentId } ?: return false
        val previous = residents
        val oldRetired = retiredTemplates
        residents = residents.filterNot { it.id == residentId }
        retiredTemplates = retiredTemplates + setOf(person.templateName, person.name)
        try {
            persist()
        } catch (error: Throwable) {
            residents = previous
            retiredTemplates = oldRetired
            throw error
        }
        // Disable the actor and clear its current physical presence. Historical
        // messages, meetings and other people's independent memories remain.
        val role = ResidentCharacterBridge.characterId(residentId)
        appContext?.let { MigratedDomainStores.characters.initialize(it) }
        check(MigratedDomainStores.characters.retireNativeCharacter(role)) { "居民身份删除未能保存" }
        DigitalLifeProfileStore.retireResident(role)
        // Stop pending alarms as well as new decisions. Keep resolved plans
        // and their actual receipts for historical continuity.
        appContext?.let { context ->
            RoleDayScheduleStore.plans(context, role)
                .filter { it.status in setOf("planned", "due") }
                .forEach { plan ->
                    runCatching {
                        RoleDayScheduleStore.cancel(context, role, plan.id,
                            reason = "主人已移除居民")
                    }
                }
        }
        // Remove private chat threads, peer DMs, friend links, moments, and the resident's own records.
        runCatching {
            MigratedDomainStores.chat.conversations.value
                .filter { it.characterId == role && it.groupChat == null }
                .forEach { MigratedDomainStores.chat.deleteConversation(it.id) }
        }
        runCatching { ResidentSocialMailbox.removeCharacter(role) }
        runCatching { CharacterFriendRequests.removeCharacter(role) }
        runCatching { MomentFriendAccess.removeCharacter(role) }
        runCatching { MomentsStore.clearCharacterData(role) }
        runCatching { SharedExperienceTimeline.deleteCharacterEvents(role) }
        runCatching { MemoryExtractionJobStore.clearCharacter(role) }
        runCatching { CommitmentTaskStore.clearCharacter(role) }
        runCatching { com.jiacimu.lulu.LuluRepositories.memory.clearCharacterHistory(role) }
        runCatching {
            val entries = com.jiacimu.lulu.LuluRepositories.lexicon.snapshot(role)
            if (entries.isNotEmpty()) {
                kotlinx.coroutines.runBlocking {
                    entries.forEach { entry -> com.jiacimu.lulu.LuluRepositories.lexicon.delete(entry.id) }
                }
            }
        }
        runCatching { CharacterDevelopmentStore.clearCharacter(role) }
        runCatching { CharacterLifeStore.clearHistory(role) }
        runCatching { CharacterLearningLedger.clearCharacter(role) }
        runCatching { MemoryEmbeddingLifecycle.clearRole(role) }
        runCatching { MemorySemanticConsolidation.clearPeriodHistory(role) }
        runCatching { CharacterInnerLifeStore.clear(role) }
        runCatching { PerceptionStimulusLedger.clear(role) }
        runCatching { CompanionPresenceStore.clearCharacter(role) }
        runCatching { CompanionOnlineStore.resetCharacter(role) }
        CharacterIdentityStore.delete(role)
        return true
    }

    fun residentHomeLocation(residentId: String): String = "resident-home:$residentId"

    @Synchronized
    fun residentHome(code: String): DigitalWorldResident? = residents.firstOrNull { it.homeLocationCode == code }

    @Synchronized
    fun residenceLabel(code: String): String? = residentHome(code)?.let { "${it.name}的家" }

    private fun isNeighborhood(code: String): Boolean = code == DigitalWorldStore.ARRIVAL ||
        code == DigitalWorldStore.CLOUD_MEADOW || DigitalWorldPublicPlaces.contains(code)

    @Synchronized
    fun registerPlace(place: DigitalWorldDiscoveredPlace): DigitalWorldDiscoveredPlace {
        checkNotNull(prefs) { "数字世界扩展状态尚未初始化" }
        require(place.code.startsWith("shared:discovered:")) { "新地点必须使用持久化发现地点 ID" }
        require(place.label.isNotBlank() && place.purpose.isNotBlank()) { "新地点必须有名称和真实用途" }
        require(place.connectedTo.isNotEmpty()) { "新地点至少要连接一个已经存在的地点" }
        require(places.none { it.code == place.code || it.label == place.label }) { "这个地点已经存在" }
        require(place.connectedTo.all(::isExistingLocation)) { "新地点不能连接到不存在的地点" }
        require(places.size < MAX_PLACES) { "动态地点数量已达到上限" }
        places = places + place
        persist()
        return place
    }

    @Synchronized
    fun registerResident(resident: DigitalWorldResident): DigitalWorldResident {
        checkNotNull(prefs) { "数字世界扩展状态尚未初始化" }
        require(resident.name.isNotBlank() && resident.identity.isNotBlank()) { "新居民必须有稳定姓名和身份" }
        require(residents.none { it.id == resident.id || it.name == resident.name }) { "这个居民已经存在" }
        require(resident.templateName !in retiredTemplates) { "这位居民已被主人移除，不能自动重新生成" }
        require(residents.size < MAX_RESIDENTS) { "动态居民数量已达到上限" }
        require(appContext?.let { ResidentDailyPolicy.mayAddResident(it, residents.size) } == true) {
            "主人已关闭居民自动新增，或人数已经达到设置上限"
        }
        val neighborhood = resident.homeLocationCode.takeIf(::isNeighborhood)
            ?: resident.neighborhoodCode.takeIf(::isNeighborhood)
            ?: DigitalWorldPublicPlaces.COURTYARD
        val address = residentHomeLocation(resident.id)
        val settled = resident.copy(homeLocationCode = address, currentLocationCode = address,
            neighborhoodCode = neighborhood)
        residents = residents + settled
        persist()
        return settled
    }

    /** User-authored resident profile; identity and location IDs, encounters and relationships stay intact. */
    @Synchronized
    fun updateResidentProfile(
        residentId: String, name: String, identity: String,
        temperament: String, preferences: String, background: String,
        gender: String = "",
    ): DigitalWorldResident {
        checkNotNull(prefs) { "数字世界居民存档尚未初始化" }
        val cleanName = name.trim()
        val cleanIdentity = identity.trim()
        require(cleanName.length in 1..24) { "居民姓名须为 1—24 字" }
        require(cleanIdentity.length in 1..80) { "身份须为 1—80 字" }
        require(temperament.length <= 400 && preferences.length <= 400 && background.length <= 1200 && gender.length <= 16) {
            "居民档案内容过长"
        }
        require(residents.none { it.id != residentId && it.name == cleanName }) { "已有同名居民" }
        val original = residents.firstOrNull { it.id == residentId } ?: error("找不到这位居民")
        val updated = original.copy(
            name = cleanName,
            identity = cleanIdentity,
            temperament = temperament.trim(),
            preferences = preferences.trim(),
            background = background.trim(),
            gender = gender.trim(),
            profileEdited = true,
        )
        if (updated == original) return updated
        val before = residents
        residents = residents.map { if (it.id == residentId) updated else it }
        try {
            persist()
        } catch (error: Throwable) {
            residents = before
            throw error
        }
        return updated
    }

    /** Enrich old residents only where their saved profile has no authored traits. */
    @Synchronized
    fun fillResidentTraitsIfBlank(
        residentId: String, temperament: String, preferences: String,
        gender: String = "", background: String = "",
    ) {
        var changed = false
        residents = residents.map { person ->
            if (person.id != residentId || person.profileEdited) person else person.copy(
                temperament = person.temperament.ifBlank { temperament },
                preferences = person.preferences.ifBlank { preferences },
                gender = person.gender.ifBlank { gender },
                background = person.background.ifBlank { background },
            ).also { if (it != person) changed = true }
        }
        if (changed) persist()
    }

    @Synchronized
    fun moveResident(residentId: String, locationCode: String, now: Instant = Instant.now()): DigitalWorldResident? {
        if (!isExistingLocation(locationCode)) return null
        var changed: DigitalWorldResident? = null
        residents = residents.map { resident ->
            if (resident.id != residentId) resident else resident.copy(
                currentLocationCode = locationCode,
                lastInteractionAt = now,
            ).also { changed = it }
        }
        if (changed != null) {
            persist()
            val characterId = ResidentCharacterBridge.characterId(residentId)
            if (MigratedDomainStores.characters.settings.value.containsKey(characterId)) {
                DigitalWorldStore.syncNativeResidentLocation(characterId, locationCode, now)
            }
        }
        return changed
    }

    /** Atomic native movement + activity. Replaying a slot never duplicates a meal or work event. */
    @Synchronized
    fun commitResidentDuty(residentId: String, locationCode: String, key: String,
        activity: String, at: Instant): DigitalWorldResident? {
        if (!isExistingLocation(locationCode) || key.isBlank()) return null
        val original = residents.firstOrNull { it.id == residentId } ?: return null
        if (original.dutyKey == key) return original
        val next = original.copy(currentLocationCode = locationCode,
            dutyKey = key, dutyActivity = activity, dutySince = at)
        val before = residents
        residents = residents.map { if (it.id == residentId) next else it }
        return try { persist(); next } catch (failure: Throwable) {
            residents = before
            throw failure
        }
    }

    @Synchronized
    fun contextFor(locationCode: String? = null): String {
        val relevantResidents = if (locationCode == null) residents else residents.filter {
            it.currentLocationCode == locationCode || it.homeLocationCode == locationCode
        }
        val relevantPlaces = if (locationCode == null) places else places.filter { it.code == locationCode || locationCode in it.connectedTo }
        if (relevantPlaces.isEmpty() && relevantResidents.isEmpty()) return ""
        return buildString {
            appendLine("【数字世界扩展实体｜程序持久化事实】")
            relevantPlaces.forEach { place ->
                appendLine("- 地点 id=${place.code}；${place.label}；用途=${place.purpose}；连接=${place.connectedTo.joinToString("/")}")
            }
            relevantResidents.forEach { resident ->
                appendLine("- 居民 id=${resident.id}；姓名=${resident.name}；身份=${resident.identity}；私人住宅=${resident.homeLocationCode}（${resident.name}的家）；所属生活区=${resident.neighborhoodCode}；当前位置=${resident.currentLocationCode}；性别=${resident.gender.ifBlank { "未登记" }}；气质=${resident.temperament.ifBlank { "暂未登记" }}；偏好=${resident.preferences.ifBlank { "暂未登记" }}；背景=${resident.background.ifBlank { "暂未登记" }}；正在做=${resident.dutyActivity.ifBlank { "自由活动" }}；上次确认=${resident.dutySince ?: "未确认"}")
            }
            append("未列出的新地点、新居民都不存在；模型不能只靠叙述把它们变成世界事实。")
        }
    }

    @Synchronized
    fun isExistingLocation(code: String): Boolean = when {
        code == DigitalWorldStore.CLOUD_MEADOW || code == DigitalWorldStore.ARRIVAL -> true
        code.startsWith("home:") -> true
        code.startsWith("resident-home:") -> residents.any { it.homeLocationCode == code }
        code in setOf(
            DigitalWorldPublicPlaces.GAME_HALL,
            DigitalWorldPublicPlaces.CAFE,
            DigitalWorldPublicPlaces.COURTYARD,
        ) -> true
        places.any { it.code == code } -> true
        else -> false
    }

    private fun persist() {
        val placeArray = JSONArray().apply {
            places.forEach { place ->
                put(JSONObject()
                    .put("code", place.code)
                    .put("label", place.label)
                    .put("subtitle", place.subtitle)
                    .put("purpose", place.purpose)
                    .put("connectedTo", JSONArray(place.connectedTo))
                    .put("createdByCharacterId", place.createdByCharacterId)
                    .put("createdAt", place.createdAt.toString()))
            }
        }
        val residentArray = JSONArray().apply {
            residents.forEach { resident ->
                put(JSONObject()
                    .put("id", resident.id)
                    .put("name", resident.name)
                    .put("identity", resident.identity)
                    .put("homeLocationCode", resident.homeLocationCode)
                    .put("currentLocationCode", resident.currentLocationCode)
                    .put("neighborhoodCode", resident.neighborhoodCode)
                    .put("createdAt", resident.createdAt.toString())
                    .put("lastInteractionAt", resident.lastInteractionAt?.toString() ?: JSONObject.NULL)
                    .put("temperament", resident.temperament)
                    .put("preferences", resident.preferences)
                    .put("background", resident.background)
                    .put("gender", resident.gender)
                    .put("templateName", resident.templateName)
                    .put("profileEdited", resident.profileEdited)
                    .put("dutyKey", resident.dutyKey)
                    .put("dutyActivity", resident.dutyActivity)
                    .put("dutySince", resident.dutySince?.toString() ?: JSONObject.NULL))
            }
        }
        check(prefs?.edit()?.putString(KEY_PLACES, placeArray.toString())?.putString(KEY_RESIDENTS, residentArray.toString())?.putStringSet(KEY_RETIRED_RESIDENTS, retiredTemplates)?.commit() == true) {
            "数字世界扩展状态保存失败"
        }
        revision.value += 1
    }

    private fun decodePlaces(raw: String?): List<DigitalWorldDiscoveredPlace> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            buildList {
                for (index in 0 until array.length()) {
                    val item = array.optJSONObject(index) ?: continue
                    val label = item.optString("label").trim()
                    val purpose = item.optString("purpose").trim()
                    if (label.isBlank() || purpose.isBlank()) continue
                    add(DigitalWorldDiscoveredPlace(
                        code = item.optString("code").takeIf { it.startsWith("shared:discovered:") }
                            ?: "shared:discovered:${UUID.randomUUID()}",
                        label = label,
                        subtitle = item.optString("subtitle"),
                        purpose = purpose,
                        connectedTo = item.optJSONArray("connectedTo").stringValues(),
                        createdByCharacterId = item.optString("createdByCharacterId"),
                        createdAt = item.optString("createdAt").expansionInstant(),
                    ))
                }
            }.takeLast(MAX_PLACES)
        }.getOrDefault(emptyList())
    }

    internal fun decodeResidents(raw: String?): List<DigitalWorldResident> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            buildList {
                for (index in 0 until array.length()) {
                    val item = array.optJSONObject(index) ?: continue
                    val name = item.optString("name").trim()
                    val originalHome = item.optString("homeLocationCode").trim()
                    if (name.isBlank() || originalHome.isBlank()) continue
                    val residentId = item.optString("id").ifBlank { UUID.randomUUID().toString() }
                    val realHome = residentHomeLocation(residentId)
                    val earlierLocation = item.optString("currentLocationCode").ifBlank { originalHome }
                    val neighborhood = item.optString("neighborhoodCode").takeIf(::isNeighborhood)
                        ?: originalHome.takeIf(::isNeighborhood)
                        ?: DigitalWorldPublicPlaces.COURTYARD
                    add(DigitalWorldResident(
                        id = residentId,
                        name = name,
                        identity = item.optString("identity").ifBlank { "数字世界居民" },
                        homeLocationCode = realHome,
                        currentLocationCode = if (earlierLocation == originalHome || earlierLocation == DigitalWorldPublicPlaces.READING_LOUNGE) realHome else earlierLocation,
                        neighborhoodCode = neighborhood,
                        createdAt = item.optString("createdAt").expansionInstant(),
                        temperament = item.optString("temperament").take(400),
                        preferences = item.optString("preferences").take(400),
                        background = item.optString("background").take(1200),
                        gender = item.optString("gender").take(16),
                        templateName = item.optString("templateName").ifBlank { name },
                        profileEdited = item.optBoolean("profileEdited", false),
                        dutyKey = item.optString("dutyKey"),
                        dutyActivity = item.optString("dutyActivity"),
                        dutySince = item.optString("dutySince").takeUnless { it.isBlank() || it == "null" }
                            ?.let { runCatching { Instant.parse(it) }.getOrNull() },
                        lastInteractionAt = item.optString("lastInteractionAt").takeUnless { it.isBlank() || it.equals("null", true) }
                            ?.let { runCatching { Instant.parse(it) }.getOrNull() },
                    ))
                }
            }.takeLast(MAX_RESIDENTS)
        }.getOrDefault(emptyList())
    }
}

private fun JSONArray?.stringValues(): List<String> {
    if (this == null) return emptyList()
    return buildList { for (index in 0 until length()) optString(index).trim().takeIf(String::isNotBlank)?.let(::add) }
}

private fun String.expansionInstant(): Instant = runCatching { Instant.parse(this) }.getOrDefault(Instant.now())
