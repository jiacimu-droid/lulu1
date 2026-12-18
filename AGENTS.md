# Lulu1 开发入口

## 先保护永久逻辑

**任何代码修改前必须先读 [LOGIC_CONTRACTS.md](LOGIC_CONTRACTS.md) 全文**，匹配涉及的编号和调用方。缺失或不可读时停止代码修改并汇报。以下规则适用于所有代理、自动任务和分支，优先于仓库其他说明。

- 源码 `@LOCKED-LOGIC [L-xx]` 块未经明确授权不得重构、移动、删除、简化或弱化。保护范围包括未标记的调用方、默认值、超时、兜底、提示词、配置、迁移和测试。不得自行改表、改标记或绕过。修复既有违约须保持原契约语义。
- 即使用户提出新需求，遇冲突也要立即停止冲突部分，说明编号、模块、原逻辑、拟变更及影响，取得用户对该项的明确许可后，才可在同一提交更新契约、源码标记和回归。“继续改”、性能优化或测试通过均不构成许可。
- **L-01～05** 所有已接受责任不因时长、次数、日程滚动、跨日、沉默或故障自动结束。原角色自主复查或有据显式取消，尊重用户停止。目标达成须有真实证据。权限、计时、一次投递和责任各有生命周期。明确约定电话叫醒时首次须真实来电。角色取消责任不授权开发者更改契约。
- **L-06～09** 所有场景共享本人设定、关系、连续记忆与因果。公共提示仅给事实、能力、协议和执行边界。本人可沉默、拒绝、自选时机和零到多个行动，任何实际可用且已授权的工具都可选择。Decision 只辅助，程序不以关键词、脚本、固定偏好替代主观判断。个别角色意见不得改全体人格。
- **L-10** 普通感知仅在没有本人选择和有效安排时默认 5 分钟。本人选择 1 分钟、50 分钟或更久均原样尊重。独立真实事件照常处理，不插队、不增加付费轮询。

## 选任务与分支

按上述契约与冲突流程、用户当前要求、本文件及[统一人物契约](docs/architecture/UNIFIED_CHARACTER_CONTRACT.md)、现行源码与权限、专项规范、旧资料的顺序核对。

1. 查看目标分支近期提交、相关 Actions 和[唯一未完成看板 §二](docs/architecture/LULU_EXPERIENCE_ROADMAP.md#二跨窗口接力看板仅列未完成项)的相关条目。以当前需求、故障和未完目标选工，避开并行改动。不按旧定时分工派活，不另建重复任务。历史归档不作为待办。
2. 通用功能用现有 `main`，默认版不开放 G-02/G-03，保留旧存档。两款专属游戏的玩法、素材、画面和测试只在 `game` 做。其余功能保持一致，只允许 `main → game`。禁止新建分支、强推、覆盖并行修改或擅开 PR、Issue。
3. 公开新装不含私人角色、关系、聊天、预写欢迎词或设定。仅允许一名非伴侣咖啡馆默认居民。升级保留原数据和素材，删除后不复活，旧私人角色强制覆盖迁移永久退役。
4. 先用 [架构入口](ARCHITECTURE.md) 和 `rg` 找实际调用方，[代码索引](docs/architecture/CODE_INDEX.md)辅助定位。涉及认知、记忆、关系或成长，另先读[统一人物契约](docs/architecture/UNIFIED_CHARACTER_CONTRACT.md)与[长期成长框架](docs/architecture/COMPANION_GROWTH_FRAMEWORK.md)。

## 按需读取专项方法

从下表只读当前工作涉及的 `SKILL.md`。交叉修改须覆盖相应边界。

| 改动 | 专项入口 |
|---|---|
| 感知、事件、行动、工具续接 | [lulu-runtime](.agents/skills/lulu-runtime/SKILL.md) |
| 抽取、召回、经验与撤回 | [lulu-memory](.agents/skills/lulu-memory/SKILL.md) |
| 模型输入、规则去重与缓存 | [lulu-prompt](.agents/skills/lulu-prompt/SKILL.md) |
| 叫醒、督睡、复查与取消 | [lulu-responsibility](.agents/skills/lulu-responsibility/SKILL.md) |
| 生命周期、后台与权限 | [lulu-android](.agents/skills/lulu-android/SKILL.md) |
| 无障碍、虚拟屏、自动记账 | [lulu-device](.agents/skills/lulu-device/SKILL.md) |
| 通话、视频、音频、Live2D | [lulu-call](.agents/skills/lulu-call/SKILL.md) |
| 页面、交互、美术与游戏 | [lulu-ui](.agents/skills/lulu-ui/SKILL.md) · [游戏规则](.agents/skills/lulu-ui/games.md) |
| OOM、ANR、延迟与耗电 | [lulu-performance](.agents/skills/lulu-performance/SKILL.md) |
| 构建、CI、回归与 APK | [lulu-release](.agents/skills/lulu-release/SKILL.md) |

## 交付一个完整功能

- “继续改”“修一下”默认落实到实际代码。追踪正式入口、现场与授权、本人选择、真实执行、回执、持久化、展示和恢复。请求、执行、送达、达成目标分别举证。保留失败阶段，结果不明时不盲目重发、重扣费、伪造成功或擅自改选。
- 保护角色间隐私、原文、历史、个人设置、撤回和旧存档。仓库禁写真实身份、联系方式、私人关系、支付账户、密钥、Cookie、私密截图或日志凭证。核对[素材许可](docs/PROVENANCE.md)。VPN 属于正常网络环境，不强制关闭，不绕过 TLS、不动全局代理。
- 按[验收指南](VERIFICATION.md)补回归并独立复查。用 `python3 checks/verify_contracts.py` 核对永久原文和源码标记，仍需审查行为。提交前刷新目标 HEAD 和对应文件 blob SHA，核对 `git diff`、`git diff --cached` 和最终提交差异，逐项报告契约编号、证据与缺口。改 `app/`、`scripts/`、`preview/` 要生成或核实索引。只更新看板 §二的缺口与下一步，不堆施工日志。
