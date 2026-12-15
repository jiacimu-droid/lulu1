package com.jiacimu.lulu

import android.os.Bundle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import kotlinx.coroutines.withContext
import com.jiacimu.lulu.ai.LuluAiServices
import com.jiacimu.lulu.data.CharacterIdentityStore
import com.jiacimu.lulu.data.ChatLexiconAutomation
import com.jiacimu.lulu.data.ChatMemoryAutomation
import com.jiacimu.lulu.data.ChatTurnConsistencyAutomation
import com.jiacimu.lulu.data.CommitmentLexiconSync
import com.jiacimu.lulu.data.CommitmentTaskStore
import com.jiacimu.lulu.data.CommitmentTurnAutomation
import com.jiacimu.lulu.data.CompanionPresenceStore
import com.jiacimu.lulu.data.CompanionOnlineStore
import com.jiacimu.lulu.data.DeterministicMemoryAutomation
import com.jiacimu.lulu.data.DigitalLifeProfileStore
import com.jiacimu.lulu.data.DigitalWorldStore
import com.jiacimu.lulu.data.LegacyConversationMigration
import com.jiacimu.lulu.data.LuluAppPreferencesStore
import com.jiacimu.lulu.data.LuluDataBackup
import com.jiacimu.lulu.data.MigratedDomainStores
import com.jiacimu.lulu.data.MemoryModelRuntime
import com.jiacimu.lulu.data.MemorySourceIntegrityRuntime
import com.jiacimu.lulu.data.MeetingExperienceStore
import com.jiacimu.lulu.data.MomentsStore
import com.jiacimu.lulu.data.ProactiveIncomingCallStore
import com.jiacimu.lulu.data.ProactivePerceptionPolicyStore
import com.jiacimu.lulu.data.ProactivePerceptionRuntime
import com.jiacimu.lulu.data.ProactivePerceptionScheduler
import com.jiacimu.lulu.data.RoleReadablePerformanceBridge
import com.jiacimu.lulu.data.SharedExperienceTimeline
import com.jiacimu.lulu.data.UserDataUpgradeGuard
import com.jiacimu.lulu.data.UserProfileContext
import com.jiacimu.lulu.games.LuluGames
import com.jiacimu.lulu.health.HealthCycleStore
import com.jiacimu.lulu.study.PomodoroCompanionSessions
import com.jiacimu.lulu.study.StarWishStores
import com.jiacimu.lulu.system.LuluDeviceToolBridge

class MigrationActivity : ComponentActivity() {
    // Android share-sheet note awaiting a recipient. Never treat a link as verified article content.
    private val incomingSharedNote = androidx.compose.runtime.mutableStateOf<String?>(null)
    // SingleTop receives activity-receipt links through onNewIntent. A fixed
    // onCreate snapshot leaves the current chat on-screen and makes links look inert.
    private val navigationIntent = androidx.compose.runtime.mutableStateOf<android.content.Intent?>(null)
    private val navigationRequestSerial = androidx.compose.runtime.mutableLongStateOf(0L)

    private fun incomingLinkText(intent: android.content.Intent?): String? {
        if (intent?.action != android.content.Intent.ACTION_SEND ||
            !intent.type.orEmpty().startsWith("text/")) return null
        val text = intent.getCharSequenceExtra(android.content.Intent.EXTRA_TEXT)
            ?.toString()?.trim()?.take(3_000).orEmpty()
        return text.takeIf { com.jiacimu.lulu.system.LuluSharedWebLinks.project(it).links.isNotEmpty() }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (startupBlocked) return
        navigationIntent.value = intent
        navigationRequestSerial.longValue += 1L
        incomingLinkText(intent)?.let { incomingSharedNote.value = it }
        if (!runtimeInitialized) return
        val incomingCall = ProactiveIncomingCallStore.pending.value?.active() == true
        setIncomingCallWindow(incomingCall)
        VoiceWakeHandoff.consumeIfVisible(this)
    }

    private var startupBlocked = false
    private var runtimeInitialized = false
    private val runtimeReady = androidx.compose.runtime.mutableStateOf(false)
    private val chatDataReady = androidx.compose.runtime.mutableStateOf(false)
    private val desktopReady = androidx.compose.runtime.mutableStateOf(false)
    private val diagnosticsReady = androidx.compose.runtime.mutableStateOf(false)
    /**
     * Device/OEM foreground-service, WebView and alarm failures are not reasons
     * to crash the Activity or destroy character data. Every sub-system keeps
     * its own failure receipt, and the desktop can still be opened.
     */
    private fun resumePeripheral(stage: String, action: () -> Unit) {
        try {
            action()
        } catch (fatal: ThreadDeath) {
            throw fatal
        } catch (error: Exception) {
            StartupFailureRecovery.recordWarning(applicationContext, stage, error)
        } catch (error: LinkageError) {
            StartupFailureRecovery.recordWarning(applicationContext, stage, error)
        }
    }

