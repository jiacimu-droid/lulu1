package com.jiacimu.lulu.data

import android.content.Context
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException

/**
 * A native resident is a first-class character, not a second roleplaying entity.
 *
 * The resident registry remains authoritative for immutable native origin,
 * job, home address and physical presence; the existing character stores own
 * editable persona, personal memory, dialogue, social network and moments.
 * "resident:<persistent id>" is the SAME speaker ID used by meeting records.
 * Reconciliation is idempotent and never overwrites a user-edited persona.
 */
internal object ResidentCharacterBridge {
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var cleanupJob: Job? = null
    private var retryAfterNanos = 0L
    private const val PENDING_KEY = "wander-legacy-cafe-cleanup-v2"

    // Sync callers include ordinary perception and chat startup. Only retire the
    // identity/registry synchronously; cleanup is one independent, durable job.
    // A failed cleanup is retried on a later sync, not for each location lookup.
    @Synchronized
    private fun scheduleLegacyCleanup(app: Context, prefs: android.content.SharedPreferences) {
        if (cleanupJob?.isActive == true || System.nanoTime() < retryAfterNanos) return
        val pending = prefs.getStringSet(PENDING_KEY, emptySet()).orEmpty().toSet()
        if (pending.isEmpty()) return
        cleanupJob = cleanupScope.launch {
            for (id in pending) {
                try {
                    // Registry is already detached. Never hold the bridge or expansion
                    // monitor across a suspended history/lexicon/database operation.
                    check(MigratedDomainStores.characters.isDeleted(id))
                    DigitalLifeProfileStore.retireResident(id)
                    check(CustomCharacterDeletion.finishRetired(app, id).cleanupComplete) {
                        "旧居民的部分历史尚未清理"
                    }
                    synchronized(this@ResidentCharacterBridge) {
                        val current = prefs.getStringSet(PENDING_KEY, emptySet()).orEmpty().toSet()
                        check(prefs.edit().putStringSet(PENDING_KEY, current - id).commit())
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    synchronized(this@ResidentCharacterBridge) {
                        retryAfterNanos = System.nanoTime() + 60_000_000_000L
                    }
                    com.jiacimu.lulu.LuluRepositories.performance.recordError(
                        source = "游戏迁移", title = "旧居民后台清理未完成",
                        message = "角色ID=$id；${error.message.orEmpty().take(160)}；保留待清理记录，不阻塞聊天。")
                }
            }
        }
    }
    fun characterId(residentId: String): String = "resident:$residentId"

    fun nativeResident(characterId: String): DigitalWorldResident? =
        if (characterId.startsWith("resident:"))
            DigitalWorldExpansionStore.residents().firstOrNull {
                it.id == characterId.removePrefix("resident:")
            } else null

    fun seedPersona(resident: DigitalWorldResident): String = buildString {
        if (resident.gender.isNotBlank()) append("性别身份：").append(resident.gender).append("；")
        append(resident.temperament.ifBlank { "拥有独立判断、日常兴趣与个人界限" })
        if (resident.preferences.isNotBlank()) append("；喜欢").append(resident.preferences)
        if (resident.background.isNotBlank()) append("；背景：").append(resident.background)
    }

    @Synchronized
    fun sync(context: Context, now: Instant = Instant.now()): Int {
        val app = context.applicationContext
        DigitalWorldExpansionStore.initialize(app)
        MigratedDomainStores.characters.initialize(app)
        DigitalLifeProfileStore.initialize(app)
        CharacterIdentityStore.initialize(app)
        CharacterLifeStore.initialize(app)
        DigitalWorldStore.initialize(app)
        val prefs = app.getSharedPreferences("lulu_native_resident_bridge_v1", Context.MODE_PRIVATE)
        // Game-only migration: retry even if an earlier upgrade removed the
        // registry row but stopped before deleting the phone identity.
        val legacy = DigitalWorldExpansionStore.residents().filter { it.templateName == "岑灯" }
        val legacyIds = legacy.map { characterId(it.id) }.toSet()
        val orphanIds = MigratedDomainStores.characters.settings.value.values
            .filter { it.characterId.startsWith("resident:") && it.displayName == "岑灯" &&
                nativeResident(it.characterId) == null }
            .map { it.characterId }.toSet()
        val storedPending = prefs.getStringSet(PENDING_KEY, emptySet()).orEmpty().toSet()
        val pending = storedPending + legacyIds + orphanIds
        if (pending.isNotEmpty()) {
            if (pending != storedPending)
                check(prefs.edit().putStringSet(PENDING_KEY, pending).commit())
            for (id in pending) {
                if (!MigratedDomainStores.characters.isDeleted(id)) {
                    check(MigratedDomainStores.characters.retireNativeCharacter(id))
                }
                nativeResident(id)?.let { check(DigitalWorldExpansionStore.detachResidentRegistration(it.id)) }
            }
            scheduleLegacyCleanup(app, prefs)
        }
        var created = 0
        DigitalWorldExpansionStore.residents().forEach { resident ->
            val id = characterId(resident.id)
            if (id in pending || MigratedDomainStores.characters.isDeleted(id)) return@forEach
            val existing = MigratedDomainStores.characters.settings.value[id]
            val seed = seedPersona(resident)
            val oldSeed = prefs.getString("seed:$id", null)
            if (existing == null) {
                MigratedDomainStores.characters.update(CharacterSettings(
                    characterId = id, displayName = resident.name, persona = seed,
                    contactPolicy = CharacterContactPolicy(proactiveCallsEnabled = false),
                ))
                created++
            } else if (existing.displayName != resident.name ||
                (oldSeed != null && existing.persona == oldSeed && existing.persona != seed)) {
                MigratedDomainStores.characters.update(existing.copy(
                    displayName = resident.name,
                    persona = if (oldSeed != null && existing.persona == oldSeed) seed else existing.persona,
                ))
            }
            if (oldSeed != seed) prefs.edit().putString("seed:$id", seed).apply()
            val priorIdentity = prefs.getString("identity-seed:$id", null)
            val writtenIdentity = CharacterIdentityStore.identities.value[id].orEmpty()
            if (writtenIdentity != resident.identity && (writtenIdentity.isBlank() ||
                (priorIdentity != null && writtenIdentity == priorIdentity))) {
                CharacterIdentityStore.set(id, resident.identity)
            }
            if (priorIdentity != resident.identity) prefs.edit().putString("identity-seed:$id", resident.identity).apply()
            if (!DigitalLifeProfileStore.isResolved(id)) {
                DigitalLifeProfileStore.registerNewLife(id, resident.name, "数字世界原住民", resident.createdAt)
            }
            if (CharacterLifeStore.bodyState(id) == null) {
                CharacterLifeStore.saveBodyState(id, EmbodiedBodyRuntime.storedOrFresh(id, now).toJson())
            }
            // A native citizen owns a persistent, editable home just like any
            // digital character. Seeding does not move them: the authoritative
            // native location is projected immediately afterward.
            DigitalWorldStore.ensureHome(id, resident.name, now)
            DigitalWorldStore.syncNativeResidentLocation(id, resident.currentLocationCode, now)
        }
        return created
    }

    fun fixedContext(characterId: String): String {
        val native = nativeResident(characterId) ?: return ""
        return buildString {
            appendLine("【原住民本人已知的身份与职责】")
            appendLine("你的名字是${native.name}，性别身份=${native.gender.ifBlank { "未说明" }}，身份与工作=${native.identity}；真正的住所=${native.homeLocationCode}。")
            appendLine("现在位于=${native.currentLocationCode}；本人的岗位职责与活动，以已保存的实际日程为准。")
            appendLine("对你来说庭院、咖啡厅、家、街道和其他住户就是真正的生活世界，不会把周围看成手机软件、NPC舞台或虚拟场景。")
            appendLine("你可以有独立的人格、真实体感、私人心思、朋友圈与熟人；你不知道别人的私人心声、用户现实手机和其他没有听见看见的事情。")
            appendLine("公开消息与工作消息只能让你知道已公开的内容；私人消息必须真的送达给你。")
        }.trim()
    }
}
