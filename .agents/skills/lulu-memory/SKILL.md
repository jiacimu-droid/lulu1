---
name: lulu-memory
description: 修改记忆抽取、检索、经验合并或更正撤回时使用
---

# 修改记忆抽取、检索、经验合并或更正撤回时使用

- **入口**（相对 `app/src/main/java/com/jiacimu/lulu/`） `data/MemoryExtractionJobStore.kt`、`data/UnifiedMemoryOrchestrator.kt`、`data/LayeredMemoryRecallIndex.kt`、`data/CoreMemoryDelivery.kt`、`data/SharedExperienceTimeline.kt`。
- **契约** 先读 [LOGIC_CONTRACTS.md](../../../LOGIC_CONTRACTS.md)。L-06～L-09。先读[统一人物契约](../../../docs/architecture/UNIFIED_CHARACTER_CONTRACT.md)与[成长框架](../../../docs/architecture/COMPANION_GROWTH_FRAMEWORK.md)。
- **易错点** 召回候选不代表已下发，观察到世界事件也要核对在场与权限。原话、来源、撤回和新修订不能在合并时丢失，私密内容不跨角色。
- **改法** 追踪角色 ID、来源事件与版本，从入队、索引、实际渲染到请求成功后的计次。索引可重建，原文保留。替换或撤回时同步核对检索、缓存和详情。
- **验收** 两角色隔离，重启能恢复积压，来源撤回后不再召回。日周检索能定位原始日期与证据，失败请求不增加实际下发次数。

在仓库根目录按[验证环境](../../../VERIFICATION.md)执行相关测试。

```bash
gradle :app:testPhoneUnitTest \
  --tests 'com.jiacimu.lulu.data.LayeredMemoryRecallIndexTest' \
  --tests 'com.jiacimu.lulu.data.CoreMemoryDeliveryIntegrationTest' \
  --tests 'com.jiacimu.lulu.data.MemorySemanticConsolidationTest'
```