    override fun onResume() {
        super.onResume()
        VoiceWakeHandoff.activityVisible = true
        // The in-app Compose card replaces the Android overlay on return.
        ListenTogetherSystemOverlay.dismiss()
        CompanionSystemMiniWindows.dismiss()
        if (startupBlocked || !runtimeInitialized) return
        VoiceWakeHandoff.consumeIfVisible(this)
        resumePeripheral("角色前台感知检查") {
            ProactivePerceptionScheduler.startForegroundChecks(applicationContext)
        }
        resumePeripheral("用户在线状态") {
            com.jiacimu.lulu.data.UserInteractionPresenceStore.initialize(applicationContext)
            com.jiacimu.lulu.data.UserInteractionPresenceStore.setAppVisible(true)
        }
        resumePeripheral("后台陪伴前台服务（受 Android 设备限制）") {
            com.jiacimu.lulu.data.BackgroundCompanionControl.refresh(applicationContext)
        }
        resumePeripheral("恢复专注计时的屏幕查看通知") {
            com.jiacimu.lulu.system.LuluStudyWatch.restoreNotification(applicationContext)
        }
        lifecycleScope.launch(Dispatchers.IO) {
            resumePeripheral("精确闹钟恢复") {
                com.jiacimu.lulu.system.LuluAlarmSystem.initialize(applicationContext)
                CommitmentTaskStore.reconcileAfterRestart()
            }
            resumePeripheral("居民每日低频自主安排") {
                com.jiacimu.lulu.data.ResidentDailyDecision.schedule(applicationContext)
            }
        }
        resumePeripheral("自序计时器") {
            PomodoroCompanionSessions.syncCountdownClock()
            PomodoroCompanionSessions.syncCountUpClock()
        }
    }

