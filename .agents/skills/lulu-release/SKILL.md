---
name: lulu-release
description: 核对持续集成、Android 构建、回归、签名和 APK 交付时使用
---

# 核对持续集成、Android 构建、回归、签名和 APK 交付时使用

- **入口** 从仓库根目录读 `.github/workflows/release.yml`、`.github/workflows/code-index.yml`、`.github/workflows/sync-game.yml`、`app/build.gradle.kts`、`scripts/verify_phone_apk_bytecode.py`。
- **契约** 先读 [LOGIC_CONTRACTS.md](../../../LOGIC_CONTRACTS.md)。L-01～L-10。按改动选行为回归，保留旧用户数据、签名兼容、ART 安全检查及主线到游戏版的单向同步。
- **易错点** 先匹配工作流、目标 SHA、事件、首错与阶段。排队、取消、上传成功和旧版本通过都无法证明当前回归成功。测试文件单独更新时核实路径过滤。
- **改法** 复用现有 Actions，避免让手机用户反复搭建环境。保持默认版不开放两个专属游戏，不反向合并。检查可下载 APK 本体、校验脚本与同版本回归，分别报告结果。仅改文档无需打包。
- **验收** 按同 SHA 区分源码、JVM、Lint、APK、安装升级、真机、模型和跨日。真机启动与核心交互无 VerifyError，保留升级数据。未跑的项说明限制。

在仓库根目录按[验证环境](../../../VERIFICATION.md)执行相关测试。

```bash
python3 scripts/test_timeline_migration.py
bash scripts/test_ci_gradle_stall_watch.sh
gradle :app:verifyArtSafeVariants :app:assemblePhone
python3 scripts/verify_phone_apk_bytecode.py "$(find app/build/outputs/apk/phone -name '*.apk' -print -quit)"
```
