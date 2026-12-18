---
name: lulu-performance
description: 定位 OOM、ANR、首条消息延迟、重复唤醒与耗电时使用
---

# 定位 OOM、ANR、首条消息延迟、重复唤醒与耗电时使用

- **入口**（相对 `app/src/main/java/com/jiacimu/lulu/`） `PerformanceFeatureScreen.kt`、`data/LocalPerformanceRepository.kt`、`ai/RelayRequestPressurePolicy.kt`、`data/BackgroundModelRequestBudget.kt`、`system/LuluAccessibilityEventBudget.kt`。
- **契约** 先读 [LOGIC_CONTRACTS.md](../../../LOGIC_CONTRACTS.md)。L-01、L-02、L-05～L-10。资源保护不能覆盖本人计划、责任、角色自主性、核心记忆或真实回复。
- **易错点** 分开统计排队、Decision、上下文、模型请求、落盘与首条可见气泡。VPN 可以正常使用，分别检查 DNS、代理、路由、TLS、上游和后台，不将 HTTP 状态码直接归因 VPN。
- **改法** 同机、同数据规模、同场景先测基线，使用脱敏计数、时间和栈定位。对照前后台、低内存、慢网络和大历史。检查取消、幂等、锁与资源释放，不无限重试可能已计费的请求。
- **验收** 记录样本数、P50/P95、内存峰值、唤醒或耗电及失败率中与任务相关的指标。核验无额外付费感知、无丢历史和重复外发。没有设备实测不声称改善。

在仓库根目录按[验证环境](../../../VERIFICATION.md)执行相关测试。

```bash
gradle :app:testPhoneUnitTest \
  --tests 'com.jiacimu.lulu.ai.RelayRequestPressurePolicyTest' \
  --tests 'com.jiacimu.lulu.data.BackgroundModelRequestBudgetTest' \
  --tests 'com.jiacimu.lulu.system.LuluAccessibilityEventBudgetTest'
```
