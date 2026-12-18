# Lulu1 验收指南

先读 [AGENTS.md](AGENTS.md) 与 [LOGIC_CONTRACTS.md](LOGIC_CONTRACTS.md)。按实际改动选择下列验证，补足成功、失败、撤权、中断、重启和旧数据兼容的相关路径。保留业务逻辑和原断言，禁止假回执。至少做一次独立复查。

## 不依赖 Android 的检查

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

## 提交与交接

1. 先取目标最新 HEAD 和有关文件 blob SHA，检查 `git diff`、`git diff --cached`、未跟踪文件和最终提交差异。逐项复核涉及的契约。无证据就标明未验。
2. 改 `app/`、`scripts/` 或 `preview/` 时，用 `INDEX_COMMIT=$(git rev-parse HEAD) INDEX_BRANCH=$(git branch --show-current) python3 scripts/generate_code_index.py` 在干净的已提交源码上生成 Markdown 与 JSON，或核对[索引工作流](.github/workflows/code-index.yml)的触发路径、来源 SHA 和结果。避免把本地生成的资源混入索引。
3. 主线自动打包看路径过滤。手动选择 `full_tests` 或命中打包路径且末次提交含 `[full regression]` 才请求完整回归。仅测试文件变更不会自动打包。核对[单向同步](.github/workflows/sync-game.yml)是否保留游戏版发布规则。
4. 按源码提交、已运行测试、同 SHA JVM、Lint、APK、真机、真实模型、跨日分别报告。排队、取消与旧提交通过不能当作本次成功。CI 异常附工作流、阶段和首错，设备或模型证据不足时写明下一步。
