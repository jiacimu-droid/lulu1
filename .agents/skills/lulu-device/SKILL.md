---
name: lulu-device
description: 修改无障碍、独立虚拟屏、手机操作或自动记账时使用
---

# 修改无障碍、独立虚拟屏、手机操作或自动记账时使用

- **入口**（相对 `app/src/main/java/com/jiacimu/lulu/`） `system/LuluAccessibilityService.kt`、`system/LuluAccessibilityEventBudget.kt`、`system/LuluDeviceToolBridge.kt`、`system/LuluBackgroundPhoneSession.kt`、`AutoLedger.kt` 和 `AutoLedgerEvidence.kt`。
- **契约** 先读 [LOGIC_CONTRACTS.md](../../../LOGIC_CONTRACTS.md)。L-05、L-07～L-09。只在具体角色的有效授权内操作，隔离主屏和其他角色。保留隐私排除、系统密码、验证码、支付与提交订单限制及随时停止。
- **易错点** `background_phone` 使用独立虚拟屏。微信、购物、抖音和小红书等普通应用不因旧白名单自动拒绝。不恢复旧小红书或华为健康 MCP。可用网页和原图搜索，区分授权 App 现场与 Gadgetbridge 本地数据。
- **改法** 核对授权、display、窗口、画面版本与节点来源。角色选对象、正文和动作。过期重新观察，发送前核会话与全文，结果未知时不补发。消息、评论、收藏及发圈分别核真实回执。记账按金额、来源与交易证据去重。保留字节码验收。
- **验收** 真机确认独立屏比例、点击、搜索、输入、滚动、目标链接和新气泡。锁屏、停止及撤权后检查资源，旧图不冒充新结果。Android 不支持时返回实际阻碍。

在仓库根目录按[验证环境](../../../VERIFICATION.md)执行相关测试。

```bash
gradle :app:testPhoneUnitTest \
  --tests 'com.jiacimu.lulu.system.LuluBackgroundPhoneCommandOutcomeTest' \
  --tests 'com.jiacimu.lulu.system.LuluVirtualAccessibilityInputTest' \
  --tests 'com.jiacimu.lulu.system.LuluAccessibilityEventBudgetTest'
```
