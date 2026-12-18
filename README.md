# 露露机 Lulu

> 一个真正属于用户自己的 Android AI 陪伴应用。

`lulu1` 是露露机当前正式开发仓库。产品目标不是普通聊天客户端，而是一个生活在手机里的长期 AI 伴侣：拥有角色一致性、连续记忆、主动联系、通话、学习陪伴、健康数据和手机桌面式交互。

## 修改代码前

- 修改前先读[开发入口](AGENTS.md)和[永久逻辑契约](LOGIC_CONTRACTS.md)。
- [架构升级验收清单](ROADMAP.md) · [未完成项与下一步](docs/architecture/LULU_EXPERIENCE_ROADMAP.md#架构升级接力) · [验证命令](VERIFICATION.md)
- **所有窗口修改人物之前必读**：[`docs/architecture/UNIFIED_CHARACTER_CONTRACT.md`](docs/architecture/UNIFIED_CHARACTER_CONTRACT.md)（统一因果架构、角色独立、可多行为）
- 当前页面视觉基准：[`docs/DESIGN_SYSTEM.md`](docs/DESIGN_SYSTEM.md)
- 代码文件与符号索引：[`docs/architecture/CODE_INDEX.md`](docs/architecture/CODE_INDEX.md)
- 代码来源与归属：[`docs/PROVENANCE.md`](docs/PROVENANCE.md)

旧仓库迁移计划、迁移状态账本和功能对等清单已经完成历史使命，不再作为当前需求依据。主人在当前对话中的最新明确要求优先，其次遵循 `AGENTS.md` 和正式代码。

## 当前产品方向

- 白色与中性灰为主的手机桌面视觉；
- 私聊与群聊两种正式聊天类型；
- 角色人设、世界书、辞海与长期记忆进入真实模型上下文；
- 主动消息、责任、承诺、提醒和长期监督；
- 文本聊天、语音输入、电话与群聊互动；
- 自序中的独立番茄钟、个人笔记、待办与专注计时；
- 健康日历、经期提醒与手环健康数据展示；
- 心愿馆、朋友圈、游戏、阅读和性能监测；
- 本地备份、旧数据兼容、固定签名与自动 APK 发布。

## 开发边界

- 只修改现有 `main` 分支；
- 不新建分支，不创建额外或一次性工作流；
- 页面修改必须同时检查真实数据、持久化、失败状态和旧数据兼容；
- 不根据旧文档擅自恢复主人已经删除的功能；
- 代码检查与自动构建不能代替真机验收；
- 不直接复制来源不明或许可证不明确的第三方代码和资源。

完整规则见 [`AGENTS.md`](AGENTS.md)。

## 仓库关系

- `jiacimu-droid/lulu`：旧项目，仅在需要兼容既有用户数据或核对主人明确要求时作为历史参考。
- `jiacimu-droid/lulu1`：当前正式项目，不继承旧仓库 Git 历史。

## 许可证

本项目尚未确定对外开源许可证。在许可证正式公布前，仓库内容不代表授予复制、分发或商业使用权限。
