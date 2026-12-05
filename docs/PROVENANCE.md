# 代码与设计归属账本

精简版：只保留各批来源的日期与结论，未保留的细节见 git 历史。

## 判断标签

| 标签 | 含义 |
| --- | --- |
| `ORIGINAL` | 本仓独立设计、实现 |
| `THIRD_PARTY` | 来自第三方项目或库 |
| `THIRD_PARTY_MODIFIED` | 基于第三方源码改编 |
| `REWRITE` | 参考旧实现重新设计 |
| `UNKNOWN` | 来源待确认 |

## 已确认内容

- 「露露机」产品名称与整体产品方向：`ORIGINAL`
- 手机桌面式 AI 伴侣体验：`ORIGINAL`
- 角色长期记忆、关系连续性、责任与承诺清单：`ORIGINAL`
- 主动来电、陪伴电话体验与主动联系规则：`ORIGINAL`
- 旧仓库 RikkaHub / OrangeChat 基础聊天骨架：`THIRD_PARTY`，不直接搬入
- 旧仓库聊天、供应商、渲染与工具代码：`UNKNOWN` / `THIRD_PARTY`，默认不复制

## 番茂钟配色

- `CLOUD`：云雾原版
- `MIDNIGHT`：深夜墨蓝
- 颜色值以代码中的 `focusPalette` 为准。

## 各批来源记录

- 2026-11-30 Horon：组合条件、召回情境、自主进化，`ORIGINAL` 设计参考，未复制源码。
- 2026-11-28 Live2D RAR 导入：libarchive-android v1.1.6（Apache-2.0）。
- 2026-11-25 PhoneGo：导航图、重放与 Android 操作能力（MIT）。
- 2026-11-25 PhoneGo / PhoneCLI：导航路径经验复用，`ORIGINAL`。
- 2026-11-18 统一网页世界：新增 Kenney 美术图库，`THIRD_PARTY`（CC0）。
- 2026-11-18 Mika：通用首次点击与独立屏定向触摸（Apache-2.0）。
- 2026-11-17 后台静止页非消耗读取：`ORIGINAL`。
- 2026-11-17 Kenney Tiny 统一风格游戏素材：`THIRD_PARTY`（CC0）。
- 2026-11-12 Mika AppSwitch 窗口归属适配：`THIRD_PARTY_MODIFIED`。
- 2026-11-12 Mika ScreenDiagnosis 页面诊断：`THIRD_PARTY_MODIFIED`。
- 2026-11-12 Mika InterfaceDiff 语义匹配：`THIRD_PARTY_MODIFIED`。
- 2026-11-12 Mika FrameMath 算法接入：`THIRD_PARTY_MODIFIED`。
- 2026-11-12 Mika 后台屏操作算法移植：`THIRD_PARTY_MODIFIED`。
- 2026-10-30 digital-life-core 融合第二批：`ORIGINAL`，未复制代码。
- 2026-10-30 digital-life-core 主动唤醒与真相复核：`ORIGINAL`。
- 2026-10-30 合作游戏沉浸场景与营地原画：`ORIGINAL`，ImageGen 原创插画。
- 2026-10-26 独立表达路由与 Jev 多方向参考：`ORIGINAL`。
- 2026-10-26 数字生命清单第二批局部吸收：`ORIGINAL`。
- 2026-10-26 数字生命第三批 · 视觉证据时序：`ORIGINAL`。
- 2026-10-26 数字生命研究清单机制对照：`ORIGINAL`。
- 2026-10-25 AstrBot Agent 架构经验对照：仅参考思路。
- 2026-10-22 ears 声学线索：`ORIGINAL`，未复制算法。
- 2026-10-22 本地 Whisper Tiny / Base：whisper.cpp v1.9.4（MIT）。
- 2026-10-17 小红书自主搜索与哄睡气声：`REWRITE`。

## 原则

- 不因“改了很多”就自动取得原代码的完整归属。
- 产品需求、交互规则和用户自己的内容，可以作为新实现的依据。
- 无法确认来源时，宁可重新实现，也不模糊处理。
