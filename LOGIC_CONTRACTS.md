# 核心逻辑契约表（LOGIC_CONTRACTS）

本表记录用户明确确认、不得由开发代理自行改变的产品语义。2026-12-09 用户明确授权：L-01、L-02 从叫醒专项扩展为所有责任；L-03 保留叫醒专项执行规则；新增 L-04、L-05。它不是功能待办或运行日志。编号永久稳定；未确认的设计不得自行升级为锁定契约。模块路径相对于仓库根目录。

| 编号 | 模块路径 | 必须保留的逻辑 | 原因/背景 |
|---|---|---|---|
| L-01 | `app/src/main/java/com/jiacimu/lulu/data/CommitmentTask.kt`；`app/src/main/java/com/jiacimu/lulu/data/CommitmentTaskStore.kt`；`app/src/main/java/com/jiacimu/lulu/data/CommitmentCallRetryPolicy.kt`；`app/src/main/java/com/jiacimu/lulu/data/CommitmentExecutor.kt`；`app/src/main/java/com/jiacimu/lulu/data/CommitmentDecisionProtocol.kt` | **所有已接受的责任统一适用，无例外**：哄睡/督睡、叫醒/起床、监督学习、饮食/休息、其他任意一次性、每日、长期或无固定时刻的责任。以实际完成或明确取消为终点，不自动过期，不设置履约总时长、复查次数、尝试次数或跨日上限，不以日程滚动、断网、重启、失败、沉默或新的每日轮次结束/隐藏/覆盖旧未完成责任。原定时刻是时间事实而非自动失效条件；迟到完成须如实记录迟到。不能因旧记录 promiseKind 缺失或分类不同而逃避此约束。 | 用户于 2026-12-09 明确将原叫醒契约扩展到所有责任；责任不是定时失效的提醒。 |
| L-02 | `app/src/main/java/com/jiacimu/lulu/data/CommitmentReviewSchedule.kt`；`app/src/main/java/com/jiacimu/lulu/data/CommitmentTask.kt`；`app/src/main/java/com/jiacimu/lulu/data/CommitmentTaskStore.kt`；`app/src/main/java/com/jiacimu/lulu/data/CommitmentDecisionProtocol.kt`；`app/src/main/java/com/jiacimu/lulu/data/ProactivePerceptionRuntime.kt`；`app/src/main/java/com/jiacimu/lulu/data/ProactivePerceptionScheduler.kt`；`app/src/main/java/com/jiacimu/lulu/data/WakeActionPlanner.kt`；`app/src/main/java/com/jiacimu/lulu/data/CommitmentCallRetryPolicy.kt`；`app/src/main/java/com/jiacimu/lulu/data/CommitmentExecutor.kt`；`app/src/main/java/com/jiacimu/lulu/CallResponsibilityContext.kt`；`app/src/main/java/com/jiacimu/lulu/system/LuluStudyWatch.kt` | **所有责任的下一次复查由原角色自主选择**。可选择 1、5、6、20、30、60 分钟或任意有效未来时间；不按责任类型设置固定周期、强制插队、上限、最晚复查时刻或次数。未指定时沿统一五分钟默认感知窗口重新判断，不额外建立重复计费轮询，不自动重播旧动作。未完成且仍有必要的责任必须保留并继续观察/行动/安排真实复查，临时等待不等于取消；已选合法未来时刻应原样持久化并尊重。程序只负责真实时间、去重、执行、权限及异常恢复，不代角色作决定。 | 角色自主掌握节奏，不用系统强制感知或硬阈值替代思考。 |
| L-03 | `app/src/main/java/com/jiacimu/lulu/data/WakeGoalVerification.kt`；`app/src/main/java/com/jiacimu/lulu/data/WakeActionPlanner.kt`；`app/src/main/java/com/jiacimu/lulu/CallResponsibilityContext.kt`；`app/src/main/java/com/jiacimu/lulu/data/CommitmentExecutor.kt` | 明确约定电话叫醒时，首次必须真实来电（同一通已接通电话内可先响铃再自然说话）。响铃、接通、未接、说话、静音、熄屏、无回复、时间经过都不等于醒来；仅凭真实用户反馈确认完成，未确认不擅自改为哄睡；如认为已无继续必要，须遵循 L-04 显式取消并记录理由，不能假称完成。后续由本人依实际反馈选择行动。不得假造回执或撤销未来尚未到期的独立约定。 | 叫醒目标是实际醒来，而不是完成一次通知或一次拨号。 |
| L-04 | `app/src/main/java/com/jiacimu/lulu/data/CommitmentTaskApplier.kt`；`app/src/main/java/com/jiacimu/lulu/data/CommitmentOutcomeVerification.kt`；`app/src/main/java/com/jiacimu/lulu/data/CommitmentTaskStore.kt`；`app/src/main/java/com/jiacimu/lulu/data/CommitmentDecisionProtocol.kt`；`app/src/main/java/com/jiacimu/lulu/data/WakeGoalVerification.kt`；`app/src/main/java/com/jiacimu/lulu/data/CommitmentReviewSchedule.kt`；`app/src/main/java/com/jiacimu/lulu/PresenceGoalPresentation.kt`；`app/src/main/java/com/jiacimu/lulu/ScheduledCommitmentCard.kt` | **所有责任的状态与结束条件**：有真实证据满足原完成条件才 Completed；尚未完成或无法核实则保持未完成（等待反馈、受阻等真实状态），并继续由角色判断下一步。角色结合真实情况自主判断原责任已无必要、已失去现实意义或不应继续时，可以明确选择 cancel（每日仅取消当次用 skip_occurrence），引用原 taskId/原轮次并记录本人真实理由；用户明确停止、取消、撤权亦须尊重。此处所谓“过期”是本人有依据决定不再履行后取消，而非系统 Expired 定时归档；取消≠完成，不得谎称用户取消或目标已完成。停止被取消范围内的执行/复查及关联计划，保留原目标、证据、真实历史和不相关责任。不得用时间经过、尝试次数、无回复、成本优化或简单关键词直接替角色取消。 | 用户明确要求已完成就是已完成，未完成就是未完成；只有角色真实决定没有必要继续或用户明确终止，才取消。 |
| L-05 | `app/src/main/java/com/jiacimu/lulu/data/CommitmentTask.kt`；`app/src/main/java/com/jiacimu/lulu/data/CommitmentTaskStore.kt`；`app/src/main/java/com/jiacimu/lulu/data/CommitmentDecisionProtocol.kt`；`app/src/main/java/com/jiacimu/lulu/data/CommitmentReviewSchedule.kt`；`app/src/main/java/com/jiacimu/lulu/system/LuluStudyWatch.kt` | 责任生命周期与一次动作、目标期望时间、专注计时、设备能力/授权时段、单次网络请求及每日闹钟投递有效期是不同层级。后者可以按真实用户约定和平台权限结束或失败，但不能自动结束尚未完成的责任、冒充目标完成或延长已结束的授权。每日新轮次与旧未核实轮次分别保留原日期、回执和复查；不盲目补拨过期闹钟、不因跨日清除待复查责任。既有仅一次投递且已经真实送达的提醒不擅自升级成持续监督。 | 不把责任无上限误解为无限通话、无限录音/截图、无视用户停止或机械重复动作。 |

