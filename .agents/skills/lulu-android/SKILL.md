---
name: lulu-android
description: 修改 Android 生命周期、后台调度、权限与省电策略时使用
---

# 修改 Android 生命周期、后台调度、权限与省电策略时使用

- **入口**（相对 `app/src/main/java/com/jiacimu/lulu/`） `LuluCrashApplication.kt`、`data/ProactivePerceptionScheduler.kt`、`data/BackgroundCompanionService.kt`、`data/PerceptionWakePlanStore.kt`、`system/CommitmentAlarmService.kt`，另核 `app/src/main/AndroidManifest.xml`。
- **契约** 先读 [LOGIC_CONTRACTS.md](../../../LOGIC_CONTRACTS.md)。L-01、L-02、L-05、L-09、L-10。技术恢复与实际感知分开，撤权立即尊重。
- **易错点** 后台限制、锁屏、网络中断或 Worker 被取消时，不能凭调度成功宣称业务完成。服务停止和权限过期不能自动取消责任或续授权。
- **改法** 沿 Manifest、Receiver、Worker、持久计划和执行凭证反查。复用同一计划与去重键，区分真实事件和普通默认时钟，失败后只恢复未确认部分。查唤醒锁及资源释放路径。
- **验收** 在前后台切换、锁屏、重启、权限撤回及网络恢复路径核对真实运行次数、下次时刻、权限和资源释放。注明设备与系统版本。

在仓库根目录按[验证环境](../../../VERIFICATION.md)执行相关测试。

```bash
gradle :app:testPhoneUnitTest \
  --tests 'com.jiacimu.lulu.data.BackgroundPerceptionRecoveryTest' \
  --tests 'com.jiacimu.lulu.data.ProactivePerceptionRecoveryPolicyTest' \
  --tests 'com.jiacimu.lulu.data.PerceptionWakePlanStoreTest'
```
