# 2026-11-29：迷雾摸金六件宝物插画

- `preview/arcade/art/relic-treasures.webp` 为本项目生成并经用户确认的六件宝物图鉴，由获批 PNG 编码为 WebP。开箱、背包和藏宝馆按固定图集坐标读取，无运行时外部图片请求。

## 2026-11-28：Live2D RAR 导入

- 第三方依赖：[libarchive-android v1.1.6](https://github.com/zhanghai/libarchive-android/tree/v1.1.6)，Apache-2.0 Java/JNI 封装及其上游 libarchive（BSD 等许可证），通过 Maven Central 的预编译 Android AAR 引入。仅在实际导入 RAR 时初始化；ZIP 仍走系统解压器。Lulu 自行实现格式识别、目录与资源预算校验，不上传皮套、不新增模型调用。加密或分卷 RAR 不在本次验收范围。

## 2026-11-25：PhoneGo 导航图、重放及 Android 操作能力整合

- 上游 [HKUDS/PhoneGo](https://github.com/HKUDS/PhoneGo) `869621c0f0a5c75f96e393b81c41c8346e707b73`，MIT 原始版权与许可随 APK 的 `assets/licenses/PhoneGo_LICENSE.txt` 保留。参考 `phoneagent/core/app_map.py`（选中页签与相对路径）、`phoneagent/core/macro.py`（语义步骤和页面校验）、`phoneagent/build_map.py` 与 `docs/map-building.md`（页面探索和逐步保存），以及 `PhoneAgentAccessibilityService.kt`（节点滚动、SET_TEXT）、`AgentService.kt`（HyperOS 有时限唤醒）。
- Lulu 原生适配：以本角色已有 ToolRouter/SharedExperienceTimeline 真实回执为边，普通安全语义点击和 navigate 实际页面变化增量学习；按当前页面和包名编译相对路径，逐步核实当前真实控件及前后页面；失败边不重放，用户撤回/跨角色隔离沿用既有证据规则。精确节点滚动与编辑框聚焦输入进入现有独立屏，保留读回/权限/支付门禁。新增任务期有时限唤醒锁，STOP/结束释放；不增加收费模型。
- 有意不搬用上游首次模糊匹配、旧坐标兜底、强制停止其他 App、主屏镜像回退、自动读取/记录系统配对码、单独 Python/HTTP Agent 与批量盲点式爬取：这些会与独立屏隔离、原人物、隐私或真实回执冲突。现有本机 ADB TLS/mDNS、真实尺寸、独立焦点、输入和窗口校验继续使用；无障碍空树页面仍依赖已有视觉执行。图为按使用增量推导的有界工作集，不等于已完成任意 App 全量爬图或真机兼容性验证。

## 2026-11-25：PhoneGo / PhoneCLI 导航路径经验复用（ORIGINAL，设计参考）

- 参考 [HKUDS/PhoneGo](https://github.com/HKUDS/PhoneGo) 快照 `869621c0f0a5c75f96e393b81c41c8346e707b73`（MIT），`phoneagent/core/app_map.py`、`phoneagent/core/macro.py` 的已知路径复用和未知现场重新探索思路。此次为 Lulu 原生 Kotlin 独立适配，未复制上游 Python 源码或引入第二个 Agent。
- 仅从本角色已验证的独立屏导航回执召回候选，复用现有逐步验证的 navigate；失败、撤回、未核实步骤不作为可复用成功。旧坐标、快照及请求 ID 不复用；不新增模型轮次。
- 全工具的主观经验保留在原学习账本，新增具体操作类型与不同工具的有界提醒。完整地图编译、PhoneGo 安卓底层移植、CI/真机验证仍需分别完成。

## 2026-11-18：统一网页世界新增 Kenney 美术图库（CC0 / THIRD_PARTY）

- 本轮仅用于 `preview/worlds.html` 预览阶段。正式 Android 原生场景、角色/武器/珍宝规则与正式存档 **未**因本轮替换。代码 `world-joystick.js`、`world-art-catalog.js`、`worlds.js` 的场景接线为 Lulu 原创，第三方 PNG 仍归 Kenney CC0。
- 大图集 `preview/assets/kenney-roguelike-rpg.png`：Kenney Roguelike/RPG Pack（官方 https://kenney.nl/assets/roguelike-rpg-pack），从 `superdevgit/MobileRPG/roguelikeSheet_transparent.png` 未改字节迁入，SHA-1 `79b13326ceb8557a98b2b78aa5e8e7b9269f6693`。
- 模块化角色 `preview/assets/kenney-roguelike-characters.png`：Kenney Roguelike Characters（官方 https://kenney.nl/assets/roguelike-characters），从 `Two-Weeks-Team/openClawWorld` 的 `characters/characters_spritesheet_rgba.png` 原图迁入，SHA-1 `d610bbc5a252ae6974b304d6adbbb236f6f8efcc`。
- 室内 `preview/assets/kenney-roguelike-interior.png`：Kenney Roguelike Indoors（官方 https://kenney.nl/assets/roguelike-indoors），从同一源仓 `interior/interior_tilemap.png` 原图迁入，SHA-1 `af5bd7f5dc6894f844b29092ec826ce4ffd9b055`。
- 城市 `preview/assets/kenney-roguelike-city.png`：Kenney Roguelike Modern City（官方 https://kenney.nl/assets/roguelike-modern-city），从同一源仓 `tiles/city_tilemap.png` 原图迁入，SHA-1 `38df8833fcbf919435cb82b4da441ea0d210ecc4`。
- 上游索引 `Two-Weeks-Team/openClawWorld/packages/client/public/assets/kenney/ASSET_MAP.md` 明示这些图集来自 Kenney All-in-1 3.3.0、CC0、16px 主网格；Roguelike 图集采用 1px 贴图间距。每张实际图片使用时按图集像素矩形切分，不从外站运行时抓取用户不可核对的素材。
- 配套 UI 验收：原有四方向点击按钮已替换为圆形可拖动触控摇杆；死区与主轴判定参考正式 `GameSceneDeck.kt::gameJoystickDirection`，网页独立夹具验证而非 Android 已验。已索引的 40 个 sprite 样本供视觉选材；七档独立珍宝美术与大量动作帧尚未齐，不能算完整游戏美术完成。
- 详表见 `preview/WORLD_ASSETS.md`，保留原始 Kenney CC0 权利声明，不把第三方图像标作原创。

## 2026-11-18：Mika 通用首次点击与独立屏定向触摸

- 实际参照 `wangzan101/Mika` 快照 `84cbb1d2e4b9793c8026b23c72cffda09d13e6aa`，Apache-2.0。核心文件：`core/.../uistate/tools/Tap.kt`、`TextTools.kt`、`app/.../a11y/AndroidScreen.kt`、`ClickFallback.kt` 和 `app/.../shell/ShellService.kt` 的injectTap/injectTo。outward用于限制重复通道，不是一律禁止首次普通社交点击。
- **THIRD_PARTY_MODIFIED**：`LuluShellTouchInput.kt` 的MotionEvent与目标UID注入基于上述ShellService；保留作者、原始链接及既有Apache LICENSE/NOTICE。Lulu只接受自身创建的独立display与当前核实目标UID；一次DOWN/UP或取消，不使用主屏/任意shell命令fallback。原 `LuluShellTextInput.injectTargeted` 由KeyEvent参数泛化为InputEvent供同一受限通道复用。
- **ORIGINAL**：`LuluPhoneInteractionPolicy`、`LuluVisualTargetFrame`、同一人物原执行器/事实输入/快照衔接及其测试为本仓独立实现；视觉aHash容差参考Mika Locator的64位/8位变更阈值，额外比对亮度并聚焦目标区域。没有复制Mika独立AgentLoop/人格、提示词或新增独立视觉模型；不以编译代替真机验收。

## 2026-11-17：后台静止页非消耗读取

- ORIGINAL：`LuluDisplayFrameBuffer` 及回归为独立实现，对原 Mika 改编 helper 作局部修复。参考 Mika `AgentDisplay.kt` 的保留最新渲染图及原始生产时间戳原则，来源：https://github.com/wangzan101/Mika/blob/71e00f50adea9c87243958d7486112ae6a5d764a/app/src/main/java/com/wangzan101/mika/cap/phone/display/AgentDisplay.kt （Apache-2.0）。未复制其完整后台线程、StateFlow 或 agent 调度。
- 原有 Mika/scrcpy 的署名与许可继续保留；原尺寸本机 OCR 不添加服务或收费模型。静止页可重复读不等于动作已发生，跨应用、黑帧、停止与发送新帧验证继续隔离。

## 2026-11-17：Kenney Tiny 统一风格游戏素材（CC0 / THIRD_PARTY）

- 官方：[Tiny Town](https://kenney.nl/assets/tiny-town)、[Tiny Dungeon](https://kenney.nl/assets/tiny-dungeon)，作者 Kenney；CC0 1.0 Universal。原始图集来自仓库 `Two-Weeks-Team/openClawWorld`、`giobi/sgravoquest-assets` 的 Kenney CC0 分发版；具体路径与映射见 `preview/ASSET_ORIGINS.md`。
- **当前仅是浏览器原型**：`preview/worlds.html`、`world-core.js`、`worlds.js` 复用移动、碰撞、素材图集和镜头；Android 仍使用正式 Compose/Canvas Kotlin。不能以本次网页素材提交冒充真正 App 同源、角色 AI、原游戏玩法或真机验通；不得覆盖原存档。来源标签：PNG 为 THIRD_PARTY（CC0），Lulu 场景配置/渲染控制为 ORIGINAL。

## 2026-11-12：Mika AppSwitch 窗口归属适配与正文误报修复

- 上游 `wangzan101/Mika/app/src/main/java/com/wangzan101/mika/cap/phone/a11y/AppSwitch.kt`（Apache-2.0, Copyright 2026 wangzan101）直接移植、改名为 `LuluMikaAppSwitch.kt`，来源标签 **THIRD_PARTY_MODIFIED**；原项目 LICENSE/NOTICE 已随 APK 附带。
- 新增 Lulu 原生 `LuluVirtualWindowPolicy`（**ORIGINAL**）：仅用实际虚拟 display 最上层窗口类型和包名对接 Mika AppSwitch 分类，绝不猜跨 App 同任务关系、绝不自动搬运或抢占主人主屏；区分 target/system_dialog/other_app/unknown 并返回真实暂停回执。
- 修正上一批 Mika ScreenDiagnosis 的错误输入：不再把整篇笔记正文中的“验证码、立即支付”等普通词句传入安全接管分类，而是通过 `LuluVirtualHumanGate`（**ORIGINAL**）提取可见、短且可交互的安全控件及真实密码节点；保留支付/验证码接管和未知界面止损。加入 `LuluVirtualWindowPolicyTest`、`LuluVirtualHumanGateTest`。
- 继续采用 Mika ClickFallback 的副作用原则，新增本机 `LuluPhoneRepeatGuard`（**ORIGINAL**，没有复制源码）拦截上一轮已接受、效果未知且未重新观察的相同点击/滑动/提交；仍由原本人格模型选其他操作，未加入第二 Agent。相关测试 `LuluPhoneRepeatGuardTest`。
- 验收边界：新增源码与 JVM 夹具并不代表 APK 或 Redmi 真机已通过；须在同一 SHA 核 GitHub Actions、读屏和完整搜索→阅读→分享回执。主屏未获授权绝不能自动迁移应用任务。

## 2026-11-12：Mika ScreenDiagnosis 页面诊断直接移植（Apache-2.0）

- **来源**：Mika `core/uistate/ScreenDiagnosis.kt` 和对应 `ScreenDiagnosisTest.kt`，上游快照 `106535545bfefa150e24276c6301238398ca5f88`，Copyright 2026 wangzan101。**标签：THIRD_PARTY_MODIFIED**，在 `LuluMikaScreenDiagnosis.kt`、`LuluMikaScreenDiagnosisTest.kt` 保留文件头声明。
- **实装**：从 Lulu 当前角色拥有的独立后台 display 和目标 App 读取非密码控件属性和屏上文字；遇到验证码/密码/支付安全校验、跨 App/系统窗口切换，返回 `waiting_user` 且不把危险截图送进模型，`LuluBackgroundPhoneContinuation` 接到该回执后停止盲试并报告。复用 ToolRouter 的权限、持久回执、授权及独立屏隔离。不把登录页面伪装为搜索成功；未知窗口需要人确认，程序不自行输入密码/验证码。
- **验收**：Mika 原 JVM 测试已移植，但实际执行结果、APK 和 Redmi 真机仍按最新 Actions SHA 核查；没有实测前不得宣称屏幕诊断全覆盖。

## 2026-11-12：Mika InterfaceDiff 精确语义匹配改进

- 上游参考：Mika `core/uistate/ActionEffect.kt` 中按控件语义/几何分层配对的 `InterfaceDiff.between`，Apache-2.0、Copyright 2026 wangzan101。
- 本轮在已适配的 `LuluMikaInterfaceUpdate.kt` 内改进纯 Kotlin diff，跨两次读屏不再依据临时 `e1/e2` 编号假定是同一按钮；先按名称/资源 ID/坐标精确配对，再识别挪动/文本变化，保证新增、移除及局部变化的事实标签不因重新编号而虚增。Lulu 特化改动标为 THIRD_PARTY_MODIFIED；新增两条实际反例回归测试。
- 此差异仅是送给同一角色的观察摘要，不能让旧控件 ref 复活，也不能证明搜索或浏览目标已完成；真正点击仍由独立屏最新 `screenSnapshotId` 验证。真机待验。

## 2026-11-12：Mika FrameMath 原算法接入实际后台屏与滑动回执

- 上游：`wangzan101/Mika` @ `106535545bfefa150e24276c6301238398ca5f88`，Apache-2.0，`FrameMath.kt` 原算法此前已移植到 `LuluMikaFrameMath.kt`（THIRD_PARTY_MODIFIED），随 APK 保留 LICENSE/NOTICE。
- 本轮 `LuluShellDisplayMain` 将其 `isBlack` 真正用于独立虚拟显示真实像素，拒绝把全黑帧作为可读图片转交角色；可访问目标 App 控件树仍可作为降级事实，不能擅自取用户主屏替代。`LuluVirtualFrameSafety` 及测试为 Lulu 原创适配。
- `LuluVirtualScrollOutcome` 与 JVM 测试为 Lulu 原创，参考 Mika `ActionEffect`、`WheelOutcome` 事实/副作用分离思路，不复制其模型调度或第二角色；正式执行器回传可见进展等级并由已有续行引擎限制反复无效滑动。
- 源码、自动测试、APK 和真实 Redmi/XHS 体验各层验收分开，不因存在新算法或 CI 绿色声称实际手机已通。

## 2026-11-12：Mika 安卓后台屏操作算法直接移植（Apache-2.0）

- **上游及版本**：[wangzan101/Mika](https://github.com/wangzan101/Mika) main `106535545bfefa150e24276c6301238398ca5f88`；作者在上游 NOTICE 中标注 `Copyright 2026 wangzan101`；许可证为 Apache License 2.0。
- **来源标签：THIRD_PARTY_MODIFIED（非原创）**：从 Mika 的 `cap/phone/a11y/ClickFallback.kt`、`ChangeWait.kt`、`cap/phone/display/FrameMath.kt`、`core/uistate/Hant.kt` 和 `Accuracy.kt` 提取/适配纯 Kotlin 算法，分别放入 `LuluMikaClickFallback.kt`、`LuluMikaChangeWait.kt`、`LuluMikaFrameMath.kt`、`LuluMikaHant.kt`、`LuluMikaTextAccuracy.kt`。修改包括包名、Lulu 不可逆操作门禁、Lulu 现有的独立屏/角色隔离接口、以及不用额外付费模型调用的 UI 变化等待。绝不将改编后的文件标作 Lulu 原创。
- **测试**：从 Mika 原 `ClickFallbackTest`、`ChangeWaitTest`、`FrameMathTest` 改名/适配并保留相应署名；为 Lulu 输入场景新增 `LuluMikaTextAccuracyTest`。Apache 完整 LICENSE 和 NOTICE 均随 APK 放在 `app/src/main/assets/licenses/Mika_LICENSE.txt` 和 `Mika_NOTICE.txt`，源码归属此条及各移植文件顶部注明。
- **正式接入**：`LuluAccessibilityService` 获取独立屏真实宽高，以 Mika 小范围安全控件算法选择单次 ACTION_CLICK；`LuluBackgroundPhoneSession` 用 Mika ChangeWait 等待真正的可见 UI 变化、用 typeAndVerify 有界核验搜索输入。一个动作不重复执行已可能产生副作用的点击；中文输入不侵入系统剪贴板。角色自己的 ToolRouter、权限、心事及人格不被替换。
- **后续第二批**：参照 Mika `core/uistate/InterfaceUpdate.kt` 的局部界面差异回传思路，新增 `LuluMikaInterfaceUpdate.kt`（THIRD_PARTY_MODIFIED / 独立适配 Lulu 的 `JSONObject` 回执与纯 Kotlin UI 节点）。`LuluBackgroundPhoneContinuation` 对收费模型输入只保留必要设备回执，省略已单独整理的重复控件 JSON；相同的 `visibleText` 标记 unchanged，屏幕差异只作为事实供原角色判断，不判定业务完成。原始工具回执与完整控件表仍保留在 `ToolRouter`，绝不改写历史证据。
- **不复制**：Mika 的完整 AndroidScreen/AgentLoop、全局工具权限、聊天人格、共享任务中心和与本机权限无关的内容。原有独立屏所有权与权限仍以 Lulu 为准。实机和 Actions 证据单独核实，不用许可证或测试移植掩盖真机未验通。

## 2026-10-30：digital-life-core 融合第二批（工具／注意力／诊断）

- **参考**：https://github.com/mashangshui/digital-life-core ，`main` 快照 `02fdd9383314dd84705775e13c68963286301f4c`，原仓库 `package.json` 标注 MIT。
- **来源标签：ORIGINAL**。依据权限内工具隔离、情绪注意力、状态可追溯的一般设计理念，在 Lulu1 原生 Kotlin 架构上独立开发。没有复制对方 TypeScript/README 代码、提示词、UI、生命状态参数、模型、图片、字体或任何资产；没有新增 DSH/Node 依赖。
- **具体修改**：`ToolRouter.kt` 将已保存执行 ID 冲突/失效来源统一进入既有拒绝回执；`RelevantMemoryRecall.kt` 为同一角色当前情绪的同源、已相关记忆增加有界只读排序；`CharacterLifeDiagnostics.kt` 及 `CompanionPresenceDialog.kt` 用现有真实目标、决策与运行记录呈现状态。相关回归测试在 `CharacterUnfinishedActionContextTest.kt`、`MemoryAffectAttentionTest.kt`、`CharacterLifeDiagnosticsTest.kt`。
- **不采用**：独立 Gaps/激素记账、自动将失败映射成愤怒、非受控自写代码器官、每轮多次付费分析、绕过用户授权或 VPN 的网络策略。详细实现范围、局限见 `docs/architecture/DIGITAL_LIFE_RESEARCH_ADOPTION.md`。
- **验证**：代码提交、静态核查、JVM 回归实际运行、GitHub APK 构建、Android 真机体验是不同等级；未取得的测试结果不可填写为通过。


## 2026-10-30：digital-life-core 的主动唤醒与真相复核思路

- **参考项目**：`mashangshui/digital-life-core`，默认分支快照 `02fdd9383314dd84705775e13c68963286301f4c`。源仓库 `package.json` 标注 MIT，来源：https://github.com/mashangshui/digital-life-core 。
- **标签**：ORIGINAL（根据一般系统设计原则独立修订原 Kotlin 实现），不是 THIRD_PARTY 代码移植。本仓未复制第三方源码、配置、模型、提示词或资源，没有新增 DSH 运行依赖。
- **实际修改**：`CharacterMotiveReview.kt` 的原有按计划指纹的 WorkManager 复核、忽略已错过计划的标记；`CharacterInnerLifeStore.kt` 延续已有权威 `motives` 和下一次复查机会；`ProactivePerceptionRuntime.kt` 对被其他事件抢占的非决定返回独立标记、禁止把早退记成目标已复查。相关测试在 `CharacterMotiveReviewTest.kt`。
- **暂不采用**：第二套 Gaps 账本、程序自动对目标意义打分、激素阈值强行控制行为、任意 TypeScript 自编译器官和重复付费决策调用。其余分阶段取舍见 `docs/architecture/DIGITAL_LIFE_RESEARCH_ADOPTION.md`。
- **验证边界**：需要项目原生 JVM/Android 自动测试、APK 构建及真实手机跨场景观测。代码修改与静态审查不代表这些验证已完成。

## 2026-10-25：AstrBot Agent 架构经验对照

- 参考：https://github.com/AstrBotDevs/AstrBot （AGPL-3.0）。
- 阅读了事件总线、管道调度、ToolLoopAgentRunner、Cron 唤醒和插件管理的公开源码，用于理解事件驱动、工具结果回流、能力状态与执行诊断的职责分工。
- 露露机本轮修改仅复用已有 Kotlin `ToolRouter`、`ProactivePerceptionScheduler`、`CapabilityRegistry`、`CharacterDevelopmentRuntime` 和感知检查点机制，独立实现已退役能力拦截、归因、generation 竞态防护与 SQLite 精确去重；**未复制 AstrBot Python 源码或移植其插件资产**。
- AstrBot 的通用 Agent 人设、会话调度与露露机持续人格/内心/成长不等价，未用第三方通用人格替代露露机人物因果契约。若未来复制/改编任何 AGPL 代码，需在引入前另行审查许可证义务。

## 2026-10-22：ears 思路借鉴 · 本机客观声学线索

- 参考：https://github.com/eveacla11/ears ，MIT；**独立 Kotlin 实现**，未复制 Python 算法、模型或项目文件。
- 只在现有 16 kHz PCM 电话转写链中计算本轮录音电平、部分可估计基频、强度起伏及可能停顿。无需新增网络服务、识别模型或收费情绪分类调用。
- 仅在提供商返回非空且经电话防回声门禁接受的语音识别文本时，将即时声学提示加入同一角色模型的本轮 turnContext。原始用户文本与存储的电话消息不拼接技术文字，不创建长期情绪或声纹记录。
- Scribe Realtime 复用 onFrame；本地 Whisper、Groq、MiniMax、Scribe v2 使用 STT 同一录音分块。Android 系统 SpeechRecognizer 不提供本应用 PCM，此版不在该线路假造分析结果。
- 声学量受录音增益/环境噪声影响，不代表主人的主观情绪、身份或真实语速。过短、静音或识别失败不产生额外角色发言。开关在通话语音设置，下一通电话生效。
- 真机收音、耳机/扬声器回声、低声与嘈杂环境需要 APK 验收。

## 2026-10-22：本地 Whisper Tiny / Base 离线识别

- 目标：替换设置页旧 Android `SpeechRecognizer` 普通通话输入，保留云端 Groq / MiniMax / ElevenLabs 作为显式手选方案。
- 源码：JNI 绑定、Kotlin 模型安装管理和 UI 为露露机独立实现。上游原生引擎通过 CMake `FetchContent` 构建固定 `ggml-org/whisper.cpp` 版本 `v1.9.4`，遵守其 MIT 许可；源代码与原始许可见 <https://github.com/ggml-org/whisper.cpp/tree/v1.9.4>。
- 模型：Tiny 和 Base 均为多语言 ggml 权重，按需从 <https://huggingface.co/ggerganov/whisper.cpp> 直接下载到应用私有目录；不内置模型权重；不强制用户购买云端转写。
- 路由：旧 `system` 设置迁移到 `local`；每通电话读取一次所选 Tiny/Base；本地缺失模型时提示安装，不回退收费 ASR。16 kHz PCM 沿用原 `CallAudioInput` 自然停顿分段，后续上下文、角色人格、ElevenLabs TTS 路线不变。
- 验收边界：需以 GitHub Actions 完整 APK 构建核对 CMake / NDK 链路，并在 Android ARM64 真机验证模型下载、中文转写、延迟、耗电、回声与打断；静态接线不代表以上测试已通过。

## 2026-10-26 数字生命研究清单的机制对照

- 本批为原 Kotlin 架构上的独立实现，未复制第三方代码、提示词、权重或资产，未新增运行依赖。
- 研究 SocioMind 默认分支 `135e266990df31cfbb207a76affa505cadc773a5`（Apache-2.0）的心理层级、短长期动机及事件后的主观延续；只采用同一人物状态的连续性思想，不采用强制情绪变化、额外量表生成调用和独立 Python 心理 Store。
- 参考 M2-her 官方多轮角色对话文档的语境与表达一致性；参考 Reconsider 陪伴记忆研究的“何时、怎样提起过去”问题，采用原调用内可选择的回忆使用指导，未复制论文程序或宣称实测达到其效果。
- 实际改动、逐项不采用的理由和来源见 `docs/architecture/DIGITAL_LIFE_RESEARCH_ADOPTION.md`。原始研究入口：https://github.com/AlanJiang98/DLP-SocioMind 、https://platform.minimax.io/docs/guides/text-chat 、https://arxiv.org/abs/2610.09470 。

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

## 番茄钟配色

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
