package com.jiacimu.lulu

/** Deliberately anchored at utterance start; a casual mention does not activate the assistant. */
internal object VoiceWakePolicy {
    fun normalize(value: String): String = value.filter { it.isLetterOrDigit() }.lowercase()

    fun matches(phrase: String, transcript: String): Boolean {
        val key = normalize(phrase)
        val spoken = normalize(transcript)
        return key.length in 2..16 && spoken.startsWith(key)
    }

    fun isCallBusy(phase: CallPhase): Boolean =
        phase == CallPhase.Dialing || phase == CallPhase.Connected || phase == CallPhase.Ready

    fun validAge(created: Long, now: Long): Boolean = now >= created && now - created <= 60_000L
}
