package com.jiacimu.lulu.games

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.VolumeOff
import androidx.compose.material.icons.outlined.VolumeUp
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jiacimu.lulu.data.MigratedDomainStores
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlin.coroutines.coroutineContext

/** Event-driven scene adapter. No per-frame model calls, free-running paid timer or shadow identity. */
@Composable
internal fun RelicCompanionPanel(run: RelicRun, continuousTravel: Boolean = false,
    readRun: () -> RelicRun = { run },
    onTeamPulse: (String) -> RelicRun? = { null },
    openRequest: Int = 0,
    inlineControls: Boolean = false,
    externalCue: Pair<Int, String>? = null,
    onCompanionSpoke: (String, String) -> Unit = { _, _ -> },
    onChoice: (String, IslandActorChoice) -> Boolean) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val prefs = remember(context) { context.getSharedPreferences("game_companion_audio",0) }
    // Default ON for a newly installed game. Explicit changes in the centralized
    // game settings apply to the live scene without reopening the expedition.
    var voice by remember { mutableStateOf(prefs.getBoolean("voice",true)) }
    DisposableEffect(prefs) {
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "voice") voice = prefs.getBoolean("voice",true)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    var line by remember(run.id) { mutableStateOf("") }
    var failure by remember(run.id) { mutableStateOf("") }
    var expanded by rememberSaveable(run.id){mutableStateOf(false)}
    LaunchedEffect(openRequest) { if(openRequest>0) expanded=true }
    var typedMessage by rememberSaveable(run.id){mutableStateOf("")}
    val speaker = rememberIslandCompanionVoice { failure = it }
    var speakerSpeaking by remember(run.id) { mutableStateOf(false) }
    var inbox by rememberSaveable(run.id,stateSaver=relicInboxSaver) { mutableStateOf(IslandTeamInbox()) }
    var speechVersion by remember(run.id) { mutableIntStateOf(if (inbox.messages.isEmpty()) 0 else 1) }
    val speechHandoffs = remember(run.id) { mutableMapOf<String, RelicSpeechHandoff>() }
    val dialogueSignals = remember(run.id) { Channel<Unit>(Channel.CONFLATED) }
    val proactiveSpeech = remember(run.id) { mutableSetOf<String>() }
    fun send(raw:String, fromSpeech:Boolean=false) {
        val message=raw.trim()
        if(message.isBlank())return
        inbox=inbox.enqueue(message)
        line="你：" + message
        GameTeamConversationTimeline.recordOwner(
            context, "relic_escape", run.id, run.allies.map { it.id }, message, fromSpeech,
        )
        speechVersion++
        dialogueSignals.trySend(Unit)
    }
    val mic = rememberGameSpeechInput { send(it, fromSpeech = true) }
    val (openMic, toggleOpenMic) = rememberIslandGameOpenMic { spoken ->
        send(spoken, fromSpeech = true)
    }
    val chromeAudio = remember(openMic, speaker) { GameChromeAudio(
        { openMic.active }, { voice },
        { if (openMic.active) openMic.mute() else toggleOpenMic() },
        { voice = !voice; prefs.edit().putBoolean("voice", voice).apply(); speaker.setEnabled(voice) },
        { expanded = !expanded },
    ) }
    if (!inlineControls) RegisterGameChromeAudio(chromeAudio)
    DisposableEffect(speaker, openMic) {
        speaker.setSpeakingListener { speaking ->
            speakerSpeaking = speaking
            openMic.setCompanionSpeaking(speaking)
        }
        onDispose { speaker.setSpeakingListener(null); openMic.stop() }
    }
    val currentRun by rememberUpdatedState(readRun)
    val visibleRun by rememberUpdatedState(run)
    val latestChoice by rememberUpdatedState(onChoice)
    val latestPulse by rememberUpdatedState(onTeamPulse)
    val latestInbox by rememberUpdatedState(inbox)
    val latestSpeech by rememberUpdatedState(speechVersion)
    val latestSpoke by rememberUpdatedState(onCompanionSpoke)
    LaunchedEffect(externalCue?.first) {
        val text = externalCue?.second?.trim().orEmpty()
        if (text.isNotBlank()) send(text, fromSpeech = false)
    }
    val members = run.allies.map { it.id }
    val livePhases = setOf(RelicPhase.EXPLORE, RelicPhase.EXTRACT, RelicPhase.DOWNED)
    LaunchedEffect(voice) { speaker.setEnabled(voice) }

    // Physical route execution has its own clock, independent of both models.
    LaunchedEffect(run.id, members) {
        while (isActive) {
            delay(650L)
            val now = visibleRun
            if (now.id != run.id || now.phase !in livePhases) break
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) &&
                GameCoopPacing.relicTickActors(now).isNotEmpty()) latestPulse(now.id)
        }
    }

    // Each role has an independent tactical lane, including when the player
    // stands still. No full dialogue request can suspend these coroutines.
    LaunchedEffect(run.id, members, speechVersion) {
        coroutineScope {
            for (id in members) launch {
                var lastTurn = -1
                var lastSpeech = speechHandoffs[id]?.version ?: -1
                var lastThreat = false
                var nextAt = 0L
                var nextProactiveSpeech = 0L
                while (isActive) {
                    delay(250L)
                    val observed = visibleRun
                    if (observed.id != run.id || observed.phase !in livePhases) break
                    if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) ||
                        (id in observed.escapedAllies || observed.allies.none { it.id == id && it.hp > 0 })) continue
                    val now = android.os.SystemClock.elapsedRealtime()
                    val version = latestSpeech
                    val newSpeech = version != lastSpeech && version > 0 &&
                        inbox.forRole(id).isNotEmpty()
                    val threat = GameCoopPacing.relicImmediateThreat(observed) ||
                        GameCoopPacing.relicThreat(observed) || observed.hero.hp <= 0
                    val newThreat = threat && !lastThreat
                    if (!threat) lastThreat = false
                    val hasPlan = id in observed.coopPlans
                    val planNeedsCombatReview = threat && hasPlan &&
                        id !in GameCoopPacing.relicTickActors(observed)
                    if (now < nextAt && !newSpeech && !newThreat) continue
                    if (hasPlan && !newSpeech && !newThreat && !planNeedsCombatReview) continue
                    val snapshot = currentRun()
                    if (snapshot.id != run.id || snapshot.phase !in livePhases ||
                        (id in snapshot.escapedAllies || snapshot.allies.none { it.id == id && it.hp > 0 })) continue
                    val useDecision = com.jiacimu.lulu.ai.ToolDecision.enabled(context) &&
                        com.jiacimu.lulu.ai.ToolDecision.availableConfigurations(
                            com.jiacimu.lulu.ai.LuluAiServices.connectionStore.library.value
                        ).any { it.id == com.jiacimu.lulu.ai.ToolDecision.configurationId(context) }
                    // Legacy installations keep event-driven fallback rather
                    // than making full-context calls on a high-frequency clock.
                    if (!useDecision && snapshot.logicalStep == lastTurn &&
                        !newSpeech && !newThreat) continue
                    lastTurn = snapshot.logicalStep
                    lastSpeech = version
                    lastThreat = threat
                    val heard = if (newSpeech) inbox.forRole(id).joinToString("\n") else ""
                    val tactic = RelicActorPlay.decideTactics(context, snapshot, id, heard)
                    coroutineContext.ensureActive()
                    val current = currentRun()
                    if (current.id != snapshot.id || current.phase !in livePhases) break
                    if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) continue
                    // A newer spoken request supersedes an in-flight tactical choice.
                    if (speechVersion != version) continue
                    if (tactic == null && useDecision) {
                        // Do not turn a failed fast request into a train of
                        // expensive full-memory requests; retry on a bounded clock.
                        nextAt = android.os.SystemClock.elapsedRealtime() + 6000L
                        failure = "战术 Decision 暂不可用，正在保留已有行动"
                        if (newSpeech) {
                            speechHandoffs[id] = RelicSpeechHandoff(version, "none", false, null,
                                "战术服务暂不可用，本次没有执行新的动作")
                        }
                        continue
                    }
                    val choice = if (tactic != null) tactic.action else {
                        val result = RelicActorPlay.decide(snapshot,id,heard,tacticalOnly=true)
                        val answer = result.getOrNull()
                        if (answer == null) {
                            failure = result.exceptionOrNull()?.message ?: "伙伴战术决定未完成"
                            if (newSpeech) speechHandoffs[id] = RelicSpeechHandoff(version,
                                "none", false, null, "战术判断未完成，本次没有执行新动作")
                            nextAt = android.os.SystemClock.elapsedRealtime() + 6000L
                            continue
                        }
                        answer
                    }
                    coroutineContext.ensureActive()
                    val live = currentRun()
                    if (live.id != snapshot.id || live.phase !in livePhases) break
                    if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) continue
                    if (speechVersion != version) continue
                    val fresh = if (choice.autonomousRelicStep)
                        live.copy(teamSteps = live.teamSteps + 1) else live
                    val legal = RelicActorPlay.options(fresh,id).any { it.id == choice.actionId }
                    val applied = choice.actionId != "none" && legal && latestChoice(id,choice)
                    if (applied) {
                        val after = currentRun()
                        val actual = after.events.lastOrNull {
                            it.who == id && it.action == "decision"
                        }?.text
                        GameTeamConversationTimeline.recordEngineAcceptedAction(
                            context, "relic_escape", snapshot.id, id, after.logicalStep,
                            choice.actionId, actual?.takeIf(String::isNotBlank)
                                ?: "游戏规则已接受 ${choice.actionId}；持续计划仍待实际推进",
                        )
                        failure = ""
                    } else if (choice.actionId != "none") {
                        failure = "局势已变化，伙伴将重新判断"
                    }
                    val finished = android.os.SystemClock.elapsedRealtime()
                    if (newSpeech) {
                        val after = currentRun()
                        val selectedPlan = after.coopPlans[id]
                        val wait = selectedPlan != null &&
                            ((applied && choice.actionId in setOf("plan_regroup","regroup",
                                "plan_rescue","rush_rescue")) || tactic?.awaitArrival == true)
                        speechHandoffs[id] = RelicSpeechHandoff(version, choice.actionId,
                            applied, if (wait) selectedPlan else null, "")
                        // Start the chosen route before waking full dialogue.
                        if (applied && selectedPlan != null &&
                            id in GameCoopPacing.relicTickActors(after)) latestPulse(after.id)
                    }
                    nextAt = finished + if (applied) 1200L else 4000L
                    // User speech is dispatched directly by send(), not by
                    // tactical inference. Only voluntary speech uses this cue.
                    if (tactic?.speak == true && heard.isBlank() && finished >= nextProactiveSpeech) {
                        nextProactiveSpeech = finished + 15000L
                        proactiveSpeech.add(id)
                        dialogueSignals.trySend(Unit)
                    }
                }
            }
        }
    }

    // Full identity, memory and private moment are preserved here. Messages
    // are acknowledged only after this independent dialogue lane completes.
    LaunchedEffect(run.id,members) {
        if (latestInbox.messages.isNotEmpty()) dialogueSignals.trySend(Unit)
        for (signal in dialogueSignals) {
            if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) continue
            val unread = inbox
            val batchVersion = speechVersion
            for (id in members) {
                val initial = currentRun()
                if (initial.id != run.id || initial.phase !in livePhases) break
                if (initial.allies.none { it.id == id }) continue
                val message = unread.forRole(id).joinToString("\n")
                val voluntary = proactiveSpeech.remove(id)
                if (message.isBlank() && !voluntary) continue
                val version = batchVersion
                if (speechVersion != version) {
                    dialogueSignals.trySend(Unit)
                    break
                }
                var handoff = ""
                if (message.isNotBlank()) {
                    val deadline = android.os.SystemClock.elapsedRealtime() + 20000L
                    while (isActive) {
                        val board = visibleRun
                        if (board.id != run.id || board.phase !in livePhases ||
                            speechVersion != version) break
                        val receipt = speechHandoffs[id]?.takeIf { it.version == version }
                        val expired = android.os.SystemClock.elapsedRealtime() >= deadline
                        if (receipt != null && (!receipt.isMoving(board,id) || expired)) {
                            // Compose can still show the pre-action frame. Read
                            // authoritative state before declaring the route over.
                            val actual = currentRun()
                            if (actual.id != run.id || actual.phase !in livePhases) break
                            if (!receipt.isMoving(actual,id) || expired) {
                                handoff = receipt.describe(actual,id)
                                break
                            }
                        }
                        if (expired || board.allies.none { it.id == id && it.hp > 0 }) {
                            handoff = "尚无确认的新动作回执，请按当前实际位置和状态交流"
                            break
                        }
                        delay(100L)
                    }
                    if (speechVersion != version) {
                        dialogueSignals.trySend(Unit)
                        continue
                    }
                }
                val scene = currentRun()
                if (scene.id != run.id || scene.phase !in livePhases) break
                val result = RelicActorPlay.decide(scene,id,message,dialogueOnly=true,
                    actionHandoff=handoff)
                coroutineContext.ensureActive()
                val spoken = result.getOrNull()
                if (spoken == null) {
                    failure = result.exceptionOrNull()?.message ?: "伙伴语音回复未完成"
                    continue
                }
                val live = currentRun()
                if (live.id != scene.id || live.phase !in livePhases) break
                spoken.modelReply?.let { reply ->
                    com.jiacimu.lulu.data.CharacterObservedMoment.recordScene(
                        id, reply, "迷雾摸金", scene.id,
                        turnKey = "dialogue:${scene.logicalStep}:${message.hashCode()}",
                        observation = "角色处在同一场遗迹探险，第${scene.turns}回合；" +
                            "当前玩家体力 ${scene.hero.hp}，队伍持有${scene.carried.size}件战利品。" +
                            message.takeIf(String::isNotBlank)?.let { "玩家说：${it.take(220)}" }.orEmpty(),
                        outward = spoken.speech,
                    )
                }
                if (message.isNotBlank()) inbox = inbox.acknowledge(id,unread.messages.size)
                if (spoken.speech.isNotBlank()) {
                    val name = MigratedDomainStores.characters.get(id).displayName
                    line = name + "：" + spoken.speech
                    latestSpoke(id, spoken.speech)
                    GameTeamConversationTimeline.recordCompanion(
                        context, "relic_escape", scene.id, members, id, spoken.speech,
                    )
                    speaker.enqueue(id,spoken.speech)
                }
            }
            inbox = inbox.compact(members)
        }
    }
    // Captions are presentation, not a blocking game menu. An already spoken line
    // leaves the world visible and fades after playback (or after a short text hold).
    LaunchedEffect(line, speakerSpeaking) {
        if (line.isNotBlank() && !speakerSpeaking) {
            delay(6500L)
            if (!speakerSpeaking) line = ""
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val landscape = maxWidth > maxHeight
        val captionWidth = if (landscape) minOf(maxWidth * .38f, 360.dp)
            else maxWidth * .86f
        val subtitleStyle = TextStyle(shadow = Shadow(
            color = Color(0xFF000000), offset = Offset(0f, 2f), blurRadius = 5f))
        if (inlineControls) {
            Row(
                Modifier.align(Alignment.TopCenter).padding(top = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Surface(
                    onClick = { if (openMic.active) openMic.mute() else toggleOpenMic() },
                    color = if (openMic.active) Color(0xFF375A49) else Color(0xDD172934),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Box(Modifier.size(48.dp, 44.dp), contentAlignment = Alignment.Center) {
                        Text(if (openMic.active) "关麦" else "开麦",
                            color = Color.White, fontSize = 12.sp)
                    }
                }
                Surface(
                    onClick = {
                        voice = !voice
                        prefs.edit().putBoolean("voice", voice).apply()
                        speaker.setEnabled(voice)
                    },
                    color = Color(0xDD172934), shape = RoundedCornerShape(12.dp),
                ) {
                    Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) {
                        Icon(if (voice) Icons.Outlined.VolumeUp else Icons.Outlined.VolumeOff,
                            if (voice) "关闭队友语音" else "开启队友语音",
                            tint = Color.White, modifier = Modifier.size(21.dp))
                    }
                }
                Surface(
                    onClick = { expanded = true }, color = Color(0xDD172934),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) {
                        Text("打字", color = Color.White, fontSize = 12.sp)
                    }
                }
            }
        }
        Column(Modifier.align(Alignment.TopCenter)
                .padding(top = if (inlineControls) 51.dp else 52.dp)
                .widthIn(max = captionWidth)
                .padding(horizontal = 6.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
            horizontalAlignment = Alignment.CenterHorizontally) {
            if (inlineControls && openMic.status.isNotBlank() &&
                (openMic.active || openMic.status != "麦克风已关闭")) {
                Text(openMic.status, color = Color(0xFFE6F3EA), style = subtitleStyle,
                    fontSize = 10.sp, textAlign = TextAlign.Center, maxLines = 2)
            }
            if (inlineControls && openMic.recoverablePartial) {
                TextButton(onClick = { openMic.sendRecoveredPartial() }) {
                    Text("发送识别到的文字", color = Color(0xFFFFD894))
                }
            }
            if (line.isNotBlank()) Text(line,
                color = Color.White, style = subtitleStyle,
                fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center, lineHeight = 19.sp,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (openMic.active && openMic.partial.isNotBlank())
                Text("你：" + openMic.partial,
                    color = Color(0xFFE6F3EA), style = subtitleStyle,
                    fontSize = 12.sp, textAlign = TextAlign.Center,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (failure.isNotBlank()) Text(failure,
                color = Color(0xFFFFCBAF), style = subtitleStyle,
                fontSize = 11.sp, textAlign = TextAlign.Center,
                maxLines = 2, overflow = TextOverflow.Ellipsis)

        }
    }
    // Full conversation controls appear only on demand, outside the tiny
    // bottom-centre play toolbar. The world remains the first visual priority.
    if(expanded) AlertDialog(
        onDismissRequest = { expanded = false },
        containerColor = Color(0xFF182C38),
        titleContentColor = Color.White,
        textContentColor = Color(0xFFE6F3EA),
        title = { Text("队伍交流",fontSize=17.sp) },
        text = {
            Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
                Text("角色会继续自己选定的行动；你可以随时商量改变路线。",
                    fontSize=11.sp,color=Color(0xFFB5D3D6))
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement=Arrangement.spacedBy(5.dp)) {
                    listOf(if(run.phase==RelicPhase.DOWNED) "你能来救救我吗？"
                        else "宝箱留给我开，好不好？",
                        "帮我拿着宝物","帮我牵制那个守卫","我开箱，你掩护我","撤离门集合"
                    ).forEach { suggestion ->
                        AssistChip(onClick={send(suggestion);expanded=false},
                            label={Text(suggestion,fontSize=10.sp)},
                            colors=AssistChipDefaults.assistChipColors(
                                containerColor=Color(0xFF304759),
                                labelColor=Color(0xFFE6F3EA)))
                    }
                }
                OutlinedTextField(value=typedMessage,
                    onValueChange={typedMessage=it},
                    modifier=Modifier.fillMaxWidth(),maxLines=3,
                    placeholder={Text("跟伙伴说句话…",fontSize=12.sp)})
                Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick={openMic.stop();speaker.stop();mic();expanded=false}) {
                        Text("单次语音",color=Color(0xFFFFD894))
                    }
                    TextButton(onClick={send(typedMessage);typedMessage="";expanded=false},
                        enabled=typedMessage.isNotBlank()) {
                        Text("发送",color=Color(0xFFFFD894))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick={expanded=false}) {
                Text("回到游戏",color=Color(0xFFFFD894))
            }
        },
    )
}