    override fun onPause() {
        VoiceWakeHandoff.activityVisible = false
        if (startupBlocked || !runtimeInitialized) {
            super.onPause()
            return
        }
        com.jiacimu.lulu.data.UserInteractionPresenceStore.setAppVisible(false)
        // A foreground banner must never reappear as a stale message after
        // returning from another app; Android retains the real notification.
        com.jiacimu.lulu.data.CharacterMessageNotifications.dismissInApp()
        ProactivePerceptionScheduler.stopForegroundChecks()
        // Move the compact player above other apps only with explicit
        // Android "display over apps" permission.
        ListenTogetherSystemOverlay.present(applicationContext)
        super.onPause()
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations && !isFinishing && runtimeInitialized && !startupBlocked) {
            resumePeripheral("跨应用电话与专注小窗") {
                CompanionSystemMiniWindows.present(applicationContext)
            }
        }
    }

    override fun dispatchTouchEvent(event: android.view.MotionEvent): Boolean {
        if (!startupBlocked && runtimeInitialized &&
            event.actionMasked == android.view.MotionEvent.ACTION_DOWN)
            com.jiacimu.lulu.data.UserInteractionPresenceStore.touch()
        return super.dispatchTouchEvent(event)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val appContext = applicationContext
        StartupFailureRecovery.install(appContext)
        // A backup restore staged in Settings must land before any store
        // reads its files; it only runs when a restore is pending.
        LuluDataBackup.applyPendingRestoreIfNeeded(appContext)
        if (LuluDataBackup.switchUnresolved(appContext)) {
            startupBlocked = true
            // Do not even open crash/consent preferences on a mixed generation.
            setContent { StartupFailureRecovery.RestoreBlockedScreen { recreate() } }
            return
        }
        val retrySession = androidx.lifecycle.ViewModelProvider(this)[StartupRetrySession::class.java]
        StartupFailureRecovery.blocker(appContext, retrySession)?.let { report ->
            startupBlocked = true
            StartupFailureRecovery.display(this, retrySession, report)
            return
        }
        val startupTicket = retrySession.ticket
        // Do not start companions, model/network clients or device perception before
        // this installation has accepted the current user agreement.
        if (!LuluFirstRunAgreement.accepted(appContext)) {
            setContent {
                LuluFirstRunAgreementScreen(
                    onProceed = {
                        if (LuluFirstRunAgreement.accept(appContext)) {
                            recreate()
                            true
                        } else false
                    },
                    onExit = { finish() },
                )
            }
            return
        }
        incomingSharedNote.value = incomingLinkText(intent)
        navigationIntent.value = intent
        setContent {
            if (!desktopReady.value) {
                // No blocking progress dialog or artificial splash delay.
                androidx.compose.foundation.layout.Box(
                    modifier = androidx.compose.ui.Modifier.fillMaxSize()
                        .background(androidx.compose.ui.graphics.Color(0xFFFAF7F2)),
                )
            } else {
                val requestedNavigation = navigationIntent.value
                LuluMigrationRootAppV2(
                    initialConversationId = requestedNavigation?.getStringExtra("open_conversation_id"),
                    initialRouteName = requestedNavigation?.getStringExtra("open_route"),
                    initialTargetCharacterId = requestedNavigation?.getStringExtra("open_character_id"),
                    initialDiaryTitle = requestedNavigation?.getStringExtra("open_diary_title"),
                    initialLexiconSection = requestedNavigation?.getStringExtra("open_lexicon_section"),
                    initialFavoriteEntryId = requestedNavigation?.getStringExtra("open_favorite_entry_id"),
                    initialReadingTitle = requestedNavigation?.getStringExtra("open_reading_title"),
                    initialMeetingInvitationText = requestedNavigation?.getStringExtra("open_meeting_invitation_text"),
                    initialMeetingLocation = requestedNavigation?.getStringExtra("open_meeting_location"),
                    initialMeetingInvitationId = requestedNavigation?.getStringExtra("open_meeting_invitation_id"),
                    navigationRequestId = navigationRequestSerial.longValue,
                    incomingSharedNote = incomingSharedNote.value,
                    onSharedNoteHandled = { incomingSharedNote.value = null },
                    startupReady = runtimeReady.value,
                    chatDataReady = chatDataReady.value,
                    diagnosticsReady = diagnosticsReady.value,
                )
                if (runtimeReady.value) ProactiveIncomingCallOverlay()
            }
        }
        lifecycleScope.launch(Dispatchers.IO) {
        try {
        StartupFailureRecovery.stage("启动安全与旧数据保护")
        LuluAppPreferencesStore.initialize(appContext)
        com.jiacimu.lulu.data.LuluAppearanceStore.initialize(appContext)
        com.jiacimu.lulu.data.LuluCssStore.initialize(appContext)
        UserProfileContext.initialize(appContext)
        // Use saved appearance on the first frame; keep remaining runtime work on IO.
        withContext(Dispatchers.Main) { desktopReady.value = true }
        StartupFailureRecovery.stage("本地聊天与人物列表")
        MigratedDomainStores.initialize(appContext, LegacyConversationMigration.migrateSavedState(appContext))
        withContext(Dispatchers.Main) { chatDataReady.value = true }
        UserDataUpgradeGuard.protectBeforeStoresInitialize(appContext)
        DigitalLifeProfileStore.initialize(appContext)
        LuluRepositories.initialize(appContext)
        withContext(Dispatchers.Main) { diagnosticsReady.value = true }
        LuluRepositories.lexicon.initialize(appContext)
        LuluRepositories.worldBook.initialize(appContext)
        StartupFailureRecovery.stage("原始时间线与人物配置")
        SharedExperienceTimeline.initialize(appContext)
        CharacterIdentityStore.initialize(appContext)
        DigitalWorldStore.initialize(appContext)
        MomentsStore.initialize(appContext)
        // Existing birth estimation reads the authoritative chat store as well
        // as timeline/memory. History projection repair need not gate core UI.
        // Public digital-world ontology: do not delete or recreate people.
        DigitalLifeProfileStore.migrateExistingCharactersToDigitalLife(
            creatorName = UserProfileContext.displayLabel(),
        )
        CompanionPresenceStore.initialize(appContext)
        com.jiacimu.lulu.data.CharacterDevelopmentStore.initialize(appContext)
        com.jiacimu.lulu.data.CharacterLifeStore.initialize(appContext)
        com.jiacimu.lulu.data.CharacterInnerLifeStore.initialize(appContext)
        com.jiacimu.lulu.data.CharacterEvaluationLedger.initialize(appContext)
        com.jiacimu.lulu.data.CharacterDevelopmentRuntime.initialize(appContext)
        com.jiacimu.lulu.data.PerceptionStimulusLedger.initialize(appContext)
        CompanionOnlineStore.initialize(appContext)
        ProactiveIncomingCallStore.initialize(appContext)
        val incomingCall = ProactiveIncomingCallStore.pending.value?.active() == true
        withContext(Dispatchers.Main) { setIncomingCallWindow(incomingCall) }
        MeetingExperienceStore.initialize(appContext)
        HealthCycleStore.initialize(appContext)
        StartupFailureRecovery.stage("角色模型、记忆与设备能力")
        LuluAiServices.initialize(appContext)
        // Past genuine feedback remains available in the shared timeline and
        // growth trail. Do not re-enact old arguments with a fresh API call on
        // every app start.
        MemoryModelRuntime.initialize(appContext)
        com.jiacimu.lulu.data.CloudTaskBridge.initialize(appContext)
        LuluDeviceToolBridge.initialize(appContext)
        ChatAutoVoicePlayback.initialize(appContext)
        LuluGames.initialize(appContext)
        StartupFailureRecovery.stage("自序计时与旧考研数据退出")
        PomodoroCompanionSessions.initialize(appContext)
        // The old exam app is retired; do not reset self-preface or character stores.
        appContext.deleteSharedPreferences("lulu_study_complete")
        StarWishStores.initialize(appContext)
        PomodoroCompanionSessions.syncCountdownClock()

        val retiredExam = appContext.getSharedPreferences("lulu_retired_exam_cleanup_v1", MODE_PRIVATE)
        if (!retiredExam.getBoolean("generated_history_purged", false)) {
            lifecycleScope.launch(Dispatchers.IO) {
                runCatching {
                    RoleReadablePerformanceBridge.retireAutomaticSharing()
                    check(retiredExam.edit().putBoolean("generated_history_purged", true).commit())
                }.onFailure { android.util.Log.w("RetiredExamCleanup", "Legacy exam cleanup needs retry", it) }
            }
        }
        ChatTurnConsistencyAutomation.initialize(appContext)
        DeterministicMemoryAutomation.initialize(appContext)
        ChatMemoryAutomation.initialize(appContext)
        ChatLexiconAutomation.initialize(appContext)
        CommitmentTaskStore.initialize(appContext)
        CommitmentLexiconSync.initialize()
        CommitmentTurnAutomation.initialize(appContext)

        ProactivePerceptionPolicyStore.initialize(appContext)
        StartupFailureRecovery.stage("角色感知与后台调度")
        ProactivePerceptionRuntime.initialize(appContext)
        com.jiacimu.lulu.study.ReadingReflectionStore.initialize(appContext)
        // Migrate any retired legacy persona profile fields into the main persona box once.
        MigratedDomainStores.characters.settings.value.keys.forEach { cid ->
            runCatching { com.jiacimu.lulu.data.CharacterLifeStore.mergeLegacyProfileIntoPersona(cid) }
        }
        StartupFailureRecovery.stage("桌面 Compose 首次渲染")
        withContext(Dispatchers.Main) {
            runtimeInitialized = true
            runtimeReady.value = true
            if (VoiceWakeHandoff.activityVisible) {
                ProactivePerceptionScheduler.startForegroundChecks(appContext)
            }
            window.decorView.postDelayed({
                if (!startupBlocked && runtimeReady.value &&
                    (startupTicket == null || (!isDestroyed && !isFinishing && !isChangingConfigurations))) {
                    StartupFailureRecovery.ready(appContext, startupTicket)
                }
            }, 5_000L)
        }
        // Optional maintenance must not be a prerequisite for navigation.
        // Keep failures local to the task rather than reverting a usable UI.
        lifecycleScope.launch(Dispatchers.IO.limitedParallelism(1)) {
            suspend fun maintain(label: String, work: suspend () -> Unit) {
                try { work() }
                catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (error: Exception) {
                    LuluRepositories.performance.recordError(source = "后台维护", title = label,
                        message = error.message.orEmpty().ifBlank { error.javaClass.simpleName })
                }
            }
            maintain("已存约定与系统闹钟恢复") { CommitmentTaskStore.reconcileAfterRestart() }
            maintain("后台角色唤醒排程初始化") { ProactivePerceptionScheduler.schedule(appContext) }
            kotlinx.coroutines.delay(1_000L)
            maintain("模型配置备份") { UserDataUpgradeGuard.refreshBackup(appContext) }
            maintain("每日自动备份排程恢复") { com.jiacimu.lulu.data.ensureLuluAutoBackupScheduled(appContext) }
            // Historical repair yields between small batches when a user turn
            // is active. A new message can be sent and processed before it.
            maintain("旧聊天时间线补齐") {
                SharedExperienceTimeline.backfillChatHistoryCooperatively(appContext)
                MemorySourceIntegrityRuntime.repairLegacyAfterBackfill(appContext)
            }
        }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            withContext(Dispatchers.Main) {
                runtimeInitialized = false
                runtimeReady.value = false
                chatDataReady.value = false
                diagnosticsReady.value = false
                desktopReady.value = false
                // Keep all existing stores intact when the new version fails.
                startupBlocked = true
                val report = StartupFailureRecovery.recordCurrent(appContext, error)
                StartupFailureRecovery.display(this@MigrationActivity, retrySession, report)
            }
        }
        }
    }
}
