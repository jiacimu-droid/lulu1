package com.jiacimu.lulu.data

import android.Manifest
import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.view.Display
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.jiacimu.lulu.MigrationActivity
import com.jiacimu.lulu.qqForwardContextText
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** A real delivered message preview, never generated from a draft or a model intention. */
internal data class CharacterMessageBanner(
    val messageId: String,
    val conversationId: String,
    val title: String,
    val text: String,
    val avatarUri: String? = null,
    val avatarText: String = "",
)

/** All real character chat deliveries share this entry, including ToolRouter's generic tool action. */
internal object CharacterMessageNotifications {
    private val mutableInAppBanner = MutableStateFlow<CharacterMessageBanner?>(null)
    val inAppBanner: StateFlow<CharacterMessageBanner?> = mutableInAppBanner.asStateFlow()

    /** Do not remove a newer message when an older preview times out. */
    fun dismissInApp(messageId: String? = null) {
        if (messageId == null || mutableInAppBanner.value?.messageId == messageId)
            mutableInAppBanner.value = null
    }

    private const val LEGACY_CHANNEL = "lulu_proactive_messages"
    private const val CHANNEL = "lulu_companion_messages_v2"
    private const val PREFS = "lulu_character_message_notifications"

    // Message routing is based on visible owner windows, not model presence or
    // resumed-only state (permission sheets and internal Activity transitions pause it).
    @Volatile private var ownerWindowVisible: Boolean? = null
    private var trackingInstalled = false