private val relicInboxSaver = Saver<IslandTeamInbox,String>(
    save={it.toJson()},restore={IslandTeamInbox.fromJson(it)},
)

/** Transient coordination only: the board remains the sole source of truth. */
internal data class RelicSpeechHandoff(
    val version: Int, val actionId: String, val applied: Boolean,
    val plan: RelicCoopPlan?, val failure: String,
) {
    fun isMoving(s: RelicRun, id: String): Boolean {
        val chosen = plan ?: return false
        val live = s.coopPlans[id] ?: return false
        val actor = s.allies.firstOrNull { it.id == id && it.hp > 0 } ?: return false
        if (live.kind != chosen.kind || live.targetId != chosen.targetId ||
            live.itemId != chosen.itemId) return false
        if (chosen.kind == "regroup" &&
            RelicEscapeRules.distance(actor.x,actor.y,s.hero.x,s.hero.y) <= 1) return false
        return RelicCoopTravel.hasPendingStep(s, actor)
    }

    fun describe(s: RelicRun, id: String): String {
        if (failure.isNotBlank()) return failure
        val actor = s.allies.firstOrNull { it.id == id }
        val distance = actor?.let { RelicEscapeRules.distance(it.x,it.y,s.hero.x,s.hero.y) }
        val state = when {
            actor == null || actor.hp <= 0 -> "角色目前无法继续行动"
            plan?.kind == "regroup" && distance != null && distance <= 1 -> "实际已到达玩家身边"
            isMoving(s,id) -> "行程仍在进行，不能称已经完成"
            plan != null -> "原行程已结束或改变，是否完成以当前坐标、背包和事件为准"
            applied -> "动作已被游戏规则接受，实际效果以最新事件为准"
            actionId == "none" -> "没有选择新的动作，可以继续原计划或自然聊天"
            else -> "动作没有执行成功，不能称已完成"
        }
        return "本次战术选择=$actionId；$state；当前与玩家距离=${distance ?: "未知"}"
    }
}
