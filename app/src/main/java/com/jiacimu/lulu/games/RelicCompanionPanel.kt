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
    var busy by remember { mutableStateOf(false) }
    var line by remember(run.id) { mutableStateOf("") }
    var failure by remember(run.id) { mutableStateOf("") }
    var expanded by rememberSaveable(run.id){mutableStateOf(false)}
    LaunchedEffect(openRequest) { if(openRequest>0) expanded=true }
    var typedMessage by rememberSaveable(run.id){mutableStateOf("")}
    val speaker = rememberIslandCompanionVoice { failure = it }
    var speakerSpeaking by remember(run.id) { mutableStateOf(false) }
    var inbox by rememberSaveable(run.id,stateSaver=relicInboxSaver) { mutableStateOf(IslandTeamInbox()) }
    var speechVersion by remember { mutableIntStateOf(0) }
    fun send(raw:String, fromSpeech:Boolean=false) {
        val message=raw.trim()
        if(message.isBlank())return
        inbox=inbox.enqueue(message)
        line="你：" + message
        GameTeamConversationTimeline.recordOwner(
            context, "relic_escape", run.id, run.allies.map { it.id }, message, fromSpeech,
        )
        speechVersion++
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
    val latestChoice by rememberUpdatedState(onChoice)
    val latestPulse by rememberUpdatedState(onTeamPulse)
    val latestInbox by rememberUpdatedState(inbox)
    val latestSpeech by rememberUpdatedState(speechVersion)
    val latestTraveling by rememberUpdatedState(continuousTravel)
    var notifiedSpeech by remember(run.id) { mutableIntStateOf(0) }
    val signals = remember(run.id) { Channel<Unit>(Channel.CONFLATED) }
    var lastTeamPulseTurn by remember(run.id) { mutableIntStateOf(-1) }
    var lastHeldDecisionTurn by remember(run.id) { mutableIntStateOf(run.turns) }
    var lastNearbyWindup by remember(run.id) { mutableStateOf(false) }
    var threatAlertVersion by remember(run.id) { mutableIntStateOf(0) }
    var lastNotifiedThreat by remember(run.id) { mutableIntStateOf(0) }
    val latestThreatAlert by rememberUpdatedState(threatAlertVersion)
    var lastTeamPulseFinished by remember(run.id) {
        mutableStateOf<Set<String>>(emptySet())
    }
    val members = run.allies.map { it.id }
    LaunchedEffect(voice) { speaker.setEnabled(voice) }
    // The relic teammate executes its already chosen route in parallel with
    // player movement, speech and model inference. Threat/phase/rule checks
    // still apply; no model request is made for each physical step.
    LaunchedEffect(run.id, members) {
        while (isActive) {
            delay(650L) // Physical execution only; never an extra model call.
            val now = currentRun()
            if (now.id != run.id) break
            if (!GameCoopPacing.canTick(
                    hasPlan = GameCoopPacing.relicTickActors(now).isNotEmpty(),
                    isForeground = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED),
                    navigating = false,
                    thinking = false,
                    playerSpeaking = false,
                    // The actor filter above pauses errands but keeps a chosen
                    // fight/rescue route active even while enemies are nearby.
                    nearbyThreat = false,
                )) continue
            val after = latestPulse(now.id)
            if (after != null && after.id == now.id && after.teamSteps > now.teamSteps) {
                lastTeamPulseTurn = after.logicalStep
                lastTeamPulseFinished = now.coopPlans.keys - after.coopPlans.keys
            }
        }
    }
    // Moving on a held joystick may create many local movement turns.
    // Do not charge a fresh companion decision for every tile of one gesture.
    // Explicit player messages still wake the real role while traveling.
    LaunchedEffect(run.id,run.turns,run.teamSteps,speechVersion,continuousTravel) {
        val windup = GameCoopPacing.relicImmediateThreat(run)
        if (windup && !lastNearbyWindup) threatAlertVersion++
        lastNearbyWindup = windup
        if (!continuousTravel || speechVersion > notifiedSpeech ||
            threatAlertVersion > lastNotifiedThreat ||
            GameCoopPacing.relicHeldDecisionDue(run,lastHeldDecisionTurn)) {
            notifiedSpeech = speechVersion
            lastNotifiedThreat = threatAlertVersion
            signals.trySend(Unit)
        }
    }
    LaunchedEffect(run.id,members) {
        var requestedTurn = -1
        var requestedSpeech = 0
        var requestedThreat = 0
        for (signal in signals) {
            if (currentRun().phase !in setOf(RelicPhase.EXPLORE,RelicPhase.EXTRACT,RelicPhase.DOWNED)) continue
            val turn = currentRun().logicalStep
            val version = latestSpeech
            val alertVersion = latestThreatAlert
            val urgentCombat = alertVersion > requestedThreat
            if (latestTraveling && requestedSpeech == version && !urgentCombat &&
                !GameCoopPacing.relicHeldDecisionDue(currentRun(),lastHeldDecisionTurn)) continue
            if (requestedTurn == turn && requestedSpeech == version &&
                !urgentCombat) continue
            val unread = latestInbox
            requestedTurn = turn
            requestedSpeech = version
            requestedThreat = alertVersion
            if (latestTraveling) lastHeldDecisionTurn = turn
            busy = true
            failure = ""
            try {
                for (id in members) {
                    val snapshot = currentRun()
                    if (snapshot.allies.none { it.id == id && it.hp > 0 }) continue
                    val message=unread.forRole(id).joinToString("\n")
                    val urgentDown=snapshot.events.any {
                        it.who=="player" && it.action=="down" && it.turn==snapshot.turns
                    }
                    if (!GameCoopPacing.mayReplanAfterTick(
                            snapshot.logicalStep, lastTeamPulseTurn, id,
                            lastTeamPulseFinished, message.isNotBlank())) continue
                    val finishedOwnGoal = snapshot.logicalStep == lastTeamPulseTurn &&
                        id in lastTeamPulseFinished
                    if (message.isBlank() &&
                        (RelicActorPlay.acted(snapshot,id) || id in snapshot.coopPlans) &&
                        !urgentDown && !finishedOwnGoal && !urgentCombat) continue
                    val tactic = RelicActorPlay.decideTactics(context, snapshot, id, message)
                    val result = runCatching {
                        if (tactic != null) Result.success(tactic.action)
                        else RelicActorPlay.decide(snapshot,id,message)
                    }
                        .getOrElse { if(it is CancellationException)throw it else Result.failure(it) }
                    coroutineContext.ensureActive()
                    val choice = result.getOrNull()
                    if (choice == null) {
                        failure = result.exceptionOrNull()?.message ?: "伙伴决定未完成"
                        continue
                    }
                    if (currentRun().id != snapshot.id || currentRun().phase !in
                        setOf(RelicPhase.EXPLORE,RelicPhase.EXTRACT,RelicPhase.DOWNED)) break
                    val alreadyActed = RelicActorPlay.acted(currentRun(),id)
                    val legal = RelicActorPlay.options(currentRun(),id).any { it.id == choice.actionId }
                    val canApply = legal && (!alreadyActed || choice.actionId.startsWith("reserve:") ||
                        choice.actionId=="stop_travel" || choice.actionId.startsWith("plan_"))
                    val applied = canApply && (tactic == null || choice.actionId != "none") &&
                        latestChoice(id,choice)
                    if (!legal && choice.actionId != "none") {
                        failure = "局势已变化，伙伴选择的操作未执行"
                    } else if (canApply && !applied && (tactic == null || choice.actionId != "none")) {
                        failure = "伙伴行动未能保存，请在行囊中查看错误"
                    }
                    if (applied && choice.actionId != "none") {
                        val appliedRun = currentRun()
                        val actual = appliedRun.events.lastOrNull {
                            it.who == id && it.action == "decision" && it.turn >= snapshot.turns
                        }?.text
                        GameTeamConversationTimeline.recordEngineAcceptedAction(
                            context, "relic_escape", snapshot.id, id, snapshot.turns,
                            choice.actionId,
                            actual?.takeIf(String::isNotBlank)
                                ?: "游戏规则已接受 ${choice.actionId}；持续计划仍待实际推进",
                        )
                    }
                    // Tactical actions are already applied (or rejected by the
                    // live rules). Only natural conversation uses the full actor.
                    // A slow utterance must not postpone or repeat the action.
                    val spoken = if (tactic == null) choice else if (tactic.speak) {
                        val scene = currentRun()
                        val reply = RelicActorPlay.decide(scene,id,message,dialogueOnly=true)
                        coroutineContext.ensureActive()
                        if (currentRun().id != scene.id || currentRun().phase !in
                            setOf(RelicPhase.EXPLORE,RelicPhase.EXTRACT,RelicPhase.DOWNED)) break
                        val answer = reply.getOrNull()
                        if (answer == null) {
                            failure = reply.exceptionOrNull()?.message ?: "伙伴语音回复未完成"
                            continue
                        }
                        answer
                    } else null
                    if (spoken == null) continue
                    spoken.modelReply?.let { reply ->
                        com.jiacimu.lulu.data.CharacterObservedMoment.recordScene(
                            id, reply, "迷雾摸金", snapshot.id,
                            turnKey = "${snapshot.logicalStep}:${message.hashCode()}",
                            observation = "角色处在同一场遗迹探险，第${snapshot.turns}回合；" +
                                "当前玩家体力 ${snapshot.hero.hp}，队伍持有${snapshot.carried.size}件战利品。" +
                                message.takeIf(String::isNotBlank)?.let { "玩家说：${it.take(220)}" }.orEmpty(),
                            outward = spoken.speech,
                        )
                    }
                    if(message.isNotBlank())inbox=inbox.acknowledge(id,unread.messages.size)
                    val name = MigratedDomainStores.characters.get(id).displayName
                    if (spoken.speech.isNotBlank()) {
                        line = name + "：" + spoken.speech
                        GameTeamConversationTimeline.recordCompanion(
                            context, "relic_escape", snapshot.id, members, id, spoken.speech,
                        )
                        speaker.enqueue(id,spoken.speech)
                    }
                }
                inbox=inbox.compact(members)
            } finally { busy = false }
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