    @Synchronized fun install(application: Application) {
        if (trackingInstalled) return
        trackingInstalled = true
        ownerWindowVisible = false
        val started = mutableSetOf<Activity>()
        application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) {
                @Suppress("DEPRECATION")
                val display = activity.window.decorView.display?.displayId
                    ?: activity.windowManager.defaultDisplay.displayId
                if (display == Display.DEFAULT_DISPLAY) {
                    started.add(activity)
                    onOwnerVisibilityChanged(application, true)
                }
            }
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) {
                if (started.remove(activity)) onOwnerVisibilityChanged(application, started.isNotEmpty())
            }
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) {
                if (started.remove(activity)) onOwnerVisibilityChanged(application, started.isNotEmpty())
            }
        })
    }

    // Serialize window transitions with onSaved/notify. If a background
    // delivery wins the race, retract its system banner on entering Lulu.
    @Synchronized internal fun onOwnerVisibilityChanged(context: Context, visible: Boolean?) {
        val previous = ownerWindowVisible
        ownerWindowVisible = visible
        if (visible == true && previous != true) {
            runCatching {
                val manager = context.getSystemService(NotificationManager::class.java)
                manager.activeNotifications.filter {
                    it.id != TEST_ID && it.notification.channelId in setOf(CHANNEL, LEGACY_CHANNEL)
                }.forEach { manager.cancel(it.tag, it.id) }
            }.onFailure {
                android.util.Log.w("LuluMessages", "Could not retract background message banners", it)
            }
        } else if (visible == false) {
            dismissInApp()
        }
    }

    private fun appVisible(): Boolean = ownerWindowVisible
        ?: (UserInteractionPresenceStore.state.value.appVisible == true)

    fun visibleConversation(conversationId: String): Boolean = UserInteractionPresenceStore.state.value.let {
        appVisible() && it.appVisible == true && it.conversationId == conversationId
    }

    fun channelId(context: Context): String {
        val manager = context.getSystemService(NotificationManager::class.java)
        val legacy = manager.getNotificationChannel(LEGACY_CHANNEL)
        // Android cannot increase an existing channel's importance. An explicit
        // quiet/importance choice stays on legacy. Changing ONLY the ringtone
        // does not mean the user opted out of heads-up: migrate to HIGH and
        // preserve that chosen ringtone instead of silently staying DEFAULT.
        val userSetImportance = legacy != null && Build.VERSION.SDK_INT >= 29 &&
            legacy.hasUserSetImportance()
        val userSetSound = legacy != null && Build.VERSION.SDK_INT >= 30 &&
            legacy.hasUserSetSound()
        if (legacy != null && preserveLegacyChannel(
                legacy.importance, userSetImportance, userSetSound, legacy.sound != null
            )) return LEGACY_CHANNEL
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "角色聊天消息",
            NotificationManager.IMPORTANCE_HIGH).apply {
            description = "角色聊天消息的顶部横幅与提示音"
            if (userSetSound && legacy != null) {
                setSound(legacy.sound, legacy.audioAttributes)
                enableVibration(legacy.shouldVibrate())
            } else enableVibration(true)
        })
        return CHANNEL
    }

    /** Only a deliberate importance/silence preference blocks the HIGH migration. */
    internal fun preserveLegacyChannel(
        importance: Int, userSetImportance: Boolean, userSetSound: Boolean,
        hasSound: Boolean,
    ): Boolean = importance != NotificationManager.IMPORTANCE_DEFAULT ||
        userSetImportance || (userSetSound && !hasSound)

    @Synchronized fun onSaved(context: Context, conversation: LuluConversation, message: LuluChatMessage) {
        if (message.sender != LuluChatMessage.Sender.Character || message.status != LuluChatMessage.Status.Sent ||
            conversation.parentConversationId != null || conversation.id.endsWith("-study-focus") ||
            conversation.groupChat?.muted == true ||
            conversation.groupChat?.ownerIncluded == false ||
            visibleConversation(conversation.id)) return
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(context,
                Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return
        val manager = context.getSystemService(NotificationManager::class.java)
        val channel = channelId(context)
        val importance = manager.getNotificationChannel(channel)?.importance ?: NotificationManager.IMPORTANCE_NONE
        if (importance == NotificationManager.IMPORTANCE_NONE) return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getString("last_message_${conversation.id}", null) == message.id) return
        val sameBatch = !message.replyBatchId.isNullOrBlank() &&
            prefs.getString("last_batch_${conversation.id}", null) == message.replyBatchId
        val sender = MigratedDomainStores.characters.get(message.authorCharacterId ?: conversation.characterId)
        val actor = sender.displayName
        val title = conversation.groupChat?.name?.let { "$actor · $it" } ?: actor
        val text = qqForwardContextText(message.content)
            .replace(Regex("^\\[(?:游戏邀约|见面邀约)\\|[^]]+]\\s*"), "").take(600)
        // Foreground and Android notifications are mutually exclusive.
        // Re-read the live presence at delivery, not the page at model request time.
        if (appVisible()) {
            if (!visibleConversation(conversation.id) &&
                importance >= NotificationManager.IMPORTANCE_DEFAULT) {
                mutableInAppBanner.value = CharacterMessageBanner(
                    message.id, conversation.id, title, text.take(180),
                    avatarUri = sender.avatarUri, avatarText = actor.take(2))
            }
            // Never post a system notification while any Lulu page is visible,
            // including when the user explicitly chose a quiet channel.
            return
        }
        val open = PendingIntent.getActivity(context, conversation.id.hashCode(),
            Intent(context, MigrationActivity::class.java)
                .putExtra("open_conversation_id", conversation.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        // Android requires an app-owned monochrome small icon, but messaging
        // notifications can also present the actual sender's portrait as the
        // large icon. Use the same bounded/cached avatar as Lulu's chat UI;
        // never fetch remote media or incur network work while posting.
        val avatar = com.jiacimu.lulu.luluNotificationAvatarBitmap(context, sender.avatarUri)
        val notification = NotificationCompat.Builder(context, channel)
            .setSmallIcon(com.jiacimu.lulu.R.drawable.lulu_exact_icon)
            .apply { if (avatar != null) setLargeIcon(avatar) }
            .setContentTitle(title).setContentText(text.take(180))
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setCategory(NotificationCompat.CATEGORY_MESSAGE).setPriority(NotificationCompat.PRIORITY_HIGH)
            .setOnlyAlertOnce(sameBatch).setAutoCancel(true).setContentIntent(open).build()
        runCatching {
            manager.notify(notificationId(conversation.id), notification)
            prefs.edit().putString("last_message_${conversation.id}", message.id)
                .putString("last_batch_${conversation.id}", message.replyBatchId).apply()
        }.onFailure {
            android.util.Log.w("LuluMessages", "Chat saved; system notification unavailable", it)
        }
    }

    /**
     * Explicit, labeled diagnostic posted through the very same channel as
     * real messages. It never creates a chat message or changes unread state.
     * A successful notify() means Android accepted the request, NOT that an
     * OEM displayed the heads-up (floating notifications remain a user setting).
     */
    fun sendHeadsUpTest(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(context,
                Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return false
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
        val manager = context.getSystemService(NotificationManager::class.java)
        val channel = channelId(context)
        if ((manager.getNotificationChannel(channel)?.importance ?: NotificationManager.IMPORTANCE_NONE)
            < NotificationManager.IMPORTANCE_HIGH) return false
        val open = PendingIntent.getActivity(context, TEST_ID,
            Intent(context, MigrationActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification = NotificationCompat.Builder(context, channel)
            .setSmallIcon(com.jiacimu.lulu.R.drawable.lulu_exact_icon)
            .setContentTitle("露露机 · 横幅测试")
            .setContentText("这是一条测试提醒，不是角色发来的消息")
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setTimeoutAfter(15_000L)
            .setContentIntent(open)
            .build()
        return runCatching {
            manager.notify(TEST_ID, notification)
            true
        }.getOrElse {
            android.util.Log.w("LuluMessages", "Heads-up test notification unavailable", it)
            false
        }
    }

    private const val TEST_ID = 915734

    fun cancel(context: Context, conversationId: String) {
        if (mutableInAppBanner.value?.conversationId == conversationId) dismissInApp()
        context.getSystemService(NotificationManager::class.java).cancel(notificationId(conversationId))
    }

    private fun notificationId(conversationId: String) = "message-$conversationId".hashCode()
}
