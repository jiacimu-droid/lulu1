# Lulu1 验收指南

先读 [AGENTS.md](AGENTS.md) 与 [LOGIC_CONTRACTS.md](LOGIC_CONTRACTS.md)。按实际改动选择下列验证，补足成功、失败、撤权、中断、重启和旧数据兼容的相关路径。保留业务逻辑和原断言，禁止假回执。至少做一次独立复查。

## 提交前快速检查

Python 3.9+ 和 Git 即可运行以下命令，无需网络、Android SDK 或模型额度。在仓库根目录执行。

```bash
python3 checks/verify_contracts.py
python3 checks/verify_contracts.py --staged
python3 -B -m unittest discover -s checks
```

前两条分别用 HEAD 对照当前工作区（含未忽略的新文件）和暂存区。检查已有提交用 `python3 checks/verify_contracts.py --base HEAD^ --head HEAD`。多提交推送应传入推送前后的实际 SHA，确保本地有两端历史。缺少基准时先取回历史，不能把新 HEAD 当作旧基准。

检查范围包括 L-01～L-10、契约永久原文，以及 `app/src/main` 中标记的路径、原文、相对次序和下方首行代码。普通增行不会因行号变化触发。失败时核对原位置、变更及用户授权。它不能识别所有整块移动、函数内部或未标记调用方的语义变化，仍需审查差异和跑行为回归。单测另外检查专项导航、源码路径和测试类。

### 轻量 JVM 回归

安装 JDK 21 与 Kotlin CLI 2.0.21 后执行 `bash checks/run_jvm_smoke.sh`。默认查本机 Gradle 缓存。已有独立依赖时可用下列形式，路径换成实际文件。

```bash
JUNIT_CP="/path/junit-4.13.2.jar:/path/hamcrest-core-1.3.jar" bash checks/run_jvm_smoke.sh
```

脚本只在临时目录编译选定的正式 Kotlin 文件和对应 JUnit 测试，不下载依赖。覆盖工具结果去重与让出、后台失败恢复、规则与前缀、通话节律与音频、无障碍事件预算。Android、Robolectric、设备和真实模型仍按下文单独验证。

### 其他独立回归

在仓库根目录执行。Python 3 和 JDK 即可检查时间线旧库迁移与世界事件规则，Linux 上另可测 Gradle 卡住时的诊断脚本。仅改文档时检查链接、源码引用与差异，不要求 APK。

```bash
python3 scripts/test_timeline_migration.py
bash scripts/test_ci_gradle_stall_watch.sh
(
  set -eu
  classes=$(mktemp -d)
  trap 'rm -rf "$classes"' EXIT
  javac -d "$classes" app/src/main/java/com/jiacimu/lulu/data/DigitalWorldEventRules.java scripts/DigitalWorldEventRulesTest.java
  java -ea -cp "$classes" DigitalWorldEventRulesTest
)
```

## Android 与模型

