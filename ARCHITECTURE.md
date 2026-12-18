# Lulu1 源码导航

当前 [Gradle 设置](settings.gradle.kts)只包含 `:app`。下表按职责定位现有代码。文件名相对 [com/jiacimu/lulu](app/src/main/java/com/jiacimu/lulu/)，按任务阅读[专项指南](AGENTS.md#按需读取专项方法)。优先核对当前分支，生成索引只帮助搜索。

## 一次角色行动从哪里查

| 要查的事实 | 代码入口 | 核查重点 |
|---|---|---|
| 新消息、本人计划、独立事件如何到达 | `data/OnlineChatBatchStore.kt`、`data/PerceptionWakePlanStore.kt`、`data/ProactivePerceptionScheduler.kt` | 角色、输入版本、独立事件来源、下次已选时刻 |
| 谁在决定 | `data/ProactivePerceptionRuntime.kt`、`data/CharacterRuntime.kt`、`ai/ToolDecision.kt` | 本人可选零到多个动作。Decision 推荐记忆、现场和工具，不能替代本人或权限层 |
| 模型实际收到了什么 | `data/UnifiedMemoryOrchestrator.kt`、`data/PromptRuleAssemblyPolicy.kt`、`ai/CompanionModelGateway.kt`、`ai/PromptInputAudit.kt` | 本人人设与关系、来源和可见性、静态规则 ID、最终请求分段。估算和提供商用量分开 |
| 操作是否真的执行 | `data/ToolRouter.kt`、`system/LuluDeviceToolBridge.kt`、`system/LuluBackgroundPhoneSession.kt`、`system/LuluAccessibilityService.kt` | 授权、请求 ID、独立屏、实际执行和目标回执。`ToolExecutionStatus.completed` 约束依赖上一步成功的动作 |
| 收到结果之后 | `data/ProactivePerceptionRuntime.kt` 的 `ResultContinuation`、`data/ReceiptLoop.kt`、调度器的 `inlineToolResultAllowed` | 合格结果可在同一次角色执行中继续，遇新消息、通话、待处理群聊等让出。追查未消费事件与持久唤醒 |
| 如何验证长期结果 | `data/CommitmentTaskStore.kt`、`data/CommitmentTaskApplier.kt`、`data/CommitmentOutcomeVerification.kt`、`data/SharedExperienceTimeline.kt` | 区分真实目标、当次动作、授权和每日轮次，核对来源、执行事实和结果证据 |

同一轮的 `runReceiptLoop` 使用回执 ID 和修订号去重。进程重启后要另外核对持久化请求、历史回执及恢复路径，尤其是可能已经送达的外发操作。要查电话从 `LuluVoiceCallSession.kt` 进入，核对同一角色、实际播放和责任复查。角色私密内容按归属隔离，世界事件只有在场且真实观察才构成亲历。

## 查找调用方

在仓库根目录按符号搜索源码与回归，再从[看板 §二](docs/architecture/LULU_EXPERIENCE_ROADMAP.md#二跨窗口接力看板仅列未完成项)确认剩余工作。

```bash
rg -n 'runReceiptLoop|inlineToolResultAllowed|recoveredReceipt' app/src/{main,test}
rg -n 'retainsUnverifiedResponsibility|resultWindowEnd|chooseOrdinaryPerceptionDue' app/src/{main,test}
rg -n 'PromptInputAudit.inspect|PromptRuleAssemblyPolicy.assemble|contiguousStablePrefix' app/src/{main,test}
```
