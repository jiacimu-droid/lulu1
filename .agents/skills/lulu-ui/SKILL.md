---
name: lulu-ui
description: 修改页面、交互、主题、美术或游戏呈现时使用
---

# 修改页面、交互、主题、美术或游戏呈现时使用

- **入口**（相对 `app/src/main/java/com/jiacimu/lulu/`） `design/LuluAppearanceTheme.kt`、`QqStyleChatDetailScreen.kt`、`PhoneEditorialLayout.kt`。先看[设计系统](../../../docs/DESIGN_SYSTEM.md)，美化前读 [MotionSites 原生指南](../../../docs/MOTIONSITES_NATIVE_UI_GUIDE.md)。游戏另读[游戏规则](games.md)。
- **契约** 先读 [LOGIC_CONTRACTS.md](../../../LOGIC_CONTRACTS.md)。L-04～L-09。界面展示真实状态与身份。已发送、已播放、已完成和已取消必须可区分。
- **易错点** 保留外观自定义、旧存档和用户编辑。避免遮挡、错误跳转、堆叠弹窗和重复说明。新装保持空白，删除角色不复活。
- **改法** 按现行桌面与真实截图评审，有条件时查上游实例。先核数据来源、权限、空态、错误和恢复，再做触控、字体、层级与原生动画。核对[素材许可](../../../docs/PROVENANCE.md)。
- **验收** 窄屏、大字体、键盘出现时可触达，返回路径正确。真机验证保存、重启、升级与失败提示，布局单测之外另留脱敏视觉证据。

在仓库根目录按[验证环境](../../../VERIFICATION.md)执行相关测试。

```bash
gradle :app:testPhoneUnitTest \
  --tests 'com.jiacimu.lulu.DesktopLauncherMoveTest' \
  --tests 'com.jiacimu.lulu.PhoneEditorialLayoutTest' \
  --tests 'com.jiacimu.lulu.PhoneSubtitleLayoutTest'
```
