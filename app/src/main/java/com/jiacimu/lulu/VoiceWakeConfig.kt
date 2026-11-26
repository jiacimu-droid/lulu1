package com.jiacimu.lulu

import android.content.Context
import com.jiacimu.lulu.data.MigratedDomainStores
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The microphone has one service; each character owns its own opt-in phrase. */
internal object VoiceWakeConfig {
    data class Target(val conversationId: String, val role: String, val phrase: String, val name: String)
    private val revision = MutableStateFlow(0L)
    val changes = revision.asStateFlow()
    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences("lulu_voice_wake", Context.MODE_PRIVATE)
    @Synchronized private fun migrate(context: Context) {
        val p = prefs(context)
        if (p.getBoolean("roles_v2", false)) return
        val conversation = MigratedDomainStores.chat.conversations.value.firstOrNull {
            it.id == p.getString("conversation", "") && it.groupChat == null
        }
        val word = p.getString("phrase", "").orEmpty()
        val editor = p.edit()
        if (conversation != null && VoiceWakePolicy.normalize(word).length in 2..16 &&
            !conversation.characterId.startsWith("resident:")) {
            editor.putString("phrase:${conversation.characterId}", word).putBoolean("allowed:${conversation.characterId}", true)
        }
        editor.putBoolean("roles_v2", true).remove("conversation").remove("phrase").commit()
    }
    fun allowed(context: Context, role: String): Boolean {
        migrate(context)
        return role.isNotBlank() && !role.startsWith("resident:") && prefs(context).getBoolean("allowed:$role", false)
    }
    fun phrase(context: Context, role: String): String {
        migrate(context)
        return prefs(context).getString("phrase:$role", null)
            ?: MigratedDomainStores.characters.settings.value[role]?.displayName.orEmpty()
    }
    @Synchronized fun save(context: Context, role: String, word: String, enabled: Boolean): Boolean {
        migrate(context)
        if (role.isBlank() || role.startsWith("resident:")) return false
        val normal = VoiceWakePolicy.normalize(word)
        if (enabled && (normal.length !in 2..16 || targets(context).any { it.role != role && VoiceWakePolicy.normalize(it.phrase) == normal })) return false
        val saved = prefs(context).edit().putString("phrase:$role", word.trim()).putBoolean("allowed:$role", enabled).commit()
        if (saved) revision.value += 1
        return saved
    }
    fun targets(context: Context): List<Target> {
        migrate(context)
        val roles = MigratedDomainStores.characters.settings.value
        return MigratedDomainStores.chat.conversations.value.asSequence()
            .filter { it.groupChat == null && it.characterId in roles && allowed(context, it.characterId) }
            .distinctBy { it.characterId }.mapNotNull {
                val word = phrase(context, it.characterId)
                if (VoiceWakePolicy.normalize(word).length !in 2..16) null
                else Target(it.id, it.characterId, word, roles[it.characterId]?.displayName.orEmpty())
            }.toList()
    }
    fun match(targets: List<Target>, spoken: String): Target? {
        val matches = targets.filter { VoiceWakePolicy.matches(it.phrase, spoken) }
            .sortedByDescending { VoiceWakePolicy.normalize(it.phrase).length }
        val first = matches.firstOrNull() ?: return null
        return first.takeUnless { matches.drop(1).any { VoiceWakePolicy.normalize(it.phrase) == VoiceWakePolicy.normalize(first.phrase) } }
    }
}
