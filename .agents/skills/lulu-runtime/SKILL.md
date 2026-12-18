---
name: lulu-runtime
description: 修改私聊、主动感知、事件调度和工具回执续接时使用
---

# 修改私聊、主动感知、事件调度和工具回执续接时使用

- **入口**（相对 `app/src/main/java/com/jiacimu/lulu/`） `data/ProactivePerceptionScheduler.kt` 负责唤醒，`data/ProactivePerceptionRuntime.kt` 的 `ResultContinuation` 接收结果，`data/ReceiptLoop.kt` 在本次执行期间续接，`data/ToolRouter.kt` 判断执行结果。
- **契约** 先读 [LOGIC_CONTRACTS.md](../../../LOGIC_CONTRACTS.md)。L-02、L-07、L-09、L-10。本人决定动作与时间，程序保留真实回执。
- **易错点** 区分已请求、执行成功、业务送达和目标完成。历史回执不能当成新执行。进程内的去重集合无法保障重启后的幂等。
- **改法** 从 `runReceiptLoop` 查到 `inlineToolResultAllowed` 和持久唤醒。核对角色、事件 ID、修订号与输入版本。新消息、通话和待处理群聊优先。中断后保留未消费证据，不重复外发。
- **验收** 同一修订不回放，新修订可以继续。模拟插入新消息、失败与进程重启，核对持久回执、恢复次数及本人已选时间。

在仓库根目录按[验证环境](../../../VERIFICATION.md)执行相关测试。

```bash
gradle :app:testPhoneUnitTest \
  --tests 'com.jiacimu.lulu.data.ReceiptLoopTest' \
  --tests 'com.jiacimu.lulu.data.ToolExecutionStatusTest' \
  --tests 'com.jiacimu.lulu.data.PerceptionWakePlanStoreTest'
```
