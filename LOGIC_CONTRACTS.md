# 核心逻辑契约表（LOGIC_CONTRACTS）

本表记录用户明确确认、不得由开发代理自行改变的产品语义。它不是功能待办或运行日志。编号永久稳定；未确认的设计不得自行升级为锁定契约。模块路径相对于仓库根目录。

| 编号 | 模块路径 | 必须保留的逻辑 | 原因/背景 |
|---|---|---|---|
| L-01 | `app/src/main/java/com/jiacimu/lulu/data/CommitmentTask.kt`；`app/src/main/java/com/jiacimu/lulu/data/CommitmentTaskStore.kt`；`app/src/main/java/com/jiacimu/lulu/data/CommitmentCallRetryPolicy.kt` | 叫醒责任在用户确认已经醒来、或明确取消/停止/变更之前持续有效。原定时间是行动时间，不是有效期；禁止 15 分钟、24 小时等自动过期、最大尝试次数、跨日清除或以新日程覆盖未完成责任。真实执行受阻仍是未完成，保留原任务及回执。 | 用户已明确否决叫醒硬上限及责任自动过期；例如 08:00 叫醒，08:15 未确认醒来仍应跟进。 |
| L-02 | `app/src/main/java/com/jiacimu/lulu/data/WakeActionPlanner.kt`；`app/src/main/java/com/jiacimu/lulu/data/CommitmentCallRetryPolicy.kt`；`app/src/main/java/com/jiacimu/lulu/data/CommitmentExecutor.kt`；`app/src/main/java/com/jiacimu/lulu/CallResponsibilityContext.kt` | 下一次叫醒复查由角色根据事实自主安排，可选 1、5、6、20、30 分钟等实际需要的未来间隔，不增加叫醒专属固定 90 秒复查、强制 5 分钟插队或人为上限。未提供时间才默认 5 分钟后重新判断，不等于机械重拨。暂时安静须保留原责任与后续复查；不能用反复相同心声替代必要行动。保留用户主动停止和真实权限限制。 | 用户要求角色自主选时，避免系统替角色决策、无效循环与不必要的模型费用。 |
| L-03 | `app/src/main/java/com/jiacimu/lulu/data/WakeGoalVerification.kt`；`app/src/main/java/com/jiacimu/lulu/data/WakeActionPlanner.kt`；`app/src/main/java/com/jiacimu/lulu/CallResponsibilityContext.kt`；`app/src/main/java/com/jiacimu/lulu/data/CommitmentExecutor.kt` | 明确约定电话叫醒时，首次必须真实来电（同一通已接通电话内可先响铃再自然说话）。响铃、接通、未接、说话、静音、熄屏、无回复、时间经过都不等于醒来；仅凭真实用户反馈确认完成，未确认不擅自改为哄睡或放弃。后续由本人依实际反馈选择行动。不得假造回执或撤销未来尚未到期的独立约定。 | 叫醒目标是实际醒来，而不是完成一次通知或一次拨号。 |

## 执行约束

- 源码 `@LOCKED-LOGIC [L-xx]` 标记对应契约；契约的约束也覆盖未标注的相关调用方、状态迁移、提示词、后台调度、测试、配置、恢复/迁移及不同分支。不得通过新旁路绕过契约。
- 修改前逐条核对任务涉及的契约。新需求冲突必须停止并说明编号、路径、现状、拟修改行为和影响，获得用户对该项的明确许可后才可变更；同一提交更新本表及相应标记/回归。
- 不得自行移除、迁移、缩小标记保护范围或弱化契约与回归测试。修复违反契约的缺陷不等于改变契约，必须保留其语义并报告。
- 任务结束核对 `git diff`（含暂存改动）以及提交前后差异，明确报告涉及的编号、是否保持语义、测试和未验事项。