## 执行约束

- 通用责任契约 L-01/L-02/L-04/L-05 优先适用于所有当前及未来责任模块；旧的仅叫醒锁定标记和专用实现不是其他责任的豁免条款。既有未符合新契约的源码是待修缺陷，不能为了“锁定现状”保留错误行为。
- 已接受责任与未接受的想法、用户指定的有限授权、纯技术超时分开；授权到期不得继续使用相应能力，但责任仍须以真实状态由角色复议。角色可以选择取消而无需程序代判，也不得将无理由自动取消伪装为角色决定。

- 源码 `@LOCKED-LOGIC [L-xx]` 标记对应契约；契约的约束也覆盖未标注的相关调用方、状态迁移、提示词、后台调度、测试、配置、恢复/迁移及不同分支。不得通过新旁路绕过契约。
- 修改前逐条核对任务涉及的契约。新需求冲突必须停止并说明编号、路径、现状、拟修改行为和影响，获得用户对该项的明确许可后才可变更；同一提交更新本表及相应标记/回归。
- 不得自行移除、迁移、缩小标记保护范围或弱化契约与回归测试。修复违反契约的缺陷不等于改变契约，必须保留其语义并报告。
- 任务结束核对 `git diff`（含暂存改动）以及提交前后差异，明确报告涉及的编号、是否保持语义、测试和未验事项。

## 已知实现冲突（待修复，不是例外）

- `CommitmentTask.kt` 的 `retainsUnverifiedResponsibility` 仍仅识别叫醒及两种 promiseKind；`resultWindowEnd` 对部分督睡和其他定时轮次保留 90 分钟/4 小时/24 小时窗口；`boundResultReview` 仍可能夹限复查；`recentDailyOutcomeContext` 有 16 小时历史展示窗口。须区分有限展示与持久未完成责任，修复所有责任的自动失效及复查截断。
- `CommitmentTaskStore.kt` 仍有历史每日复查 24 小时清理、旧轮次保留限制和漏回调归档分支；不得让这些分支清除未完成责任。必须区分旧闹钟投递失效与责任取消，并保留旧轮次待核实状态。
- `CommitmentDecisionProtocol.kt`、`CommitmentReviewSchedule.kt`、通用责任提示及执行器须统一取消自动时效/次数上限；`CommitmentTaskApplier.kt` 的 cancel 回执当前统一写作用户取消，须区分角色自主取消与用户取消并保存真实原因。学习监督的截图授权边界继续保留，不得以授权到期自动结束责任。
- 修复应补充多种责任、缺失旧分类、长时间未完成、跨日/每日轮次、角色自主复查与显式取消的回归，保留真实授权及单次执行限制；现有旧规则测试必须按用户本次明确授权的契约修订，不能简单删除断言。