以 [release.yml](.github/workflows/release.yml) 为准。仓库无 Gradle Wrapper。使用 JDK 21、Gradle 8.10.2、Android SDK 35、CMake 3.22.1、NDK 27.0.12077973。打包前按工作流用 Node 22 构建 Live2D。Robolectric 需可验证的 SDK 依赖。只跑某项时用[专项指南](AGENTS.md#按需读取专项方法)里的完整测试类名。

```bash
npm install --prefix tools/live2d --ignore-scripts --no-audit --no-fund --no-package-lock
npm run build --prefix tools/live2d
gradle :app:testPhoneUnitTest :app:lintVitalPhone
gradle :app:verifyArtSafeVariants :app:assemblePhone
python3 scripts/verify_phone_apk_bytecode.py "$(find app/build/outputs/apk/phone -name '*.apk' -print -quit)"
```

| 影响范围 | 最低核对内容 |
|---|---|
| L-01～L-05 | 无分类、一次性、每日和跨夜，未接与沉默、撤权和失败，复查时刻、显式取消来源及证据，分清一次投递与持续责任 |
| L-06～L-09 | 不同人设可做不同选择，同一人跨场景记忆连续，可行动、沉默或拒绝，工具失败如实反馈，未知外发结果不盲重发 |
| L-10 | 无安排时 5 分钟，自选 1、50 分钟或更久不被覆盖，在线与休眠一致，真实独立事件仍能到达 |
| 旧数据与发行 | 空白安装、保签升级、历史存档和撤回可追溯，检查真实 APK 的字节码与真机启动 |

### 责任与工具回执

在上面的 Android 环境中，可以先做以下定向验证。

```bash
gradle :app:testPhoneUnitTest \
  --tests '*CommitmentCallRetryPolicyTest' --tests '*ScheduledReminderDeliveryTest' \
  --tests '*CommitmentAlarmRecoveryTest' --tests '*CommitmentCancellationTest' \
  --tests '*ReceiptLoopTest' --tests '*ToolReceiptContinuationTest' \
  --tests '*SearchReceiptFeedbackTest' --tests '*TimelineLedgerTest' --tests '*PerceptionScreenProofTest'
```

- 静音仍可能收到通知。分别核对音频、通知、后续复查、达成证据。独立闹钟应无复查，普通责任有合法自选时间时须按原时间保存。
- 用同 ID 更正、不同 ID 同内容、撤回、同角色插话和超额回执覆盖续接。核对存储重开前后的版本、已读凭据和剩余待处理项。即时唤醒额度与模型实际计费分别验证。
- Robolectric 可以验证关闭和重开存储后的结果。真机另需在工具执行后、续接完成前终止进程，重启后对照原回执、服务端请求和实际送达次数。只用合成数据及授权的测试目标，未知结果不得重发。

### 四层输入核对

用控制台中单次请求的脱敏导出对照同一个场景。按既有来源归类，保留每条分项，分别统计 Kotlin 字符串长度（UTF-16 代码单元）和 UTF-8 字节。未知来源和分隔符单列，旧记录缺失的字节仍标未知。各层与下方来源明细是同一笔数据，不能相加。常驻层表达内容用途，缓存命中由供应商回报。

以下是一次本地合成私聊样本。由 `ConversationExpressionGatewayTest.privateChatPreservesModelAuthoredTurnWithoutProgramTriggeredRewrite` 的 MockWebServer 读取实际发出文本。将同一份请求的工具参数行还原为原始完整说明作为基准，保持本轮 ID、时间、历史、人格和记忆逐字不动。仅在参数表与对象表均保留同一份完整游戏 ID 映射时省去一处副本。用 `ActorPromptStaticCopiesTest` 验证压力重试、缺失对象表、不同版本及引用相同文字时的行为。

| 留存来源 | 原字符 | 现字符 | 原字节 | 现字节 |
|---|---:|---:|---:|---:|
| 常驻层，含人格、用户资料与固定规则 | 5,275 | 5,275 | 10,521 | 10,521 |
| 连续层，含对话、近期事实和未完责任 | 3,004 | 3,004 | 8,361 | 8,361 |
| 场景层，含本轮任务、工具说明和世界状态 | 46,429 | 46,357 | 100,922 | 100,808 |
| 检索层，含回忆和候选经验 | 191 | 191 | 571 | 571 |
| 系统分隔符 | 32 | 32 | 32 | 32 |
| **合计** | **54,931** | **54,859** | **120,407** | **120,293** |

独立的约定提取样本取自 `CommitmentDecisionProtocolTest.recoveryRendersEachTaskOnceWithoutMergingRepeatedTurnsOrReceipts`。对照原提取器和 `commitmentExtractionFacts`，12 项相同目标、不同 ID 和版本的任务，事实段从 7,514 字符、11,742 字节降为 5,626 字符、9,410 字节。两位说话人的重复原话、每条任务的动作、时间、状态、版本和回执均保留。

两组数据只反映上述夹具。动态参数会改变总量。核对时优先检查分项之和与实际发出文本是否相等，再检查缺项和重复项，不以这些数值作硬上限。此处未测真实模型费用、命中率或召回质量。

## 提交与交接

1. 先取目标最新 HEAD 和有关文件 blob SHA，检查 `git diff`、`git diff --cached`、未跟踪文件和最终提交差异。逐项复核涉及的契约。无证据就标明未验。
2. 改 `app/`、`scripts/` 或 `preview/` 时，用 `INDEX_COMMIT=$(git rev-parse HEAD) INDEX_BRANCH=$(git branch --show-current) python3 scripts/generate_code_index.py` 在干净的已提交源码上生成 Markdown 与 JSON，或核对[索引工作流](.github/workflows/code-index.yml)的触发路径、来源 SHA 和结果。避免把本地生成的资源混入索引。
3. [主线工作流](.github/workflows/release.yml)按整次推送对比。先检查契约、Python、轻量 JVM 和 Live2D。仅改 `app/src/test` 时跑手机 JVM 套件，设备测试改动只核对编译，均免发布。功能路径更新或手动请求保留 APK 构建和 ART 校验。手动选择 `full_tests` 或在进入构建的推送末次提交写 `[full regression]` 增加完整回归和 Lint Vital。没有新增定时运行。核对[单向同步](.github/workflows/sync-game.yml)及游戏版开关。
4. 按源码提交、已运行测试、同 SHA JVM、Lint、APK、真机、真实模型、跨日分别报告。排队、取消与旧提交通过不能当作本次成功。CI 异常附工作流、阶段和首错，设备或模型证据不足时写明下一步。
