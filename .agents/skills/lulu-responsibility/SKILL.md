---
name: lulu-responsibility
description: 修改叫醒、督睡、督学、日常责任及跨日复查时使用
---

# 修改叫醒、督睡、督学、日常责任及跨日复查时使用

- **入口**（相对 `app/src/main/java/com/jiacimu/lulu/`） `data/CommitmentTask.kt`、`data/CommitmentTaskStore.kt`、`data/CommitmentTaskApplier.kt`、`data/CommitmentDecisionProtocol.kt`、`data/CommitmentExecutor.kt`、`data/CommitmentOutcomeVerification.kt`。
- **契约** 先读 [LOGIC_CONTRACTS.md](../../../LOGIC_CONTRACTS.md)。L-01～L-05、L-07、L-10。全部已接受责任适用，包括旧分类、无时间与每日旧轮次。
- **易错点** 分别核对投递时限、授权时段、展示窗口和责任状态。用户沉默、未接、熄屏、提醒成功或学习计时结束均不能证明生活目标达成。一次纯投递也不能擅自升级为监督。
- **改法** 跟踪原角色、taskId、原定时刻、证据和本人选定的复查时间。区分 complete、cancel 与 skip_occurrence，核实取消主体和理由、关联计划与下一轮。电话叫醒首次必须真实来电。
- **验收** 跨午夜、重启、撤权、漏投后旧责任仍可复议，技术重试不盲拨。新旧轮次隔离。本人复查选择不被默认值覆盖，取消与完成历史可分辨。

在仓库根目录按[验证环境](../../../VERIFICATION.md)执行相关测试。

```bash
gradle :app:testPhoneUnitTest \
  --tests 'com.jiacimu.lulu.data.CommitmentCallRetryPolicyTest' \
  --tests 'com.jiacimu.lulu.data.DailyCommitmentRecurrenceTest' \
  --tests 'com.jiacimu.lulu.data.CommitmentOutcomeVerificationTest' \
  --tests 'com.jiacimu.lulu.data.WakeGoalVerificationTest'
```
