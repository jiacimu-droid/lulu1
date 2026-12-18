---
name: lulu-prompt
description: 修改模型输入、规则去重、Decision 或前缀缓存时使用
---

# 修改模型输入、规则去重、Decision 或前缀缓存时使用

- **入口**（相对 `app/src/main/java/com/jiacimu/lulu/`） `ai/CompanionModelGateway.kt`、`ai/ToolDecision.kt`、`ai/PromptInputAudit.kt`、`ai/PromptCacheSectionOrder.kt`、`data/PromptRuleAssemblyPolicy.kt`。
- **契约** 先读 [LOGIC_CONTRACTS.md](../../../LOGIC_CONTRACTS.md)。L-06～L-10。涉及责任另核 L-01～L-05。人格、核心记忆、真实对话及独立回执必须完整。
- **易错点** 只对人工定义的静态模块去重。同 ID 不同正文须暴露冲突。相同发言可能是不同事件。Decision 仅推荐材料和工具，不能限制已授权能力。
- **改法** 从最终发送的请求做基线。复用 `PromptInputAudit.inspect` 统计字符、UTF-8 字节及分段，区分估算与提供商用量。把变化内容放在连续稳定前缀之后。仅记录白名单标题和计数，不存私聊原文。逐个核对 Gemini、DeepSeek、反重力与本地通道。
- **验收** 同一场景比较前后实发量、缓存命中、延迟和工具召回。分段字符与总量相等，身份、原话、责任、参数及失败证据仍在。没有实际模型数据时只报离线结果。

在仓库根目录按[验证环境](../../../VERIFICATION.md)执行相关测试。

```bash
gradle :app:testPhoneUnitTest \
  --tests 'com.jiacimu.lulu.ai.PromptInputAuditTest' \
  --tests 'com.jiacimu.lulu.ai.PromptCacheSectionOrderTest' \
  --tests 'com.jiacimu.lulu.data.PromptRuleAssemblyPolicyTest' \
  --tests 'com.jiacimu.lulu.data.PromptLosslessSlimmingTest'
```
