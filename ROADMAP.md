# Lulu1 架构升级验收清单

**[只看未完成项，直接交给下一位](docs/architecture/LULU_EXPERIENCE_ROADMAP.md#架构升级接力)**。本页只勾已完成的交付。剩余工作统一维护在原看板 §二。各批可独立提交和回退。

## 第一批 · 开发入口与分层文档

- [x] [AGENTS.md](AGENTS.md) 精简到 4～6 KB，保留永久契约、冲突确认、分支和数据保护规则。
- [x] [架构导航](ARCHITECTURE.md) 与[验收指南](VERIFICATION.md) 分开，按源码与符号查入口，生成索引辅助定位。
- [x] [10 份专项指南](AGENTS.md#按需读取专项方法)按需读取，每份列出源码、契约、风险、改法、命令和验收条件。
- [x] 清除入口和看板中过时的固定排班表，保留现有未完成任务与主线到游戏版的单向同步规则。
- [x] 根据实际实现校准[责任和感知核对说明](LOGIC_CONTRACTS.md#实现核对入口非契约条文)，保持永久条款原文。尚需实测的链路留在看板。

## 第二批 · 契约和行为回归

- [x] [契约检查](checks/verify_contracts.py)可比较工作区、暂存区或两次提交，发现永久原文及锁定标记异常。
- [x] [检查器回归](checks/test_verify_contracts.py)覆盖标记丢失、跨文件移动、编号异常和暂存区差异。[导航检查](checks/test_skill_links.py)核对专项路径和测试类。
- [x] [轻量 JVM 回归](checks/run_jvm_smoke.sh)可离线运行选定的正式源码和 JUnit 用例，补测[同版本不同回执与挂起期间新消息](app/src/test/java/com/jiacimu/lulu/data/ReceiptLoopTest.kt)。用法见[提交前快速检查](VERIFICATION.md#提交前快速检查)。
- [x] **ARC-02a 实现**。取消记录区分界面、用户原话、角色决定和未知来源。整项取消和跳过一次分别存档，保护独立闹钟，补充重载和误归属回归用例。
- [x] **ARC-02a 本地验收**。[取消回归](app/src/test/java/com/jiacimu/lulu/data/CommitmentCancellationTest.kt)核对完整原话、否定、更正、撤回、同版本替换、旧档重载和闹钟归属。补测后复跑约定、邀请、日程、展示和恢复用例。
- [x] **ARC-02b 复查和重启**。[恢复回归](app/src/test/java/com/jiacimu/lulu/data/CommitmentAlarmRecoveryTest.kt)覆盖无分类旧责任、1、50、180 分钟自主时刻、旧决定不得覆盖新轮次、仅跳过当天后重启复用明日闹钟。保留真实回执和独立安排。
- [x] **ARC-02b 独立闹钟与普通提醒**。独立闹钟即使名叫“叫醒我”，也只投递一次。已接受的普通响铃和弹窗在缺少复查选择时使用 5 分钟。Robolectric 实际调用提醒执行器，分别核对静音、通知、目标证据和持久化的复查闹钟。普通来电成功分支仍在看板上。
- [x] **主线回归修复**。群消息撤回后，工具对象和召回上下文均排除原文，历史留存。保留跨夜两个时段、简短工具经验、独立人格和表达示例。核对工坊实际送达与外部结果，以及协程取消传播。
- [x] **ARC-02c 分层检查实现**。沿用 [release.yml](.github/workflows/release.yml)，接入契约、轻量 JVM、Live2D 和[路径分流](checks/release_scope.py)。测试改动单独验证，功能改动保留 APK 和字节码检查。
- [x] **ARC-02c 仅测试推送**。[真实推送的任务记录](https://github.com/jiacimu-droid/lulu1/actions/runs/50511576044)确认运行手机单测、跳过 APK 构建与发布。[同步](https://github.com/jiacimu-droid/lulu1/actions/runs/50511576031)和[索引](https://github.com/jiacimu-droid/lulu1/actions/runs/50511576035)成功。
- [x] **界面测试隔离**。[三个 Compose 测试共用的时钟](app/src/test/java/com/jiacimu/lulu/RobolectricComposeFrames.kt)随页面生命周期结束，交叉复跑设置、审计剪贴板和隐私预览。保留点击、脱敏、模拟请求和用量断言，应用配置不变。

## 第三批 · 输入审计与去重

- [x] **ARC-03a 本地基线**。控制台单次脱敏导出按常驻、连续、场景和检索归类，标明来源、字符和可核对的字节，单列未知项。见[同样本对照与测量范围](VERIFICATION.md#四层输入核对)。
- [x] **ARC-03a 重复输入**。后台提取约定只渲染一份完整任务表。私聊和主动感知的工具参数与对象表共享同一份 ID 映射，缺少完整对象表时保留说明。用例保护重复原话、独立任务和真实回执。

## 第四批 · 工具回执续接

- [x] **ARC-04 回执核对**。当前对话和后台唤醒均核对角色、版本和原始内容。更正、撤回或已处理的结果不能借用旧回执继续推理。同内容的两次独立执行仍各自保留。
- [x] **ARC-04 中断与恢复**。调度器和后台任务共用已有的[持久化唤醒额度](app/src/main/java/com/jiacimu/lulu/data/ToolReceiptWakeBudget.kt)。[回归用例](app/src/test/java/com/jiacimu/lulu/data/ToolReceiptContinuationTest.kt)覆盖同角色插话、其他角色消息、存储重开、重复调度及超额延后。见[验证步骤](VERIFICATION.md#责任与工具回执)。

勾选只代表对应内容已经交付。应用运行、真实模型费用和真机体验需要各自的验证证据。
