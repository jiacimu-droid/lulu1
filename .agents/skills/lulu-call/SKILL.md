---
name: lulu-call
description: 修改电话、视频、语音活动检测、音频或 Live2D 时使用
---

# 修改电话、视频、语音活动检测、音频或 Live2D 时使用

- **入口**（相对 `app/src/main/java/com/jiacimu/lulu/`） `LuluVoiceCallSession.kt`、`CallAudioInput.kt`、`PhoneMicSegmentPolicy.kt`、`CallAudioPlaybackClock.kt`、`Live2DConversationPerformance.kt`、`CallResponsibilityContext.kt`。
- **契约** 先读 [LOGIC_CONTRACTS.md](../../../LOGIC_CONTRACTS.md)。L-02～L-10。来电、接听、播出与本人目标是否达成分别核验。
- **易错点** 区分录音、识别、模型选择、合成与播放。回声和静音不能充当用户回应。电话叫醒须真实来电，未确认醒来不偷换为哄睡。
- **改法** 以同一通话和轮次追踪 VAD 分段、打断、播放时钟、口型与字幕。中断后丢弃过期回调，释放音频焦点与麦克风，播放失败回传真实状态。复用本人经历与责任。
- **验收** 真机覆盖接听、未接、打断、静音、蓝牙切换、断网与挂断。视频表情、口型、配音、字幕、停顿和回正同步，跨午夜责任仍可复查。

在仓库根目录按[验证环境](../../../VERIFICATION.md)执行相关测试。

```bash
gradle :app:testPhoneUnitTest \
  --tests 'com.jiacimu.lulu.PhoneMicSegmentPolicyTest' \
  --tests 'com.jiacimu.lulu.CallAudioRecoveryPolicyTest' \
  --tests 'com.jiacimu.lulu.Live2DConversationPerformanceTest' \
  --tests 'com.jiacimu.lulu.CallResponsibilityContextTest'
```
