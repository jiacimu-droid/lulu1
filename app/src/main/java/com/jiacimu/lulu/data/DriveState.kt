package com.jiacimu.lulu.data

import kotlin.math.min

/**
* Motive upgrade, phase 1: numeric drive readings only.
*
* This is a reading layer beside the existing text motives book, not a
* second book of motives. It answers "how strongly is this kind of wanting
* felt right now", while motives still answer "what exactly is wanted".
* Nothing here sends a message, creates a motive, changes a schedule, or
* overrides a model decision. Phase 1 only delivers the snapshot alongside
* the existing soft life-rhythm text; behaviour is unchanged.
*
* Every input must come from a real timeline event, a real task state, or
* a real stored count. No drive is invented from a guess. All times are
* Shanghai time, per the user's standing choice.
*/
internal enum class DriveKind(val label: String) {
AFFILIATION("亲近"),
PEER_AFFILIATION("伙伴交往"),
CURIOSITY("探索好奇"),
USER_CURIOSITY("了解用户"),
CARE("关照"),
PLAY("玩心"),
GROWTH("成长"),
REST("休息"),
AUTONOMY("自主"),
CREATION("创造"),
GIVING("赠予"),
COLLECTION("收藏"),
ACHIEVEMENT("成就"),
EXPRESSION("表达分享"),
FOOD("食欲"),
DRINK("饮水欲"),
}

/** Inputs to the pure drive computation. Gaps are hours since the last real event. */
internal data class DriveInput(
/** Hours since the most recent verified direct exchange with the user. */
val socialGapHours: Long = 0,
/** Independent peer/group contact gap, not a substitute for direct contact. */
val peerSocialGapHours: Long? = null,
/** Hours since the most recent exploration: reading, world action,
 * reality window, or any real tool use (web search, image search,
 * Xiaohongshu reading, and so on). Tools count as exploration. */
val explorationGapHours: Long = 0,
/** What that most recent exploration was, e.g. "上网查" or "看书". */
val explorationLabel: String = "探索",
/** Hours since the character last learned something new about the user:
 * a user message, or a user moment. Curiosity about the user counts as
 * curiosity too, not only books and going out. */
val userInfoGapHours: Long = 0,
/** Hours since the most recent solo game. */
val gameGapHours: Long = 0,
/** Active self-authored learning goals; absence is not proof of no interest. */
val learningGoals: Int = 0,
/** Current own knowledge gaps with valid sources. */
val openQuestions: Int = 0,
/** Still-open concerns + waiting-feedback motives + unclosed tasks. */
val openItems: Int = 0,
/** Active personal motives, not the number of unspoken thoughts. */
val personalGoals: Int = 0,
/** False means no valid source in the recent window, not that the activity never happened. */
val directContactKnown: Boolean = true,
val explorationKnown: Boolean = true,
val userInfoKnown: Boolean = true,
val gameKnown: Boolean = true,
/** Real interactions (private chat / call) in the last hour. */
val recentInteractions: Int = 0,
/** Current hour in Shanghai time, 0..23. */
val shanghaiHour: Int = 12,
val authoredDrives: List<DriveReading> = emptyList(),
/** Legacy bodily fields kept optional for call-site compatibility. */
val energy: Double? = null,
val sleepPressure: Double? = null,
/** Human appetite, thirst and sharing desires (0..100). */
val foodWant: Double? = null,
val drinkWant: Double? = null,
val sharingUrge: Double? = null,
)

internal data class DriveReading(
val kind: DriveKind,
/** 0.0 = fully satisfied, 1.0 = saturated. Always clamped to [0, 1]. */
val value: Double,
/** Human basis for the number, e.g. "上次社交约30小时前". */
val basis: String,
)

internal object DriveState {
/** Conservative reference line: above this a drive is called "strong".
* It is a reading label for the model, not an auto-send switch. */
const val STRONG_THRESHOLD = 0.75

private fun gapValue(gapHours: Long, saturationHours: Long): Double =
(gapHours.toDouble() / saturationHours.toDouble()).coerceIn(0.0, 1.0)

private fun countValue(count: Int, saturationCount: Int): Double =
(count.toDouble() / saturationCount.toDouble()).coerceIn(0.0, 1.0)

private fun restValue(input: DriveInput): Double =
listOfNotNull(input.sleepPressure?.let { it / 100.0 },
    input.energy?.let { (100.0 - it) / 100.0 }).maxOrNull()?.coerceIn(0.0, 1.0) ?: 0.0

fun snapshot(input: DriveInput): List<DriveReading> = listOfNotNull(
DriveReading(
DriveKind.AFFILIATION,
gapValue(input.socialGapHours, 48),
if (input.directContactKnown) "距上次和主人直接交流约${input.socialGapHours}小时" else "近期未见直接交流",
),
DriveReading(
DriveKind.PEER_AFFILIATION,
gapValue(input.peerSocialGapHours ?: 24L, 72),
input.peerSocialGapHours?.let { "距上次群聊或同伴交往约${it}小时" } ?: "近期未见伙伴社交",
),
input.foodWant?.let {
DriveReading(DriveKind.FOOD, (it / 100.0).coerceIn(0.0, 1.0), "当前食欲约${it.toInt()}/100")
},
input.drinkWant?.let {
DriveReading(DriveKind.DRINK, (it / 100.0).coerceIn(0.0, 1.0), "当前饮水欲约${it.toInt()}/100")
},
DriveReading(
DriveKind.CURIOSITY,
maxOf(gapValue(input.explorationGapHours, 48), countValue(input.openQuestions, 4)),
if (input.explorationKnown) "距上次探索约${input.explorationGapHours}小时（${input.explorationLabel}）；待解好奇${input.openQuestions}项" else "近期未探索；待解好奇${input.openQuestions}项",
),
DriveReading(
DriveKind.PLAY,
gapValue(input.gameGapHours, 48),
if (input.gameKnown) "距上次玩乐/游戏约${input.gameGapHours}小时" else "近期未见玩乐记录",
),
input.sharingUrge?.let {
DriveReading(DriveKind.EXPRESSION, (it / 100.0).coerceIn(0.0, 1.0), "未分享真实经历冲动约${it.toInt()}/100")
},
DriveReading(
DriveKind.CARE,
countValue(input.openItems, 5),
"当前挂心/动机链与未完事项共${input.openItems}件",
),
)

fun strongest(readings: List<DriveReading>): DriveReading? =
readings.maxByOrNull { it.value}

/** Short rendering for the prompt. Readings only; no instruction to act. */
fun render(readings: List<DriveReading>): String {
if (readings.isEmpty()) return ""
return readings.joinToString("\n", prefix = "【角色当前欲求｜人类自然欲望底色，按人设与当下决定】\n") { reading ->
    "- ${reading.kind.label}（${(reading.value * 100).toInt()}/100）：${reading.basis}"
}
}
}
