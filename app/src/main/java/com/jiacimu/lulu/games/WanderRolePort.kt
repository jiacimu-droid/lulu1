package com.jiacimu.lulu.games

import android.content.Context
import com.jiacimu.lulu.CallSpeechPcmEnvelope
import com.jiacimu.lulu.LuluSpeechEngine
import com.jiacimu.lulu.VoicePerformance
import com.jiacimu.lulu.VoiceSynthesisPolicy
import com.jiacimu.lulu.data.CharacterVoicePreferenceStore
import com.jiacimu.lulu.ai.CompanionContextMode
import com.jiacimu.lulu.ai.LuluAiServices
import com.jiacimu.lulu.ai.ModelUsage
import com.jiacimu.lulu.ai.ModelConversationMessage
import com.jiacimu.lulu.data.MigratedDomainStores
import com.jiacimu.lulu.data.EventEvidenceKind
import com.jiacimu.lulu.data.SharedExperienceTimeline
import java.time.Instant
import java.util.UUID
import java.util.function.Consumer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject

/** Uses the character's existing game model and context, not a new provider/configuration. */
class WanderRolePort(context: Context) {
    private var meetingInviteRole = ""
    private var meetingInviteId = ""

    fun setMeetingInvitation(role: String?, id: String?) {
        meetingInviteRole = role.orEmpty().take(128)
        meetingInviteId = id.orEmpty().take(128)
    }

