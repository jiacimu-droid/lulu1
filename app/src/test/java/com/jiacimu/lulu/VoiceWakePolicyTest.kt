package com.jiacimu.lulu

import org.junit.Assert.*
import org.junit.Test

class VoiceWakePolicyTest {
    @Test fun onlyAddressedPrefixCanWake() {
        assertTrue(VoiceWakePolicy.matches("小江", "小江，今天陪我一下"))
        assertTrue(VoiceWakePolicy.matches("小江", "小江！"))
        assertFalse(VoiceWakePolicy.matches("小江", "我跟小江聊过"))
        assertFalse(VoiceWakePolicy.matches("小", "小朋友"))
        assertFalse(VoiceWakePolicy.matches("小江", ""))
    }

    @Test fun expiryAndMicrophoneOwnership() {
        assertTrue(VoiceWakePolicy.validAge(1000, 2000))
        assertFalse(VoiceWakePolicy.validAge(1000, 62000))
        assertFalse(VoiceWakePolicy.validAge(1000, 999))
        assertTrue(VoiceWakePolicy.isCallBusy(CallPhase.Connected))
        assertTrue(VoiceWakePolicy.isCallBusy(CallPhase.Dialing))
        assertFalse(VoiceWakePolicy.isCallBusy(CallPhase.Ended))
    }
}