    private fun liveMeetingInvitation(): com.jiacimu.lulu.data.MeetingInvitationRecord? {
        if (meetingInviteRole.isBlank() || meetingInviteId.isBlank()) return null
        return com.jiacimu.lulu.data.MeetingExperienceStore.invitation(meetingInviteId)?.takeIf {
            it.characterId == meetingInviteRole && it.status == com.jiacimu.lulu.data.MeetingInvitationStatus.PENDING
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var busy = false
    private var generation: Job? = null
    private val appContext = context.applicationContext
    private data class Receipt(val token: String, val role: String, val session: String, val event: String = "first-lantern")
    private var receipt: Receipt? = null

    private data class VoiceLine(val role: String, val session: String, val token: String, val words: String)
    private class Playing(val line: VoiceLine, val answer: (JSONObject) -> Unit)
    private var voiceLine: VoiceLine? = null
    private var playing: Playing? = null
    private var engine: LuluSpeechEngine? = null
    private var voiceEpoch = 0L
    private var foreground = true
    private var closed = false

    private fun cancelVoice(clear: Boolean) {
        if (clear) {
            voiceEpoch++
            voiceLine = null
        }
        val previous = playing
        playing = null
        if (previous != null) {
            detachVoiceMotion()
            engine?.stop()
            previous.answer(JSONObject().put("cancelled", true))
        }
    }

    fun setForeground(active: Boolean) {
        if (closed || active == foreground) return
        foreground = active
        if (!active) {
            cancelVoice(clear = true)
            generation?.cancel()
        }
    }

    private fun detachVoiceMotion() {
        engine?.onPlaybackPosition = null
        engine?.onPlaybackState = null
    }

    private fun listen(line: VoiceLine, answer: (JSONObject) -> Unit, progress: ((JSONObject) -> Unit)? = null) {
        if (playing != null) {
            answer(JSONObject().put("error", "这句正在播放或准备声音。"))
            return
        }
        if (!VoiceSynthesisPolicy.meetingPlayable(appContext)) {
            answer(JSONObject().put("error", "设备语音未开启或静音，字幕还在。"))
            return
        }
        val job = Playing(line, answer)
        playing = job
        try {
            val output = engine ?: LuluSpeechEngine(appContext).also { engine = it }
            val provider = appContext.getSharedPreferences("lulu_advanced_settings", Context.MODE_PRIVATE)
                .getString("tts_provider", "system").orEmpty()
            val envelope = if (progress != null && provider in setOf("elevenlabs", "minimax", "moss"))
                CallSpeechPcmEnvelope(24_000) else null
            var audible = false
            var lastFrameMs = -70L
            detachVoiceMotion()
            if (envelope != null && progress != null) {
                output.onPlaybackState = { active ->
                    scope.launch {
                        if (playing === job && foreground && !closed) audible = active
                    }
                }
                output.onPlaybackPosition = { elapsed ->
                    scope.launch {
                        if (playing === job && foreground && !closed && audible && elapsed in 0L..60000L &&
                            elapsed - lastFrameMs >= 70L) {
                            val level = envelope.levelAt(elapsed)
                            if (level != null) {
                                lastFrameMs = elapsed
                                progress(JSONObject().put("kind", "voiceLevel").put("ms", elapsed).put("level", level))
                            }
                        }
                    }
                }
            }
            output.speak(
                text = VoicePerformance.forPlayback(appContext, line.words),
                scope = scope,
                voiceIdOverride = CharacterVoicePreferenceStore.playbackVoiceId(line.role),
                source = "wander_role_voice",
                onPcmFrame = { bytes, offset, length -> envelope?.append(bytes, offset, length) },
                onFinished = {
                    scope.launch {
                        if (playing !== job || closed) return@launch
                        playing = null
                        detachVoiceMotion()
                        if (output.lastPlaybackSucceeded) job.answer(JSONObject().put("played", true))
                        else job.answer(JSONObject().put("error", "这句没能播出来，字幕还在。"))
                    }
                },
            )
            scope.launch {
                kotlinx.coroutines.delay(52_000)
                if (playing === job) {
                    playing = null
                    detachVoiceMotion()
                    output.stop()
                    job.answer(JSONObject().put("error", "声音没能及时播放，字幕还在。"))
                }
            }
        } catch (_: Exception) {
            playing = null
            detachVoiceMotion()
            engine?.stop()
            answer(JSONObject().put("error", "这句没能播出来，字幕还在。"))
        }
    }

    private val modelPrefs = appContext.getSharedPreferences("wander-game-model", Context.MODE_PRIVATE)

    private fun modelChoice(): String? = modelPrefs.getString("archive", null)

    private fun gameModels(data: JSONObject, answer: (JSONObject) -> Unit) {
        fun fail(text: String) = answer(JSONObject().put("error", text))
        if (!foreground || !data.optString("session").matches(SESSION)) {
            fail("游戏会话已经结束。")
            return
        }
        val store = LuluAiServices.connectionStore
        val archives = store.library.value.archives.filterNot { it.model.startsWith("jev-") }
        if (data.optString("type") == "setGameModel") {
            val id = data.optString("model")
            if (archives.none { it.id == id }) { fail("找不到这个文字模型。"); return }
            if (!modelPrefs.edit().putString("archive", id).commit()) {
                fail("这次没保存模型，可以再试。")
                return
            }
            answer(JSONObject().put("saved", true))
            return
        }
        val selected = (modelChoice() ?: store.selectedArchiveId(ModelUsage.Game))
            ?.takeIf { id -> archives.any { it.id == id } }
        answer(JSONObject().put("selected", selected)
            .put("models", JSONArray(archives.map {
                JSONObject().put("id", it.id).put("label", store.archiveLabel(it))
            })))
    }

    private fun gameChat(data: JSONObject, name: String?, answer: (JSONObject) -> Unit) {
        fun fail(text: String) = answer(JSONObject().put("error", text))
        val speaker = data.optString("speaker")
        val person = data.optString("person")
        val role = data.optString("role")
        val message = data.optString("message").trim()
        val persona = data.optString("persona").trim()
        val resident = speaker == "resident"
        val localResident = resident && role.isEmpty()
        val arrival = data.optString("arrival")
        val isArrival = arrival.isNotEmpty()
        val invitationId = data.optString("meetingInvitationId")
        val bedroomScene = arrival == "bedroom"
        val arrivalName = if (bedroomScene) "河畔小屋的卧室" else WanderMeetingSites.nameForArrival(arrival)
        val positions = data.optJSONObject("positions")
        val bedroomPlayer = positions?.optJSONObject("player")
        val bedroomCompanion = positions?.optJSONObject("companion")
        fun inBedroom(point: JSONObject?): Boolean = point != null &&
            point.optDouble("x") in -39.075..-32.315 && point.optDouble("z") in 8.185..12.745 &&
            kotlin.math.abs(point.optDouble("y") - .05) < .20
        val bedroomReady = !bedroomScene || invitationId.isEmpty() &&
            inBedroom(bedroomPlayer) && inBedroom(bedroomCompanion) &&
            kotlin.math.hypot(bedroomPlayer!!.optDouble("x") - bedroomCompanion!!.optDouble("x"),
                bedroomPlayer.optDouble("z") - bedroomCompanion.optDouble("z")) < 4 &&
            kotlin.math.abs(bedroomPlayer.optDouble("y") - bedroomCompanion.optDouble("y")) < .16
        val validInput = if (isArrival) speaker == "companion" && arrivalName != null &&
            bedroomReady && message.isEmpty() && data.optBoolean("voiceForeground") &&
            (data.optJSONArray("options")?.length() ?: 0) == 0
        else message.length in 1..300
        if (!foreground || !data.optString("session").matches(SESSION) || !validInput ||
            if (resident) person !in WANDER_RESIDENTS || persona.length !in 1..900 || (!localResident && name == null)
            else speaker != "companion" || name == null) {
            fail("对话内容不完整，或角色已经不在身边。")
            return
        }
        if (busy) { fail("有一轮游戏回复还在进行。"); return }
        val invitation = if (invitationId.isNotEmpty()) {
            val live = liveMeetingInvitation()
            if (!isArrival || invitationId != meetingInviteId || live?.characterId != role ||
                WanderMeetingSites.siteForSavedCard(live.location) != arrival) {
                fail("这次邀请已失效，或者不是原来约好的角色或地点。")
                return
            }
            live
        } else null
        val history = data.optJSONArray("recent") ?: JSONArray()
        if (history.length() > 8) { fail("对话太长，请重新打开对话。"); return }
        val previous = (0 until history.length()).mapNotNull { i ->
            val item = history.optJSONObject(i) ?: return@mapNotNull null
            val type = when (item.optString("role")) {
                "user" -> ModelConversationMessage.Role.USER
                "assistant" -> ModelConversationMessage.Role.ASSISTANT
                else -> return@mapNotNull null
            }
            val words = item.optString("text").trim()
            if (words.length !in 1..500) null else ModelConversationMessage(type, words)
        }
        if (previous.size != history.length()) { fail("对话内容格式不完整。"); return }
        val facts = JSONObject().put("场景", data.optString("scene").take(420))
        if (arrivalName != null) facts.put("程序事件（不是玩家发言）", if (bedroomScene)
            "玩家与你都实际在河畔小屋的卧室。玩家打开了这里的对话，没有说新台词。"
            else "刚刚两人都实际到达了同一个会合点：$arrivalName。")
        if (invitation != null) facts.put("角色昔日邀请原话（背景材料，不是新消息）", invitation.message.take(500))
        if (localResident) {
            facts.put("街坊本人资料", persona).put("已说过的话", history).put("玩家当前原话", message)
        }
        val offered = data.optJSONArray("options") ?: JSONArray()
        val options = if (!localResident && offered.length() in 1..4) {
            (0 until offered.length()).mapNotNull { index ->
                val choice = offered.optJSONObject(index) ?: return@mapNotNull null
                val action = choice.optString("id")
                val label = choice.optString("label").trim()
                if ((action == "follow" || !resident && action.matches(Regex("roam[0-2]"))) &&
                    label.length in 1..80) action to label else null
            }.toMap()
        } else emptyMap()
        if (options.isNotEmpty()) facts.put("眼下可走的路线", JSONObject(options))
        val requestedVisuals = data.optJSONArray("visuals")
        val visuals = if (speaker == "companion" && data.optBoolean("voiceForeground") &&
            requestedVisuals != null && requestedVisuals.length() <= VISUAL_LABELS.size) {
            (0 until requestedVisuals.length()).map { requestedVisuals.optString(it) }.filter(VISUAL_LABELS::containsKey).toSet()
        } else emptySet()
        if (visuals.isNotEmpty()) facts.put("可选的身体表达", JSONObject(VISUAL_LABELS.filterKeys(visuals::contains)))
        val instruction = if (visuals.isNotEmpty()) {
            val situation = if (isArrival) "你们已在现场相遇。可以按自己当下的意愿招呼、只做动作、只说话或都不做。" else
                "接玩家此刻的原话。按自己的意愿说话、做身体表达或保持安静。"
            "你是 App 原角色，正在《与你漫游》现场。$situation 不代说，不声称动作或出发已经发生。" +
            """只输出 JSON：{"speech":"想说的话或空字符串","visual":null,"actionId":null}。""" +
            "visual 只能选此刻确实想做的已提供身体表达，或留空；actionId 只能选已提供的路线，或留空。"
        } else if (bedroomScene)
            "这是两人同处卧室的场景开场。只输出你此刻想说的自己的话，不代说、不虚构已发生的动作。"
        else if (isArrival)
            "这是你与玩家真正在现场会合时的第一句话。以 App 原角色的身份自然开口，只说自己的短台词。不代玩家说话、不编造此前对白，不输出动作。"
        else if (localResident)
            "扮演素材中这个虚构东京街区的居民，接当前一句话。可以有自己的想法，但只输出本人自然说的短台词，不编造已经发生的任务、约会或动作。"
        else if (options.isEmpty())
            "你以 App 原角色身份在《与你漫游》中与你面前的玩家聊天。只说此刻要说的话，别把想做的动作说成已经做成。"
        else
            "你以 App 原角色身份在《与你漫游》中聊天。可以自行提议前往一个可走的地点、跟随玩家，或留下。" +
            "先回应玩家当前原话和意愿。若要出发，在 speech 中用你自己的话先说提议，" +
            "再把对应选项的 ID 放进 actionId。若决定留在原地，只写台词并把 actionId 设为 null。" +
            """只输出 JSON 对象 {"speech":"你的台词","actionId":null}。行走由游戏执行，不要宣称已到。"""
        if (invitation != null &&
            com.jiacimu.lulu.data.MeetingExperienceStore.acceptInvitation(invitation.id) == null) {
            fail("这份邀请已经处理过了。")
            return
        }
        busy = true
        cancelVoice(clear = true)
        val epoch = voiceEpoch
        generation = scope.launch {
            try {
                val reply = withTimeout(18_000) {
                    LuluAiServices.gateway.generate(
                        characterId = if (localResident) "wander-town:$person" else role,
                        facts = facts.toString(), instruction = instruction, source = "游戏 · 与你漫游",
                        title = if (isArrival) "与你漫游·会合开场" else "与你漫游·街区闲聊",
                        usage = ModelUsage.Game, maxTokens = 300,
                        connectionOverride = modelChoice()?.let(LuluAiServices.connectionStore::resolveConnection),
                        contextMode = if (localResident) CompanionContextMode.Isolated else CompanionContextMode.Full,
                        conversation = if (localResident || isArrival) emptyList() else previous +
                            ModelConversationMessage(ModelConversationMessage.Role.USER, message),
                    ).getOrThrow()
                }
                val raw = reply.text.trim()
                val structured = options.isNotEmpty() || visuals.isNotEmpty()
                val parsed = if (!structured) null else runCatching {
                    JSONObject(raw.removePrefix("```json").removePrefix("```").removeSuffix("```").trim())
                }.getOrNull()
                val words = (if (parsed != null) parsed.optString("speech")
                    else if (structured && (raw.startsWith("{") || raw.startsWith("```"))) "" else raw).trim().take(500)
                val action = parsed?.optString("actionId")?.takeIf(options::containsKey)
                val visual = parsed?.optString("visual")?.takeIf(visuals::contains)
                val quiet = visuals.isNotEmpty() && parsed != null && parsed.opt("speech") is String && words.isBlank() &&
                    (parsed.isNull("visual") || parsed.optString("visual").isBlank()) &&
                    (parsed.isNull("actionId") || parsed.optString("actionId").isBlank())
                if (!foreground || voiceEpoch != epoch) fail("你已离开这段对话。")
                else if (!localResident && role !in MigratedDomainStores.characters.settings.value) fail("这位角色已被移除。")
                else if (words.isBlank() && visual == null && !quiet) fail("角色这轮没有说话。")
                else {
                    val result = JSONObject().put("speech", words).put("actionId", action).put("visual", visual)
                    if (quiet) result.put("quiet", true)
                    // Offer only this accepted companion line; listening is a
                    // separate foreground user action, not a new model turn.
                    if (words.isNotBlank() && speaker == "companion" && data.optBoolean("voiceForeground")) {
                        val line = VoiceLine(role, data.optString("session"), UUID.randomUUID().toString(), words)
                        voiceLine = line
                        result.put("voiceReceipt", line.token)
                    }
                    answer(result)
                }
            } catch (_: kotlinx.coroutines.TimeoutCancellationException) { fail("游戏模型回应超时。") }
            catch (e: CancellationException) {
                if (!closed) fail("游戏已退到后台，本轮对话已取消。")
                throw e
            }
            catch (_: Exception) { fail("游戏模型暂时没接通，请检查「游戏 API」。") }
            finally { busy = false }
        }
    }

    fun request(data: JSONObject, respond: Consumer<JSONObject>) {
        val id = data.optInt("id")
        if (id <= 0 || closed) return
        fun answer(body: JSONObject) = respond.accept(body.put("id", id))
        fun error(message: String) = answer(JSONObject().put("error", message))
        val roster = MigratedDomainStores.characters.settings.value
        if (data.optString("type") == "roster") {
            val invite = liveMeetingInvitation()?.takeIf { it.characterId in roster }
            val listed = (listOfNotNull(invite?.let { roster.entries.find { entry -> entry.key == it.characterId } }) +
                roster.entries).distinctBy { it.key }.take(80)
            val result = JSONObject().put("roles", JSONArray(listed.map {
                JSONObject().put("id", it.key).put("name", it.value.displayName)
            }))
            if (invite != null) result.put("meetingInvitation", JSONObject()
                .put("id", invite.id).put("role", invite.characterId).put("location", invite.location.take(100))
                .put("message", invite.message.take(500)).put("site", WanderMeetingSites.siteForSavedCard(invite.location).orEmpty()))
            else if (meetingInviteRole.isNotEmpty()) result.put("meetingInvitationUnavailable", true)
            answer(result)
            return
        }
        val kind = data.optString("type")
        if (kind in setOf("gameModels", "setGameModel")) {
            gameModels(data, ::answer)
            return
        }
        if (kind == "gameChat") {
            gameChat(data, roster[data.optString("role")]?.displayName, ::answer)
            return
        }
        if (kind !in setOf("choose", "remember", "listen", "stopVoice")) return
        val role = data.optString("role")
        val session = data.optString("session")
        if (kind == "listen" || kind == "stopVoice") {
            val line = voiceLine
            if (line == null || line.role != role || line.session != session ||
                line.token != data.optString("voiceReceipt")) {
                error("已不是当前这句角色发言。")
                return
            }
            if (kind == "stopVoice") {
                if (playing?.line === line) cancelVoice(clear = false)
                answer(JSONObject().put("cancelled", true))
            } else if (foreground && role in roster) {
                listen(line, ::answer, if (data.optBoolean("mouthSync")) ::answer else null)
            } else error("游戏不在前台或角色已切换，字幕还在。")
            return
        }
        if (role !in roster) { error("找不到所选角色"); return }
        if (kind == "remember") {
            val proof = receipt
            if (proof == null || proof.role != role || proof.session != session ||
                proof.token != data.optString("receipt") || data.optString("event") != proof.event ||
                proof.event == "south-lights" && !foreground) {
                error("没有这位角色的同游回执")
                return
            }
            val saved = runCatching {
                SharedExperienceTimeline.initialize(appContext)
                val source = "wander-" + proof.event
                val eventId = "$source:" + role
                if (SharedExperienceTimeline.eventsByIds(role, listOf(eventId)).isEmpty()) {
                    SharedExperienceTimeline.record(
                        eventId = eventId, characterId = role, channel = "共同游戏《与你漫游》",
                        speaker = "游戏纪念册", content = if(proof.event=="south-lights") SOUTH_LIGHTS else FIRST_LANTERN,
                        occurredAt = Instant.now(), triggerExtraction = false, sessionId = session,
                        source = source, evidenceKind = EventEvidenceKind.Observation,
                        expectedRevision = 0L,
                    )
                }
                SharedExperienceTimeline.eventsByIds(role, listOf(eventId)).isNotEmpty()
            }.getOrDefault(false)
            if (saved) answer(JSONObject().put("saved", true))
            else error("这次没能保存到角色经历，可以再试一次")
            return
        }
        if (busy) { error("角色正在决定这一步"); return }
        val options = data.optJSONArray("options") ?: run { error("当前没有可用路线"); return }
        if (options.length() !in 1..7) { error("当前路线资料不完整");return }
        val ids = (0 until options.length()).mapNotNull { options.optJSONObject(it)?.optString("id") }
        val handMode = data.optString("interaction")
        val handInvite = handMode == "handhold" || handMode == "handwalk"
        val station = handMode == "station"
        val roam = handMode == "roam"
        val duet = handMode == "riverduet"
        val meal = handMode == "homeMeal"
        val homeListen = handMode == "homeListen"
        val recordTrack = if (homeListen) WanderHomeListen.track(data.optString("track")) else null
        val food = when (data.optString("mealChoice")) { "kelp" -> "昆布饭团"; "salmon" -> "三文鱼饭团"; else -> null }
        val east = handMode == "east"
        val arcade = handMode == "arcade"
        val south = handMode == "southlights"
        val tea = handMode == "tea"
        val teaPhase = data.optString("teaPhase")
        val teaSeat = tea && teaPhase == "seat"
        val teaTaste = tea && teaPhase == "tasting"
        val teaCup = tea && (teaPhase == "cup" || teaTaste)
        val teaNames = linkedMapOf("hojicha" to "焙茶", "matcha" to "抹茶", "blossom" to "花果茶")
        val playerTea = if (teaTaste) teaNames[data.optString("playerTea")] else null
        val teaChoice = when {
            teaCup -> "teacup"
            teaSeat -> "teaseat"
            else -> "teavisit"
        }
        val stationPhase = data.optString("stationPhase")
        val handChoice = if (handMode == "handwalk") "walkhands" else "holdhands"
        val companionLeads = handMode == "handwalk" && data.optString("handLeader") == "companion"
        if (duet) {
            if (!foreground || !data.optBoolean("voiceForeground") || !session.matches(SESSION) ||
                data.optInt("stage") != 2 || data.optInt("chapter", -1) != 4 ||
                options.length() != 2 || ids.toSet() != setOf("wait", "riverduet")) {
                error("这次河畔短舞邀请已不合适"); return
            }
        } else if (homeListen) {
            if (!foreground || !data.optBoolean("voiceForeground") || !session.matches(SESSION) ||
                data.optInt("stage") != 2 || data.optInt("chapter", -1) != 4 || recordTrack == null ||
                options.length() != 2 || !WanderHomeListen.validOptions(ids)) {
                error("这次小屋共听邀请已不合适"); return
            }
        } else if (meal) {
            if (!foreground || !data.optBoolean("voiceForeground") || !session.matches(SESSION) ||
                data.optInt("stage") != 2 || data.optInt("chapter", -1) != 4 || food == null ||
                options.length() != 2 || ids.size != 2 || ids.toSet() != setOf("wait", "homeMeal")) {
                error("这次小屋吃饭邀请已不合适"); return
            }
        } else if (handInvite) {
            val stage = data.optInt("stage", -1)
            val chapter = data.optInt("chapter", -2)
            val validHandStage = if (handMode == "handwalk") stage in 0..2 && chapter in -1..4
                else stage == 2 && chapter == 4
            if (!foreground || !session.matches(SESSION) || !validHandStage || options.length() != 2 || ids.size != 2 || ids.toSet() != setOf(handChoice, "wait")) {
                error("这次牵手邀请已不合适"); return
            }
        } else if (roam) {
            if (!foreground || !data.optBoolean("voiceForeground") || !session.matches(SESSION) ||
                data.optInt("stage", -1) !in 0..2 || ids.size !in 2..5 || ids.size != options.length() ||
                ids.distinct().size != ids.size || !ids.containsAll(listOf("wait", "follow")) ||
                ids.any { it !in ROAM_ACTIONS }) {
                error("这次自由探索邀请已不合适"); return
            }
        } else if (south) {
            if (!foreground || !data.optBoolean("voiceForeground") || !session.matches(SESSION) ||
                data.optInt("stage") != 2 || data.optInt("chapter", -1) != 4 ||
                options.length() != 4 || ids.toSet() != setOf("wait", "south0", "south1", "south2")) {
                error("这次南街接线邀请已不合适"); return
            }
        } else if (arcade) {
            if (!foreground || !data.optBoolean("voiceForeground") || !session.matches(SESSION) ||
                data.optInt("stage") != 2 || data.optInt("chapter", -1) != 4 ||
                options.length() != 4 || ids.toSet() != setOf("wait", "arc0", "arc1", "arc2")) {
                error("这次街机邀请已不合适"); return
            }
        } else if (east) {
            if (!foreground || !data.optBoolean("voiceForeground") || !session.matches(SESSION) ||
                data.optInt("stage") != 2 || data.optInt("chapter", -1) != 4 ||
                options.length() != 2 || ids.toSet() != setOf("wait", "eastread")) {
                error("这次东广场邀请已不合适"); return
            }
        } else if (tea) {
            if (!foreground || !data.optBoolean("voiceForeground") || !session.matches(SESSION) ||
                data.optInt("stage") != 2 || data.optInt("chapter", -1) != 4 ||
                teaPhase !in setOf("visit", "seat", "cup", "tasting") ||
                if (teaTaste) playerTea == null || options.length() != 4 || ids.size != 4 ||
                    ids.toSet() != setOf("wait", "tea_hojicha", "tea_matcha", "tea_blossom")
                else options.length() != 2 || ids.size != 2 || ids.toSet() != setOf("wait", teaChoice)) {
                error("这次茶间邀请已不合适"); return
            }
        } else if (ids.size != options.length() || ids.any { it !in ACTIONS }) { error("当前路线资料不完整");return }
        if (station && (!foreground || !data.optBoolean("voiceForeground") || !session.matches(SESSION) ||
            data.optInt("stage") != 2 || data.optInt("chapter", -1) != 4 ||
            stationPhase !in setOf("inspect", "reunite") || ids.size != 3 ||
            ids.toSet() != setOf("wait", "follow", "street"))) {
            error("这次站内路线已不合适"); return
        }
        val game = if (arcade) data.optJSONObject("arcade") else null
        val icons = listOf("月亮", "银杏", "水波", "星星", "石桥", "风铃")
        fun lights(name: String): List<Int>? {
            val row = game?.optJSONArray(name) ?: return null
            if (row.length() != 3) return null
            return List(3) { row.optInt(it, -1) }.takeIf { it.toSet().size == 3 && it.all { i -> i in 0..5 } }
        }
        val left = if (arcade) lights("left") else null
        val right = if (arcade) lights("right") else null
        val selected = if (game == null || game.isNull("selected")) null else game.optInt("selected", -1)
        if (arcade && (game == null || game.optInt("round") !in 1..3 || left == null || right == null ||
            left.intersect(right.toSet()).size != 1 || selected != null && selected !in 0..2)) {
            error("当前街机灯格已失效"); return
        }
        val power = if (south) data.optJSONObject("south") else null
        val southOrder = listOf(1, 0, 2)
        val southStep = power?.optInt("step", -1) ?: -1
        val southSelected = power?.optInt("selected", -1) ?: -1
        val southMask = power?.optInt("mask", -1) ?: -1
        val circuits = listOf("A 接三号灯", "B 接一号灯", "C 接二号灯")
        if (south && (southStep !in 1..3 || southSelected !in 0..2 ||
            southMask != southOrder.take(southStep - 1).fold(0) { mask, lamp -> mask or (1 shl lamp) })) {
            error("当前接线进度不完整"); return
        }
        val actorOptions = if (duet) JSONArray()
            .put(JSONObject().put("id", "wait").put("label", "这次先不跳"))
            .put(JSONObject().put("id", "riverduet").put("label", "到另一侧，跳一段河畔短舞"))
        else if (homeListen) JSONArray()
            .put(JSONObject().put("id", "wait").put("label", "这次先不听，留在原地"))
            .put(JSONObject().put("id", "homeListen").put("label", "到书桌另一侧，一起听《$recordTrack》"))
        else if (meal) JSONArray()
            .put(JSONObject().put("id", "wait").put("label", "这次先不吃，把那半份留在桌上"))
            .put(JSONObject().put("id", "homeMeal").put("label", "去河畔小屋餐碟旁，吃我那半份饭团"))
        else if (roam) JSONArray().apply {
            for (i in ids.indices) {
                val id = ids[i]
                val label = when (id) {
                    "wait" -> "留在原地歇一会儿"
                    "follow" -> "跟上玩家，一起走"
                    else -> options.getJSONObject(i).optString("label").trim().take(32)
                }
                if (label.isEmpty()) { error("当前没有地点资料"); return }
                put(JSONObject().put("id", id).put("label", label))
            }
        } else if (south) JSONArray().apply {
            put(JSONObject().put("id", "wait").put("label", "这次先不接"))
            circuits.forEachIndexed { i, out -> put(JSONObject().put("id", "south$i").put("label", out)) }
        } else if (arcade) JSONArray().apply {
            put(JSONObject().put("id", "wait").put("label", "这次先不按"))
            right!!.forEachIndexed { i, n -> put(JSONObject().put("id", "arc$i").put("label", icons[n])) }
        }
        else if (station) JSONArray()
            .put(JSONObject().put("id", "wait").put("label", "先在这里等一会儿"))
            .put(JSONObject().put("id", "follow").put("label", "先跟着玩家走"))
            .put(JSONObject().put("id", "street").put("label",
                if (stationPhase == "inspect") "去闸机旁的导视下看路牌" else "去西口外的同伴位，会合"))
        else if (east) JSONArray()
            .put(JSONObject().put("id", "wait").put("label", "这次先不去"))
            .put(JSONObject().put("id", "eastread").put("label", "走到东广场的第二块街牌前"))
        else if (teaTaste) JSONArray().apply {
            put(JSONObject().put("id", "wait").put("label", "这次先不喝"))
            teaNames.forEach { (id, label) -> put(JSONObject().put("id", "tea_$id").put("label", "我喝$label")) }
        }
        else if (tea) JSONArray()
            .put(JSONObject().put("id", "wait").put("label", when { teaCup -> "这次先不喝"; teaSeat -> "先不坐"; else -> "先留在现在的位置" }))
            .put(JSONObject().put("id", teaChoice).put("label",
                when { teaCup -> "一起端杯喝一口茶"; teaSeat -> "在茶桌另一边坐一会儿"; else -> "走进茶间，到茶桌另一侧" }))
        else options
        fun scenePosition(key: String): JSONObject? {
            val p = data.optJSONObject(key) ?: return null
            val node = p.optString("node")
            val x = p.optDouble("x")
            val z = p.optDouble("z")
            if (!node.matches(TEA_NODE) || x !in -500.0..500.0 || z !in -500.0..500.0) return null
            if (duet) {
                val y = p.optDouble("y")
                if (!y.isFinite() || kotlin.math.abs(y - .05) >= .08) return null
                if (key == "player" && (node != "river_jog_you_finish" ||
                    kotlin.math.hypot(x + 45.76, z - 29.2) >= .032)) return null
                if (key == "companion" && kotlin.math.hypot(x + 44.14, z - 29.2) > 8.0) return null
            }
            if (meal) {
                if (key == "player" && (node != "home_meal_you" || kotlin.math.hypot(x+42.05,z-11.75)>.36)) return null
                if (key == "companion" && kotlin.math.hypot(x+39.95,z-11.75)>34.4) return null
            }
            if (arcade) {
                val player = key == "player"
                val name = if (player) "arcade_left_pad" else "arcade_right_pad"
                val cx = if (player) 176.72 else 176.75
                val cz = if (player) 44.04 else 46.13
                if (node != name || kotlin.math.hypot(x-cx, z-cz) > .60) return null
            }
            if (south) {
                val player = key == "player"
                val name = if (player) "south_view_a" else "south_view_b"
                val cx = if (player) 145.09 else 143.48
                if (node != name || kotlin.math.hypot(x-cx, z-65.08) > .36) return null
            }
            if (east) {
                if (key == "player" && (x !in 148.0..181.0 || z !in 18.0..52.0)) return null
                if (key == "companion" && (x !in 117.0..187.0 || z !in 8.0..59.0)) return null
            }
            if (teaCup) {
                val player = key == "player"
                val seat = if (player) "tea_player_pad_ready" else "tea_companion_pad_ready"
                val seatX = if (player) -45.27 else -43.31
                val seatZ = if (player) -1.44 else -1.45
                if (node != seat || kotlin.math.abs(x-seatX) > 0.06 || kotlin.math.abs(z-seatZ) > 0.06) return null
            }
            return JSONObject().put("node", node).put("x", x).put("z", z).apply {
                if (homeListen) {
                    val y = p.optDouble("y")
                    if (!WanderHomeListen.inStudy(x, y, z)) return null
                    put("y", y)
                }
            }
        }
        val exactScene = tea || east || arcade || south || roam || meal || homeListen || duet
        val scenePlayer = if (exactScene) scenePosition("player") else null
        val scenePartner = if (exactScene) scenePosition("companion") else null
        if (exactScene && (scenePlayer == null || scenePartner == null)) {
            error(when { duet -> "当前河畔短舞位置资料不完整"; homeListen -> "当前小屋共听位置资料不完整"; meal -> "当前小屋餐位资料不完整"; roam -> "当前街区位置资料不完整"; south -> "两人尚未在各自接线位站好"; arcade -> "两人尚未在各自街机前站好"; east -> "这次东广场位置资料不完整"; else -> "这次茶间位置资料不完整" }); return
        }
        if (homeListen && !WanderHomeListen.atDesk(
                scenePlayer!!.getDouble("x"), scenePlayer.getDouble("z"),
                scenePartner!!.getDouble("x"), scenePartner.getDouble("z"))) {
            error("这次小屋共听的位置已变"); return
        }
        val facts = JSONObject().put("任务阶段",data.optInt("stage").coerceIn(0,2))
            .put("纪念册章节",data.optInt("chapter",-1).coerceIn(-1,4))
            .put("玩家位置", if (exactScene) scenePlayer else data.optJSONObject("player"))
            .put("本人位置", if (exactScene) scenePartner else data.optJSONObject("companion"))
            .put("可选动作", actorOptions)
        val duetInstruction = if (duet) {
            facts.put("现场", "玩家已站在河畔的短舞站位，问你想不想一起跳八拍。对面为你的站位。")
            "这是一次邀请，可以先不跳。答应也要等真正到位并执行，不能说已经跳过。"
        } else ""
        val listenInstruction = if (homeListen) {
            facts.put("现场", "玩家站在河畔小屋书桌旁，借来的唱机和《$recordTrack》已经摆好；玩家此刻问你是否一起听。")
            "你可以选 wait 或 homeListen；如果愿意，游戏会先处理到桌边，尚未播放，不要说已经听过。"
        } else ""
        val mealInstruction = if (meal) {
            facts.put("现场", "玩家在河畔小屋实际买回并分好了$food，玩家已经站在自己的餐碟旁。留给你的那半份还在木桌另一边。")
            "玩家明确问你要不要吃自己的那半份；由你自己决定，只选 wait 或 homeMeal。游戏会处理真正到桌边和取食的动作，不要提前说已经吃过。"
        } else ""
        if (handInvite) facts.put("现场", if (companionLeads)
            "玩家本人请你牵着玩家的手，由你领着沿眼前可走的平路走一小段。没有经过同意不会开始，玩家可随时松手。"
        else if (handMode == "handwalk")
            "玩家本人邀请你牵着手沿平路慢走一小段，由玩家带路。没有经过同意不会开始，走开或松手会停下。"
        else "玩家本人在灯下向你邀请原地牵手，可以答应，也可以暂不牵手。")
        if (station) facts.put("现场", if (stationPhase == "inspect")
            "在真实站厅里，玩家问你要不要去看闸机旁的另一块导视。也可以等或跟随；实际到达后才可读牌。"
        else "两处导视已经看过，玩家问你要不要去西口外会合。也可以等或跟随；实际到达另一个站位才算会合。")
        if (tea) facts.put("现场", when {
            teaTaste -> "你们已经坐在西边茶间同一桌。玩家给自己选了$playerTea；另一杯由你决定。选当下真正想喝的茶，也可以先不喝。等实际喝完才算一起喝过。"
            teaCup -> "在游戏里的西边茶间，你们已经各自坐在茶桌两侧。玩家问你要不要也端起茶杯喝一口。可以不喝；愿意则等游戏执行，才算一起喝过。"
            teaSeat -> "两个人已经各自在西边茶间停好。玩家问你想不想在茶桌旁坐一会儿。可以不坐；同意后也要各自走到坐垫旁，真实坐下才算完成。"
            else -> "玩家已在西边茶间相框旁停好，问你要不要进来。你可以留在现在的位置，也可以亲自走进茶间，到茶桌另一侧。"
        })
        val arcadeInstruction = if (arcade) {
            facts.put("现场", "你和玩家站在两台真实街机前。两台本轮各显示三枚图案，找相同图案；你操作右台，也可先不按。不要声称已经按下或赢了。")
            facts.put("本轮", game!!.optInt("round"))
            val playerRow = requireNotNull(left)
            facts.put("玩家左台图案", JSONArray(playerRow.map { icons[it] }))
            facts.put("你的右台图案", JSONArray(right!!.map { icons[it] }))
            if (selected != null) facts.put("玩家已经按的图案", icons[playerRow[selected]])
            "这是现有游戏的一次选择，只从 wait、arc0、arc1、arc2 里选，等待游戏实际执行。"
        } else ""
        val southInstruction = if (south) {
            facts.put("现场", "你和玩家站在南街的真实灯墙前。玩家操作选灯台，你操作接线台。配电牌的灯序写着二号、一号、三号。可以不接，或按实际接线选择。")
            facts.put("当前该亮的灯", southOrder[southStep - 1] + 1)
            facts.put("玩家已选的灯", southSelected + 1)
            facts.put("接线牌", JSONArray(circuits))
            "只从 wait、south0、south1、south2 选一个，别说还未执行的接线已经发生。"
        } else ""
        val eastInstruction = if (east) {
            facts.put("现场", "玩家在真实的东广场问你要不要去看另一块街牌。你可以拒绝；到达后再读，别提前说出牌上的记号。")
            "这是可拒绝的东广场邀请，只能选择 wait 或 eastread。"
        } else ""
        val teaInstruction = when {
            teaTaste -> "玩家只选了自己的茶。根据你本人此刻的口味和心情，从当前可选动作里选你的茶或拒绝。用将要做的口吻，不要假称已经端杯或喝过。"
            tea -> "这是玩家明确问的一次茶间邀请。只选 wait 或 $teaChoice，允许拒绝。不要假称已经到达、坐下、喝过茶或挂好相片。"
            else -> ""
        }
        val roamInstruction = if (roam) {
            facts.put("现场", "玩家邀请你自由逛一段。地点都来自当前地图可走的路线，里程是从你所在处算起的步行距离。")
            "由你自己决定去给出的地标、跟玩家走，或原地休息。只选择一个可用动作，等游戏真的执行以后才算走到。"
        } else ""
        val stationInstruction = if (station)
            "这是玩家在站里当面问的一次选择。只选给出的 wait、follow、street，不要假称已读到路牌或已会合。"
        else ""
        val handInstruction = if (handInvite)
            "这是一次可拒绝的牵手邀请。请根据你自己的意愿在 $handChoice 与 wait 中选择。用将要做的口吻，只有游戏确认手部接触、确实执行后才算成功。"
        else ""
        busy = true
        cancelVoice(clear = true)
        val epoch = voiceEpoch
        generation = scope.launch {
            try {
                val storyGuide = if (roam || meal || homeListen || duet) "" else
                    "阶段0要分开点亮两灯，阶段1要会合，阶段2可探索；纪念册章节2要在街尾分别站好拼合夹页，章节3在鸟居分开站好把夹页写入。"
                val reply = withTimeout(20_000) {
                    LuluAiServices.gateway.generate(
                        characterId=role, facts=facts.toString(),
                        instruction="你和玩家正在《与你漫游》的真实街区。根据现场，从可选动作里选一个 actionId。${storyGuide}不要说尚未执行的动作已经完成。$roamInstruction$handInstruction$stationInstruction$teaInstruction$eastInstruction$arcadeInstruction$southInstruction$mealInstruction$listenInstruction$duetInstruction 只返回 JSON：{\"actionId\":\"合法id\",\"speech\":\"你自然会说的话，或空字符串\"}。",
                        source="游戏 · 与你漫游",title="与你漫游·选择下一步",usage=ModelUsage.Game,
                        connectionOverride=modelChoice()?.let(LuluAiServices.connectionStore::resolveConnection),
                        contextMode=CompanionContextMode.Full,maxTokens=300,
                    ).getOrThrow()
                }
                val choice=GameActorChoiceCodec.parse(reply.text)
                if(choice==null || choice.actionId !in ids) error("角色没有选当前可用的动作")
                else if(role !in MigratedDomainStores.characters.settings.value) error("这位角色已不在通讯录里")
                else if(duet && (!foreground || voiceEpoch != epoch)) error("这次河畔短舞邀请已取消")
                else if(homeListen && (!foreground || voiceEpoch != epoch)) error("这次小屋共听邀请已取消")
                else if(meal && (!foreground || voiceEpoch != epoch)) error("这次小屋吃饭邀请已取消")
                else if(roam && (!foreground || voiceEpoch != epoch)) error("这次自由探索已取消")
                else if(station && (!foreground || voiceEpoch != epoch)) error("这次站内选择已取消")
                else if(south && (!foreground || voiceEpoch != epoch)) error("这次南街接线已取消")
                else if(arcade && (!foreground || voiceEpoch != epoch)) error("这次街机选择已取消")
                else if(east && (!foreground || voiceEpoch != epoch)) error("这次东广场选择已取消")
                else if(tea && (!foreground || voiceEpoch != epoch)) error("这次茶间选择已取消")
                else if(handInvite && (!foreground || voiceEpoch != epoch)) error("这次牵手邀请已经取消")
                else {
                    val words = choice.speech.trim().take(130)
                    val result = JSONObject().put("actionId",choice.actionId).put("speech",words)
                    if (foreground && voiceEpoch == epoch && session.matches(SESSION) && words.isNotBlank()) {
                        val line = VoiceLine(role, session, UUID.randomUUID().toString(), words)
                        voiceLine = line
                        result.put("voiceReceipt", line.token)
                    }
                    if (choice.actionId == "gate" && data.optInt("stage") == 2 &&
                        data.optInt("chapter", -1) == 3 && session.matches(SESSION)) {
                        receipt = Receipt(UUID.randomUUID().toString(), role, session)
                        result.put("receipt", receipt?.token)
                    } else if (south && southStep == 3 && southSelected == 2 && choice.actionId == "south0") {
                        receipt = Receipt(UUID.randomUUID().toString(), role, session, "south-lights")
                        result.put("receipt", receipt?.token)
                    }
                    answer(result)
                }
            } catch(e: kotlinx.coroutines.TimeoutCancellationException) { error("角色这次没有及时回应，未执行动作") }
            catch(e: CancellationException) {
                if (!closed) error("游戏已退到后台，本轮动作未执行")
                throw e
            }
            catch(_: Exception) { error("游戏模型未能回应，请检查应用的游戏模型设置") }
            finally { busy=false }
        }
    }

    fun close() {
        if (closed) return
        closed = true
        cancelVoice(clear = true)
        engine?.shutdown()
        engine = null
        scope.cancel()
    }

    private companion object {
        const val SOUTH_LIGHTS = "在《与你漫游》的南街灯町，角色站在接线台，亲自和玩家一道接通三盏路灯。游戏纪念册已保存这段共同经历。"
        const val FIRST_LANTERN = "在《与你漫游》中，角色按自己选定的路线抵达鸟居人行道，与玩家一起把「第一盏为你留的灯」写进纪念册。"
        val SESSION = Regex("[0-9]{10,16}-[a-z0-9]{1,8}")
        val TEA_NODE = Regex("[A-Za-z0-9_-]{1,96}")
        val VISUAL_LABELS = mapOf("wave" to "挥手招呼", "smile" to "轻轻微笑、抬眼", "sad" to "眉头微蹙、低下头", "nod" to "点头示意", "curious" to "扬眉、略偏头", "surprise" to "吃惊：抬眉、微张嘴、手臂一抬", "coverLaugh" to "笑着抬手掩嘴", "happy" to "开心地笑，肩臂轻起伏", "shy" to "收手到胸前、垂眼浅笑", "shrug" to "侧头、摊开手", "cheer" to "笑着举起双手庆祝", "blowKiss" to "指尖靠近自己的嘴唇，再朝对面送出飞吻", "closeKiss" to "明确接受玩家此次亲吻邀请，由游戏判断能否靠近并播放动作")
        val WANDER_RESIDENTS=setOf("xiaohua","xiaoyan","ximen","yeyan")
        val ROAM_ACTIONS=setOf("wait","follow","roam0","roam1","roam2")
        val ACTIONS=setOf("wait","follow","west","east","gate","street","end")
    }
}

