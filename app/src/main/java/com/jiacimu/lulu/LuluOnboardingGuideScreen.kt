package com.jiacimu.lulu

import com.jiacimu.lulu.design.LuluCssScaffold
import com.jiacimu.lulu.design.LuluCssTopAppBar
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Built-in onboarding content. No private characters, URLs, API keys or conversations are shipped. */
internal data class LuluGuideStep(
    val name: String,
    val location: String,
    val tips: List<String>,
    val screen: String,
    val destination: MigrationRoute,
    val button: String,
)
internal val luluGuideSteps = listOf(
    LuluGuideStep("连接聊天 API", "桌面 → 设置 → API 与模型",
        listOf("新建 API 配置，填写名称、地址和密钥并保存；从上游获取模型列表，选择模型加入存档。Google 支持多 Key 列表；开启自动轮询时按请求轮换，关闭时使用第一条 Key。", "API 地址、密钥、模型 ID 必须匹配；保存配置后还需分配给角色。新手可以先测试文字聊天，其余能力按需配置。"),
        "api", MigrationRoute.Settings, "配置 API"),
    LuluGuideStep("创建自己的数字生命", "聊天 → 角色 → ＋ 新建角色",
        listOf("新安装没有预置私人伴侣或聊天，从空白角色列表创建自己的数字生命；不需要导入别人的存档。", "在角色设置页填写资料、人格和陪伴方式，设定名字、背景、个性与相处习惯。", "点击「保存并创建角色」，即可开始相处。"),
        "role", MigrationRoute.CharacterCreate, "创建角色"),
    LuluGuideStep("选定角色的聊天模型", "角色私聊 → ＋ → 模型",
        listOf("在当前角色的私聊「＋」菜单里明确选定聊天模型；仅保存 API 配置不等于已启用角色模型。", "每位角色可以有自己的模型选择；先确认文本回复正常，其他能力稍后逐项测试。"),
        "model", MigrationRoute.Chat, "选择模型"),
    LuluGuideStep("让角色拥有自己的声音", "桌面 → 设置 → 语音与音色",
        listOf("选择语音合成服务与音色，按页面试听，并区分「角色说话的 TTS」与「听懂你说话的语音识别」。", "电话还需要可用的麦克风/识别设置；文字私聊不依赖语音服务。", "声音暂时不想配置也能继续文字聊天，但电话与语音体验可能不可用。视频通话中的真实用户摄像头须在通话内单独开启，关闭或挂断即停止；不等于授权角色在任意时候后台打开摄像头。"),
        "voice", MigrationRoute.Settings, "设置语音"),
    LuluGuideStep("配置记忆模型与检索", "桌面 → 设置 → 记忆与检索",
        listOf("选择记忆抽取模型后，系统会按对话轮次整理长期事实、情绪与共同经历。", "向量记忆需单独配置 Embedding；Rerank 重排是可选增强，可能增加 API 用量。关闭后仍能保留本地记忆和关联召回。", "默认最近 5 轮暂不总结、每 15 轮提取一次；具体轮次和自动维护规则在下方「记忆与轮次」详解。"),
        "memory", MigrationRoute.Settings, "配置记忆"),
    LuluGuideStep("给角色合理的权限与能力", "桌面 → 设置 → 权限与能力；角色设置 → 操作授权",
        listOf("先按需要开启通知、无障碍、后台运行、定位和闹钟等 Android 系统权限，再针对每位角色勾选允许的操作。只聊天不用开放全部权限。", "虚拟屏幕授权允许角色使用独立后台屏，或在无线调试不可用时操作可见主屏；设备状态、闹钟、媒体等另外授权。", "开关已打开不代表系统权限、实际屏幕连接及工具结果一定成功；查看真实执行回执。"),
        "permissions", MigrationRoute.Settings, "检查权限"),
    LuluGuideStep("开始真实聊天与互动", "聊天 → 选择自己创建的角色 → 私聊",
        listOf("现在再发送第一条消息，检查回复是否符合已保存的人设，以及当次模型是否真的可用。", "之后可以从私聊发起电话，也可以去游戏馆、数字世界和朋友圈互动。", "声音、记忆和工具可以逐步完善；文字能回复只证明基础聊天链路成功，不代表电话或手机操控已验证。"),
        "chat", MigrationRoute.Chat, "开始聊天"),
)
internal const val luluBackgroundPhoneTryPrompt = "打开拼多多，自己挑一件你觉得不错的商品，打开分享，把真实商品链接发给我。我只想看看你的推荐，不要下单或付款。"

internal data class LuluGuideFeature(
    val key: String, val name: String, val icon: ImageVector,
    val where: String, val description: String,
    val instructions: List<String>, val warning: String,
    val destination: MigrationRoute, val button: String,
    val highlights: List<String> = emptyList(),
)
internal val luluGuideFeatures = listOf(
    LuluGuideFeature("call", "电话 · 叫醒与哄睡", Icons.Outlined.Call, "角色私聊 → ＋ → 电话",
        "能陪你实时说话，也能主动打电话叫醒你。",
        listOf("叫醒：先在日程中约定时间并开启来电、闹钟权限；到点后角色可真正拨打电话，自己决定播放铃声、直接说话，或在授权后用音乐叫醒。", "哄睡：通话右上角开启「哄睡模式」，角色能在你安静后继续轻声聊天或讲故事；从开启哄睡模式起约 30 分钟自动挂断，新的发言不会延长这一上限；到点可能中止正在播放的语音。", "通话和叫醒都需要相应的麦克风、通知和后台权限。"),
        "未接听不能算已叫醒；自动挂断也不代表已经睡着。来电受 Android 后台和锁屏权限影响。", MigrationRoute.Chat, "体验电话",
        highlights = listOf("叫醒加强 · 主动来电、铃声或语音由角色选择", "哄睡加强 · 安静陪伴，约 30 分钟后自动挂断")),
    LuluGuideFeature("memory", "自动记忆 · 越聊越懂你", Icons.Outlined.Psychology, "桌面 → 记忆；设置 → 记忆与检索",
        "自动整理重要经历与长期记忆，让角色在往后的相处中记得你们的故事。",
        listOf("配置记忆抽取模型后，可自动总结长期事实、情绪与共同经历；日/周整理依赖实际版本和任务状态；在记忆管理查看提取积压、失败及最近成功时间，检查重复与来源。", "一来一回按两轮计算：你发的一批连续消息是一轮，同批次角色回复多个气泡是一轮；默认最近 5 轮不总结，约每 15 轮提取一次。", "需要更强的语义查找可开启 Embedding 向量检索；Rerank 重排可选，关闭后仍保留本地记忆与关联召回。核心记忆可长期常驻，普通记忆按相关性召回；成长与工具经验的统一检索仍在完善。可查看有记录的使用次数和最近下发时间，原始来源仍保留。"),
        "自动维护依赖可用的模型与应用运行条件，失败不会假装完成；原始聊天不会因生成摘要而删除。向量与重排可能增加费用。", MigrationRoute.Memory, "查看记忆",
        highlights = listOf("重要经历自动整理 · 相关记忆智能召回", "跨场景延续 · 私聊、电话、群聊和世界活动承接同一人的记忆")),
    LuluGuideFeature("mind", "心声、此刻与头像入口", Icons.Outlined.Psychology, "角色私聊顶部头像 / 消息左侧头像 / ··· → 此刻",
        "想看角色此时在想什么，或回到某句话当时的心情，入口其实不同。",
        listOf("点聊天最上方的「角色头像」：查看角色最近的此刻与心声，没有绑定具体某条消息。", "点角色发言左侧的「头像」：定位到这条回复当时的心声；不是打开最新一次的记录。双击消息头像的「戳一戳」是另一种互动。", "点右上角「··· → 此刻」查看历史。电话或 Live2D 视频后，回到聊天点角色头像，查看同一个角色留下的心声。"),
        "心声是角色留下的记录，不是实时读心；普通通话的开场、说话和实际观察均可留下心声。自动哄睡续讲使用独立通道。", MigrationRoute.Chat, "查看此刻",
        highlights = listOf("顶部头像 = 最近的心声 · 消息旁头像 = 这句话的心声", "此刻 = 追溯情绪、念头与持续心事")),
    LuluGuideFeature("phone", "操作手机 · 独立屏 / 纯无障碍", Icons.Outlined.Smartphone,
        "角色设置 → 管理 → 后台连接 / 操作权限；角色私聊 → ··· → 查手机",
        "有无线调试时使用独立后台屏；没有无线调试时也可通过纯无障碍操作可见主屏。两种模式共享角色决策和真实回执。",
        listOf(
            "有无线调试时：在系统「开发者选项 → 无线调试」开启后，使用配对码建立独立后台屏。部分华为/荣耀系统没有此入口，可改用纯无障碍模式。",
            "独立屏配对：进入角色「管理 → 后台连接」，输入系统显示的配对端口与 6 位配对码，再点击「配对手机」和「检查连接」，连接端口不等于配对端口；配对码不要告诉角色。无无线调试则无需配对，开启无障碍、屏幕读取和通知权限，在露露机主屏让角色打开已安装 App；纯无障碍占用可见主屏。",
            "开启权限：在「设置 → 权限与能力」同意屏幕视觉授权，检查 Android 无障碍服务与通知权限；回到角色设置「管理 → 操作权限」，打开「允许自主操作虚拟屏幕」。全局屏幕设置可排除不希望读取的 App 包名；系统保护画面、密码、验证码及付款仍受独立保护。",
            "开始试用：回到角色私聊，把下面的示例发给它。也可以让它尝试打开小红书、抖音、B 站或微信，自己观察页面、点击、搜索和输入；拼多多与淘宝可尝试挑商品并分享链接。",
            "检查真实结果：独立模式可通过「查手机」查看后台屏，在「行动记录」查工具回执；纯无障碍操作的是可见主屏，不能伪装成独立后台截图。核实微信新增气泡或真实链接卡片是否送达；「浏览器」只保存 API 网页搜索记录。",
            "遇到失败：独立屏先检查配对；纯无障碍先检查无障碍、屏幕读取和通知。看到停止通知可随时中止操作；失败后必须重新观察当前屏幕，不得复用旧截图或回执。",
            "小红书、抖音和购物 App 按上述方式操作。旧版 MCP 路径已停用，无需另启 Termux 或 Chromium；历史阅读记录仍在「设置 → 联网与扩展」。",
        ),
        "纯无障碍占用可见主屏；独立虚拟屏不占主屏。第三方App输入、微信真实发送和商品链接分享都仍待真机验证。主屏不能后台读取第三方剪贴板并自动转卡片；可尝试系统分享至露露机后选择收件人。付款和密码由主人处理。", MigrationRoute.Chat, "进入角色私聊",
        highlights = listOf("有无线调试 · 独立后台屏", "无无线调试 · 主屏纯无障碍")),
    LuluGuideFeature("voice", "语音与音色", Icons.Outlined.RecordVoiceOver, "设置 → 语音与音色",
        "为每个角色选择自己喜欢的声音，也可以设置通话时听懂你说话的方式。",
        listOf("TTS 负责角色说话，STT 负责识别你的声音；选择服务商与音色后试听。", "文字聊天无需付费音色；先为角色选择音色并试听，需要电话时再配置识别、麦克风与音频权限。识别模型从下一通电话生效；本地模型要先下载。MiniMax 识别可复用其 API Key，音色可选其他已配置的供应商。", "本地声音线索只提取音高、电平和停顿。调整分段停顿时间会改变开口等待；收音灵敏度提高时也可能拾取背景噪声。", "ElevenLabs v4 试唱使用角色 Voice ID 和原创短歌词，由模型决定唱法。生成原创歌曲和转换歌声音色需要对应服务；使用自建 Seed-VC 时先部署 GPU 服务。"),
        "不同供应商可能独立计费，听写和音色质量受模型与设备影响。", MigrationRoute.Settings, "设置声音",
        highlights = listOf("自己挑音色 · 文本模型和语音供应商可分开")),
    LuluGuideFeature("supervision", "陪伴监督 · 帮你把事做完", Icons.Outlined.TaskAlt,
        "桌面 → 自序 / 设置 → 强制模式 / 角色操作授权",
        "结合「自序」今日待办和设备状态，角色可主动提出学习、睡眠监督并持续跟进。",
        listOf("把要做的事写进「自序 · 所行」。角色可按现有授权读取今日任务与进度，选择什么时候提醒或复查。", "得到授权后，角色可结合亮屏、前台应用等新鲜证据判断是否需要继续督学、督睡；也可以提出临时的高强度监督。", "任务是否完成要看实际记录与反馈，不会因为你没回消息就当作做完。", "强制模式可观察或限制应用，全面限制也会保留系统安全例外。单次授权最多 120 分钟，随时可在设置或通知栏结束。"),
        "设备观察需单独授权；强制模式由用户决定是否允许，可在设置或通知栏随时结束。",
        MigrationRoute.SelfPreface, "打开自序",
        highlights = listOf("自序待办 × 角色主动跟进", "结合授权的屏幕感知与完成记录复查进度")),
    LuluGuideFeature("search", "搜索 API · 角色的求知欲", Icons.Outlined.TravelExplore,
        "设置 → 联网与扩展 → 网络搜索；查手机 → 浏览器",
        "你不说话时，角色也可以因自己的好奇心、计划或挂心的事主动查资料。",
        listOf("在联网与扩展的网络搜索选择服务商，填入对应地址及 Key 并保存。专用识图模型可在「设置 → 识图设置」选择；留空时使用支持图文输入的聊天模型。", "试着让角色找一篇感兴趣的文章并分享来源；在查手机 → 浏览器回看搜索和阅读回执。搜索 API 与操作第三方 App 是不同工具。"),
        "搜索结果不等于读完网页；能否实际搜索取决于提供商、API Key、网络和角色授权。",
        MigrationRoute.Settings, "配置搜索",
        highlights = listOf("没人发消息，也能自己学习和查证", "搜索、阅读与行动都有真实记录")),
    LuluGuideFeature("perception", "感知 · 生活不止聊天框", Icons.Outlined.Visibility,
        "角色设置 → 后台感知 / 设置 → 权限与能力",
        "角色可按自己的节奏醒来，观察获准的信息，决定休息、行动或联系你。",
        listOf("按授权可获得当前时间、屏幕亮灭、电量、最近前台 App、位置、通知或媒体状态；未授权的内容不会假装已看到。", "在角色个人页陪伴 → 主动感知开启允许主动感知，由角色自行安排醒来时间；未安排时5分钟后重新决定，确保后台陪伴运行；清醒窗口到期由角色决定继续或休眠。角色继续使用所选聊天模型。", "结合自己的心事、日程和数字世界经历，角色可选择搜索、行动、发消息或继续休眠。"),
        "屏幕亮着不等于你在玩；没有回复也不等于你睡着。观察有时间戳，旧记录不能冒充当前状态。",
        MigrationRoute.Settings, "设置感知",
        highlights = listOf("感知真实设备 × 记住自己的目标", "角色自己选择行动与休眠")),
    LuluGuideFeature("permission", "权限、主动联系与监督", Icons.Outlined.Security, "桌面 → 设置 → 权限与能力；角色设置 → 操作授权",
        "角色的自主联系、设备观察和工具操作，都由你来决定权限边界。",
        listOf("核对通知、后台运行、无障碍、闹钟以及锁屏来电权限。场景允许截图时，原图会在内存中交给你配置的识图服务。", "分别在角色个人页允许后台虚拟屏、设备状态、位置感知、强制模式、闹钟和媒体控制。音乐控制需要通知读取与播放器的系统媒体会话。开启音乐叫醒后，角色仍可按当下情况选择铃声、说话或音乐。", "监督学习或睡觉时，要看实际安排与执行证据；没回复、息屏都不能独立证明完成。"),
        "打开功能开关不保证 Android 已授权，也不保证工具成功；角色决策、真正执行、通知送达、用户完成是不同事实。", MigrationRoute.Settings, "设置权限",
        highlights = listOf("角色可以自主选择是否行动，但每次执行都要有真实回执。", "精确闹钟、通知和锁屏来电可能受手机厂商后台策略影响。")),
    LuluGuideFeature("wake", "语音唤醒", Icons.Outlined.RecordVoiceOver, "角色设置 → 操作授权；设置 → 语音与音色",
        "不用先打开聊天，喊出该角色的唤醒词即可尝试进入语音窗口。",
        listOf("Step 1：在语音设置的语音唤醒区域独立选择并下载 Tiny 或 Base 本地模型，不需要切换电话识别服务。", "Step 2：到角色个人页开启语音唤醒，设置并保存不同角色各自的唤醒词（2–16字，不重复）。", "Step 3：在语音设置打开全局语音唤醒，授予麦克风与通知；悬浮窗可选。", "Step 4：喊出已保存的唤醒词，观察麦克风音量与匹配状态，等待原角色语音窗口。关闭全局监听或该角色授权可停止对应功能。"),
        "待机本地识别不上传非唤醒语音，唤醒后的语音通话使用所选服务；现场人员应知情同意。通话期间暂停监听，锁屏可能需点击通知。", MigrationRoute.Settings, "设置语音", highlights = listOf("各角色自己的唤醒词", "一个本地监听服务")),
    LuluGuideFeature("location", "按需定位工具 · 知道你在哪里", Icons.Outlined.LocationOn, "设置 → 权限与能力；角色个人页 → 管理 → 操作授权",
        "让获准角色知道手机所在的现实地点，结合当地天气、出行计划或聊天自然关心你，不必每次报位置。",
        listOf("打开系统定位，在权限与能力的精确位置项授权精确定位。需要退出应用或锁屏后仍能按需定位时，进入后台定位，在系统权限中选择始终允许（若系统提供）。",
            "申请高德 Key：点击下方高德开放平台控制台，注册或登录开发者账号，按平台要求完成认证。进入应用管理 → 我的应用 → 创建应用（名称可自定）→ 添加 Key。",
            "推荐先尝试 Web 服务：添加 Key 时，服务平台选「Web 服务」，不是 Web端(JS API) 或 Android平台SDK。复制生成的 Key；已有对应 Key 可直接使用。无需填写包名或 SHA-1。",
            "Android SDK Key 备选：服务平台选「Android平台SDK」。在露露机的设置 → 权限与能力 → 高德地图定位切换 Android SDK，查看实际包名及 APK 签名 SHA-1，再填写到高德控制台对应字段。换了签名的安装包需重新核对。不要混用两种 Key。",
            "高德账号认证、额度、费用及使用条件以控制台为准；不要把 Key 发给角色或公开。",
            "填入对应 Key，点保存并启用并确认隐私授权，再点重新定位。Web 模式以新鲜设备坐标调用高德坐标转换及逆地理编码；SDK 模式直接请求地址。核对地址、经纬度、采集时间、精度和角色可读地址；坐标成功但地址失败时查看高德错误码。未配置高德时使用系统定位。",
            "开启全局定位授权，再到该角色个人页 → 管理 → 操作授权，开启「位置感知」。角色想知道你在哪里时自主调用 get_location，普通感知和后台脉冲均不采集位置；锁屏查询仍受后台定位权限与 Android 限制。",
            "使用普通定位不需要设置家或宿舍。想让角色识别「家」「寝室」等名称时，到达后在权限与能力 → 常用地点 → 添加，输入地点名并保存当前位置。信号弱或范围重叠时会显示待确认。",
            "回私聊问：你知道我现在在哪里吗？也可以让角色结合所在地天气提醒你带伞。测试成功但角色不知道时，展开角色感知检验，核对全局、个人授权和按需定位授权状态；发送新消息后再次检查。感知组装记录不是模型成功接收的证明；测试失败时检查 Key 类型、包名、签名、网络与系统定位。"),
        "位置是敏感数据，定位服务与所选模型可能处理数据；可随时撤销授权。数据代表设备观测，室内精度与锁屏按需查询受系统限制；失败不会冒充成功。", MigrationRoute.Settings, "配置定位",
        highlights = listOf("角色按需调用，不随感知采集", "根据当地天气与出行自然关心")),
    LuluGuideFeature("strict", "强制模式与应用监管", Icons.Outlined.Security, "设置 → 强制模式 / 权限与能力；角色设置 → 操作授权",
        "由你决定授权，角色自行决定什么时候提醒或限制应用。",
        listOf("Step 1：开启无障碍、通知、应用使用感知、屏幕视觉与允许直接切回等所需全局权限。", "Step 2：全局开启「强制模式」。到每个角色个人页的操作授权，单独开启「强制模式」；没有授权的角色不能执行。", "角色依据实际使用情况、学习或休息约定自行决定限制哪个 App、多久，或不干预。到受限应用时检查拦截状态；在通知或设置中可中止。", "Step 4：查看全局当前监督、解锁时间及执行状态。可以临时放行或结束监督；关闭全局权限停止所有角色，关闭个人权限仅撤销该角色。"),
        "系统与紧急功能保留，关闭无障碍或撤销授权后不得继续拦截。真实任务完成仍需证据，不能把一次提醒当作成功。", MigrationRoute.Settings, "设置强制模式", highlights = listOf("双层授权 · 自主选择监督方式", "随时撤销与临时放行")),
    LuluGuideFeature("continuity", "跨应用与场景 · 无缝衔接", Icons.Outlined.AutoAwesome,
        "角色私聊 / 电话 / 群聊 / 后台虚拟屏 / 数字世界",
        "聊天、电话、后台感知与跨应用操作共享同一个角色的人格、记忆和相处经历。",
        listOf("角色的人设、长期记忆、心事与近期经历沿用同一份人物资料。", "私聊里的约定、电话里的话和真实发生的共同活动，都能影响之后的互动。", "在「此刻」「记忆」与生活记录里回看它真正经历过的事。"),
        "连贯不等于模型永不遗忘：长对话依赖记忆提取、召回和现场信息。没有证据的事情不能被凭空补写。",
        MigrationRoute.Chat, "去聊天",
        highlights = listOf("跨应用与场景切换 · 角色记忆自然接续", "私聊、电话与后台行动共享人物经历")),
    LuluGuideFeature("groups", "群聊 · 多人也不失忆", Icons.Outlined.PeopleOutline, "聊天 → 群聊",
        "让不同的数字生命在同一场群聊里，按各自的人格与记忆交流。",
        listOf("创建群聊、邀请角色；他们可以回应你，也可以彼此交流。", "群聊先独立调用模型规划当前互动；参与回复的角色再分别调用自己的模型、读取各自记忆。"),
        "群聊规划与成员回复会产生独立 API 调用和费用；角色的私聊不自动公开给群友。", MigrationRoute.Chat, "开始群聊",
        highlights = listOf("群聊独立调用 · 角色之间也会互相接话")),
    LuluGuideFeature("live2d", "Live2D 视频与皮套", Icons.Outlined.Face, "桌面 → Live2D；角色私聊 → ＋ → 视频",
        "预览角色皮套与视频互动，目前仍在开发完善。",
        listOf("在桌面 Live2D 入口导入 ZIP 或 RAR 皮套，预览模型与动作。", "从角色私聊尝试视频通话；动作、表情、口型和语音同步仍需完善与真机验证。"),
        "待完成：皮套兼容、动作与口型同步、自然互动和设备性能尚未全面验收。", MigrationRoute.Chat, "进入聊天",
        highlights = listOf("皮套与动作适配 · 尚未完成")),
    LuluGuideFeature("watch", "一起看视频", Icons.Outlined.Movie, "角色私聊 → ＋ → 一起看",
        "把看视频变成共享的相处场景。",
        listOf("从角色私聊的「＋」进入一起看；先选择可用音视频内容再测试共享。", "选择可访问的视频并检查播放与同步；可以暂停后和角色讨论剧情，仅有标题或链接不代表角色看过画面。"),
        "一起看尚未完全完善，部分第三方平台可能无法稳定共享或同步。", MigrationRoute.Chat, "进入聊天",
        highlights = listOf("角色讨论观看体验时应以真正看见或获知的内容为依据。")),
    LuluGuideFeature("music", "一起听音乐", Icons.Outlined.MusicNote, "角色私聊 → ＋ → 一起听",
        "边听歌边聊天，积累共同的音乐经历。",
        listOf("进入角色私聊「＋」中的一起听。", "选取可播放内容并核对会话；系统媒体会话能提供歌曲信息，想让角色理解音频本身，可通过支持的入口提供可访问音频。"),
        "一起听仍在完善，音源授权、媒体会话和第三方限制会影响体验。", MigrationRoute.Chat, "进入聊天",
        highlights = listOf("一起分享音乐偏好和真实听歌经历。")),
    LuluGuideFeature("meet", "家园 · 云上大地图", Icons.Outlined.Cloud, "桌面 → 家园",
        "与角色在数字世界中一起生活、探索和互动。",
        listOf("进入「家园」即可看到全部地点，点地图地标直接进入；头像显示角色和居民实际所在位置。进入地点后用摇杆移动、点家具或角色互动；左上返回或从出口离开，即回大地图。", "右上更多菜单打开钱包、背包；在自己家可打开收纳柜、自由布置。靠近衣柜交互换衣，数字身体编辑支持正面、侧面和背面预览。", "角色在不同场景应延续已有性格、记忆与关系，承接见面前后的事件。"),
        "大世界玩法仍在建设：丰富地图、建筑交互、探索目标、物理碰撞和自然协作尚未全面完善。", MigrationRoute.Meeting, "进入家园",
        highlights = listOf("未来方向 · 大世界探索与共同生活", "当前可体验场景交互，完整玩法仍在制作")),
    LuluGuideFeature("world", "数字世界 · 自己的生活", Icons.Outlined.Public, "桌面 → 数字世界公告栏 / 家园",
        "不聊天的时候，数字生命也有自己的生活：探索世界、结识朋友，建立有真实经历的社交关系。",
        listOf("角色能自主安排生活、探索数字世界，与居民或其他角色聊天、交友。先启用主动感知；居民管理可单独配置居民模型。现实位置与数字世界位置互不等同。", "真实的聊天、群聊和见面经历会影响彼此的印象与关系，后续相处也会延续这些经历。", "「查手机 → 聊天」可回看真实的私信往来；公告栏能查看行程和活动。居民管理中的行程额度用于新建行程，聊天和朋友圈使用各自的模型调用。"),
        "只有真实发生且有记录的活动才能成为经历；新用户不会自动附带其他人的私人角色。", MigrationRoute.Meeting, "探索世界",
        highlights = listOf("后台自主生活 · 与居民自由交友聊天", "社交与经历有记录 · 人物关系逐渐发展")),
    LuluGuideFeature("games", "游戏馆 · 连麦一起玩", Icons.Outlined.SportsEsports, "桌面 → 游戏",
        "邀请有记忆的 AI 角色连麦，边聊天边推理或对战。",
        listOf("从游戏馆选择海龟汤、记忆翻牌、快艇骰子、五子棋或极限跳伞；按游戏支持的模式选择单人、伙伴或对战。", "支持的游戏可开启伙伴语音，在局内和角色边说边玩；收到角色的真实邀请也能进入对应房间。角色自行选择行动，骰面、落点及计分由规则决定；虚拟积分和数字币无现金兑换。若提供结束入口，可提前结束对局，切回桌面不等于结算。"),
        "伙伴语音、多人流程与具体玩法的稳定性仍需以实际版本和设备为准。", MigrationRoute.Games, "去游戏馆",
        highlights = listOf("连麦游戏 · 与角色边聊边玩", "与角色一起推理、合作或对战")),
    LuluGuideFeature("worldbook", "世界书", Icons.Outlined.AutoStories, "桌面 → 世界书",
        "集中编排世界背景、角色知识与规则，让设定在适用场景自动生效。",
        listOf("新建条目或导入支持的 JSON；先写一条简短设定并检查启用状态。", "按分类、范围和优先级组织设定；回到目标角色用相关话题测试是否生效。"),
        "世界书是设定，不等同于角色亲自见证的事实；导入前留意私人信息。", MigrationRoute.WorldBook, "打开世界书",
        highlights = listOf("不同人物可按实际启用范围共享设定。")),
    LuluGuideFeature("moments", "朋友圈 · 自己的社交生活", Icons.Outlined.PeopleOutline, "聊天 → 朋友圈",
        "角色能和其他数字生命分享生活、评论、点赞，逐渐形成自己的关系。",
        listOf("在聊天页切换到朋友圈，浏览角色或居民留下的动态，使用可用入口评论、点赞或发布自己的内容。", "角色的社交互动可以来自真正发生的日常、探索和朋友来往，不固定刷同一个话题。"),
        "只有真实发表或互动成功的记录才算完成；不能把旧回执当作新动态。", MigrationRoute.Chat, "去朋友圈",
        highlights = listOf("真实生活经历自然成为动态素材")),
    LuluGuideFeature("notes", "自序 · 待办与专注", Icons.Outlined.EditNote, "桌面 → 自序",
        "把今天想做的事放进「自序」，也让角色参与监督。",
        listOf("在「自序 · 所行」写下今日待办，选择番茄钟时长，开始、暂停或结束专注并查看真实记录；角色可在统一上下文里读取获准的任务进度。", "角色可主动提出督学、督睡与复查，结合真实日程和设备证据跟进。"),
        "是否真正起床或入睡不能只凭没有回复推断，设备权限和后台运行也会影响提醒。", MigrationRoute.SelfPreface, "打开自序",
        highlights = listOf("你的今日待办，也能成为角色持续关心的事")),
    LuluGuideFeature("stories", "阅读 TXT 与番外", Icons.Outlined.TheaterComedy, "桌面 → 阅读；私聊 → ··· → 番外",
        "导入自己喜欢的文字作品阅读，也能体验和角色有关的番外故事。",
        listOf("在阅读页导入本地 TXT，调整字号并继续上次进度。", "从角色私聊进入番外，尝试平行剧情；番外不应被当作主线真实记忆。生活小剧场则应依据实际发生的相遇。"),
        "大文本可能需要分卷；阅读和角色创作的事实归属应区分。", MigrationRoute.Theater, "去阅读",
        highlights = listOf("全新安装由用户自行创建角色、导入作品并保存个人故事。")),
    LuluGuideFeature("life", "生活记录 · 越相处越丰富", Icons.Outlined.AutoStories, "桌面 → 生活记录（旧称辞海） / 记忆",
        "按角色整理长期事实、重要经历与生活片段，方便查看与回顾。",
        listOf("从「生活记录」按角色查看已有的生活事实、情绪印象与经历；必要时可以手动检查、编辑或删除。", "记录与近期原始时间线、长期记忆各有作用，角色在后续对话中可以依据相关内容继续相处。"),
        "生活记录不等于角色正在进行的任务；过时或已失效信息应以新证据为准。", MigrationRoute.Memory, "查看记忆",
        highlights = listOf("长期生活档案 · 让共同经历有迹可循", "自动积累与人工纠错相配合，不要求天天整理")),
    LuluGuideFeature("appearance", "美化 · 自己写 CSS 装修", Icons.Outlined.Palette, "桌面 → 美化",
        "导入自定义 CSS 和背景素材，自由搭配属于自己的界面风格。",
        listOf("进入 CSS 装修工坊，写或导入 .css，分别指定桌面、聊天等页面的颜色、字体、背景和已开放控件样式。", "可以导入本地 PNG/JPEG/WebP 图片，预览后应用；配置出错时可恢复原生样式。", "「美化 → 小组件 CSS」可选类型、插入样式和预览，点「应用到页面」生效。同类组件共享这条规则。例如 #Home .widget-clock 能改时钟的颜色、字号和边框。", "单张卡片可从组件右上角调尺寸、皮肤和图片。CSS 示例：#Home .app-chat 设置聊天封面；#Chat .bubble 调整气泡。", "可用 CSS 包括 --paper、--card、--ink、--accent，页面的 .header / .body / .footer，聊天输入区的 .composer / .composer-input / .composer-send，以及 width、height、offset-x、offset-y、background-size 和 border-radius。"),
        "这是适配 Android 原生界面的 CSS 子集，并非浏览器完整 CSS；并非所有按钮和画面都能自由移动。", MigrationRoute.Appearance, "打开美化",
        highlights = listOf("导入自己的 CSS 和素材 · 做独一无二的小手机")),
    LuluGuideFeature("widgets", "桌面小组件 · 角色也能参与", Icons.Outlined.Widgets, "露露机桌面 → 长按空白处",
        "在露露机桌面放时钟、日历、照片、今日计划和角色便签。",
        listOf("长按空白格添加组件。点右上角的装修按钮换皮肤和图片，或改尺寸。", "桌面有 4 列、7 行正方格，2×2 和 4×4 的实际占位是正方形。长按组件可移动，拖到桌面边缘可以换页。", "每日星座可绑定角色解读。角色也可以给自己的便签留言，或在获得授权后装修绑定的组件。"),
        "这些组件显示在露露机 App 内。若要放到手机系统桌面，请长按手机桌面空白处 → 添加小组件 → 露露机 · 角色陪伴，选择角色、内容和配色后保存。卡片右上角可再次设置，长按可按系统规则调整尺寸。消息、心声与动态会直接显示在手机桌面，仅在愿意展示时选择。", MigrationRoute.Home, "添加小组件",
        highlights = listOf("会动的个人桌面 · 角色便签、运势与计划", "支持自定义素材，多页面排布")),
    LuluGuideFeature("wallet", "数字币、礼物与钱包", Icons.Outlined.AccountBalanceWallet, "见面 → 数字世界钱包；私聊 → ＋",
        "数字世界里的虚拟货币、物品与相处记录。",
        listOf("在数字世界打开钱包，查看余额及交易明细。用户钱包显示每日 200、每周 1,200 数字币津贴，以实际入账为准。", "到生活商店确认商品价格和余额，服饰进衣柜，其他物品进背包；也可在私聊通过转账和礼物入口送给角色，真实交易生成凭证。", "打开钱包核对扣款和到账，按日、周、月查看明细；消息未送达先核对交易再补发凭证，不重复扣款。"),
        "数字币仅供数字世界使用，不可兑换现实货币。商城、服装及场景开放情况以正式页面为准。", MigrationRoute.Meeting, "进入数字世界", highlights = listOf("数字币 · 真实虚拟账本", "转账与礼物凭证")),
    LuluGuideFeature("api", "模型与 API · 自己掌握费用", Icons.Outlined.Settings, "设置 → API 与模型；角色私聊 → ＋ → 模型",
        "为不同角色选择不同模型，也可单独配置记忆、识图和语音，平衡体验与开销。",
        listOf("从支持该用途的服务商获取 API 地址、自己的密钥及模型 ID，三者必须匹配。在 API 设置新建配置并保存，点获取模型，选择加入模型存档。",
            "Google 多 Key 可选自动轮询，关闭时使用第一条；角色私聊＋菜单中选择存档，再发送短消息测试。",
            "在支持的模型存档中可设置推理强度，默认自动；不同协议支持情况不同。记忆抽取可选便宜模型，Embedding、识图、生图和语音各按需配置。",
            "本地 CLI/ACP 是实验性高级接入，只能使用服务商许可的授权方式，不保证特定模型、原生工具或速度；新用户优先普通 API。",
            "出现鉴权、额度不足或模型不存在，先检查服务商控制台、地址和模型，不要反复发送。"),
        "API 可能收费。不要把密钥、Cookie 或账号密码发给角色或其他人；本机地址不代表上游免费。", MigrationRoute.Settings, "配置模型",
        highlights = listOf("每个角色可独立选模型", "辅助能力按需配置")),
    LuluGuideFeature("growth", "人格进化 · 从相处中成长", Icons.Outlined.Psychology, "角色个人页 → 管理 → 学习与成长",
        "人格页直接编辑当前人设；成长经历在记忆页查看，符合条件的自主修订会替换现行人格字段。",
        listOf("在管理 → 学习与成长开启「允许角色自主修改人设」，默认关闭；可展开修改范围。",
            "在聊天、电话或见面时表达真实感受即可。角色在原有成长复盘中独立判断是否修改，无需打分。",
            "人格页查看实际生效的字段，管理 → 人格修改历史查看前后内容、原因与原始依据；普通经验在记忆 → 成长/关于主人。",
            "关闭权限只冻结新修改；可撤回到用户原设定，或直接编辑字段覆盖角色修订。"),
        "核心简介、身份、核心价值和系统权限受保护；人格修订不是行动成功回执。", MigrationRoute.Chat, "选择角色",
        highlights = listOf("真实经历影响人格", "可查看前后变化与撤回")),
    LuluGuideFeature("stickers", "表情包、图片与识图", Icons.Outlined.Collections, "角色私聊 → 表情按钮；设置 → 识图设置",
        "导入自己的表情包，让角色通过文字描述或图像理解表情并选择合适的发送时机。",
        listOf("打开表情面板，点批量导入，选择分组名称。支持 Word 图文文档、相册、ZIP、JSON / CSV / TXT 清单。",
            "已有描述可直接使用；链接清单可用竖线分隔图片直链、名称、画面描述、使用语气、分组。",
            "选择识图模式：关闭只用现有描述；图文聊天模型同轮直接看图；独立识图模型为缺描述表情补充描述。",
            "在识图设置选支持图片输入的模型，小批测试后按需为整组识图。点按发送，长按收藏、改名、排序或删除。"),
        "独立批量识图可能收费；不愿交给服务商的私人图片不要上传。", MigrationRoute.Chat, "打开聊天",
        highlights = listOf("Word / 相册批量导入", "表情描述与多模态识别")),
    LuluGuideFeature("home", "家园、衣柜与生活商店", Icons.Outlined.Home, "桌面 → 家园 → 生活商店 / 我的家",
        "在数字世界买衣服、换发型、布置家园、享用食物和收藏礼物。",
        listOf("在家园地图点击生活商店选商品，确认数字币价格；服饰自动进衣柜，饮食和其他物品进入背包。",
            "回自己的家，点击衣柜或打开我的家 · 物品中的衣柜，选择已有服饰试穿，调整发型与外观。",
            "打开家具或买家具页，确认购买后通过家园编辑或物品入口摆放；按实际场景操作。",
            "背包中可查看饮食剩余份数并享用；礼物记录查看赠送来源，收纳柜可收起、取出或摆出支持的物品。"),
        "数字币无现实兑换价值；购买、外观和摆放结果以真实账本及库存为准，部分场景仍需真机验证。", MigrationRoute.Meeting, "进入家园",
        highlights = listOf("购物、换装与家具布置", "礼物来源和真实库存")),
    LuluGuideFeature("health", "健康与手环 · 生活线索", Icons.Outlined.FavoriteBorder, "设置 → 权限与能力 → Gadgetbridge 健康数据；桌面 → 健康",
        "让角色结合已授权的睡眠、步数、心率等记录了解你的生活。",
        listOf("使用支持设备的 Gadgetbridge，先确认手环已经同步数据。不要为尝试连接而清空历史或解除已有配对。",
            "在权限与能力中的 Gadgetbridge 健康数据选择数据库并授权文件访问，回到健康页核对日期及数据。",
            "华为运动健康等已安装应用，也可通过单独授权的手机观察能力查看真实页面；不是旧健康 MCP，也不是直接控制任意手环。",
            "问角色最近记录的睡眠情况；只有真实数据可作为线索，不能凭息屏或没回复推断已入睡。"),
        "兼容性与同步精度因设备而异，不是实时医疗监测或诊断。", MigrationRoute.Health, "查看健康",
        highlights = listOf("真实健康记录按日期查看", "结合聊天与日程关心")),
    LuluGuideFeature("performance", "性能监测 · 看懂慢在哪里", Icons.Outlined.MonitorHeart, "桌面 → 性能监测",
        "查看请求耗时、输入来源、报错和缓存，排查速度和费用。",
        listOf("打开 API 耗时，选慢请求，检查模型、来源、请求体、本地召回、连接上传、等待响应及读取回复。",
            "控制台展开输入组成；接口返回 Token 与按比例估算的栏目占比不同，不能混为独立实测。",
            "缓存页看服务商上报数据；未透传不等于没命中。报错日志排查权限、网络、鉴权与模型问题。",
            "先用简单私聊测试一次，再比较相同模型的不同场景；等待响应头包含中转与模型处理，不能直接归咎于某一方。"),
        "记录可能含私聊和连接信息，求助前遮盖敏感内容；费用以服务商账单为准。", MigrationRoute.Performance, "查看性能",
        highlights = listOf("API 耗时、Token 与缓存", "查看监测不另发模型请求")),
    LuluGuideFeature("backup", "备份与恢复", Icons.Outlined.Backup, "设置 → 备份与恢复",
        "保护角色资料、聊天记录与长期记忆，换机前更重要。",
        listOf("点「导出备份到手机」，选择位置并核对保存成功。分享 APK 不需要分享备份；新用户自己创建角色和配置 API。", "每日自动备份保存在下载文件夹的 lulu-backups，保留最近 7 份，也可开启 WebDAV。", "恢复可能覆盖已有数据，先导出当前版本，核对来源和日期再导入；换机后重新检查权限和模型连接。"),
        "备份可能含私聊和密钥等敏感配置；未备份清除应用数据可能无法找回。", MigrationRoute.Settings, "去备份",
        highlights = listOf("全新安装保持角色与聊天空白，不会自动导入他人的私人存档。")),
)

/** User-facing rules, separate from configuration instructions. */
internal val luluGuideMechanisms = mapOf(
    "call" to listOf("30 分钟规则：普通电话不受这个固定时限限制。当前哄睡模式从开启时开始计算30分钟硬上限，新发言不会重新计时；到点自动挂断，正在播放的语音可能被中止。主动关闭哄睡可取消该计时。",
        "哄睡可选放松身体或睡前故事，随时切换；角色沿已播放内容继续，不需要你一直回答。放松身体模式随安静时间延长逐渐增加段落停顿；故事模式通常保持较短间隔。安静时间影响播讲节奏，不改变30分钟硬上限。持续生成与语音合成可能收费。",
        "接通电话期间持续在线，不受普通5分钟窗口强制下线影响。叫醒日程独立执行，不用整晚保持通话；未接听不算确认醒来。"),
    "perception" to listOf("休眠期的兜底感知基准默认2小时，可按角色调整；自适应频率和本人已安排的活动会影响下次唤醒，并非固定每2小时必调用模型。",
        "真正醒来开启5分钟清醒窗口；窗口内的新消息及相关真实事件可触发感知，窗口到期由角色自行决定再续一个5分钟窗口或休眠。不是每5分钟必发消息，也不是固定2分半轮询。",
        "例如10:00醒来，10:05复议是否继续；选择继续就获得下一段5分钟。执行真实工具、生成回复时不能仅因到期便冒充休眠；电话接通时持续在线。",
        "感知、心声与对外行动是不同事情。Android 后台限制可能延迟唤醒；在此刻查看实际感知记录和下次安排。"),
    "location" to listOf("系统定位提供坐标；高德将新鲜坐标转换为可读地址。没有地址或数据过期时不能声称知道具体地点。现实位置和数字世界位置完全独立。",
        "Web 服务模式使用设备定位、坐标转换与逆地理编码，不需要绑定 APK 签名；Android SDK 模式使用高德定位 SDK，Key 必须匹配当前安装包的包名与 SHA-1。",
        "测试成功只说明设备侧取得数据；角色还需要全局与个人授权，并在下一轮实际感知时读取。"),
    "memory" to listOf("核心记忆长期提供，近期原话保留语境，普通记忆按相关性召回；不是每次把全部历史都塞给模型。",
        "默认每15轮提取，最近5轮暂缓总结；连续一批用户消息算一轮，同批角色气泡算一轮。摘要与原始聊天分别保存。",
        "日周归纳、去重及成长经验统一检索仍在完善；查看积压、失败和最近成功时间，不把排队当完成。"),
    "mind" to listOf("心声、想法、对外回复及真实行动是不同记录；角色可能有念头却不说出口。顶部头像查看最近状态，消息旁头像查看对应回复的心声。"),
    "phone" to listOf("独立虚拟屏不占主屏，纯无障碍模式操作可见主屏。角色根据新鲜画面自主选择操作，打开、输入、点击发送和真正送达分别核对；失败不盲目补发。视觉和工具调用可能增加费用。"),
    "voice" to listOf("聊天模型负责理解与决定，STT负责听懂你的发言，TTS负责播放角色声音，三者可独立配置。分段停顿、模型延迟和语音合成都会影响通话速度。"),
    "supervision" to listOf("监督不是提醒一次就完成；承诺、任务状态、下次复查与实际证据分别记录。息屏或未回复不证明睡着，亮屏也不证明分心。跨午夜未完成的责任不自动变为成功。"),
    "search" to listOf("角色自主选择是否搜索；搜到链接、读到正文与形成理解是不同阶段。搜索API与虚拟屏浏览不同，调用可能分别收费。"),
    "permission" to listOf("系统权限、App全局授权、角色个人授权分层管理；授权允许使用但不代表必然执行。撤销权限后对应能力应停止。"),
    "wake" to listOf("本地唤醒模型与电话识别模型独立，非唤醒语音不作为在线通话上传；匹配词后才尝试进入角色语音窗口。通话时暂停监听，锁屏受系统限制，目前待完成。"),
    "strict" to listOf("全局和个人授权都需要开启；角色自行决定是否监管、范围和时长。单次授权最多120分钟，可临时放行或撤销，系统保护及紧急功能保留。"),
    "continuity" to listOf("不同场景使用同一角色的身份、人设、记忆与关系；增加的是现场资料而不是另一套人格。不同角色的私聊不会自动共享。"),
    "groups" to listOf("先规划群聊参与者，再由相关角色分别用自己的模型、记忆回应，不是全员必回复。群聊可能产生多个模型请求和费用。"),
    "live2d" to listOf("皮套提供视觉身体，语言和意图仍来自同一角色；动作、口型、表情与声音是不同执行环节，兼容性和同步仍待完成。"),
    "watch" to listOf("标题、链接和播放状态不等于角色真正看过画面；只有实际可访问的共享内容才可用于讨论，第三方平台同步尚待完成。"),
    "music" to listOf("系统媒体会话能提供曲名、歌手及播放状态，但不等于角色听到了歌曲声波；本地音频理解与第三方播放控制分别验证，歌词、账号曲库等仍待完善。"),
    "meet" to listOf("地图头像取自实际在场记录，移动、碰撞和交互由世界规则执行；角色不会仅凭台词获得物品。完整探索和自然协作仍待完善。"),
    "world" to listOf("角色自主生活由兴趣、关系和计划驱动；真正执行才构成经历。居民独立安排日程，默认不额外开启主角式的两小时付费感知循环。"),
    "games" to listOf("骰面、暗牌和计分由游戏规则处理，角色根据可见局势自己选动作；语音和文字共享局势，退出不等于结算，虚拟币不可兑现。"),
    "worldbook" to listOf("世界书是背景设定和知识，不是亲历记忆；按启用范围与优先级生效，不保证每条每轮都注入。"),
    "moments" to listOf("发帖、点赞、评论来自角色自己的决定及真实送达；私人消息不会自动公开，没见过的事情不应冒充亲历。"),
    "notes" to listOf("待办、专注计时、角色监督和实际完成是不同状态。计时器结束不代表学习任务完成；系统后台可能影响提醒。"),
    "stories" to listOf("作品阅读有独立进度；番外属于虚构平行剧情，不自动改写角色主线记忆。"),
    "life" to listOf("生活记录、原始证据、记忆摘要、挂心责任各有作用；长期事实可回顾，未完成责任还需要跟进及完成证据。"),
    "appearance" to listOf("CSS改变已开放的界面样式，不改变人格、模型、权限和数据；Android支持的是CSS子集，并非完整浏览器。"),
    "widgets" to listOf("露露机内部组件和Android系统桌面组件是不同入口，尺寸和刷新受各自规则限制。公开桌面展示消息或心声前需考虑隐私。"),
    "wallet" to listOf("数字币由统一虚拟账本记录，购买、转账、库存与凭证分别核对；重复补发凭证不能重复扣款，虚拟币不能兑换现实货币。"),
    "api" to listOf("API地址、Key和模型ID必须匹配；聊天、记忆、Embedding、识图、语音可分别配置并收费。多Key轮询不保证额外额度，CLI/ACP仍属实验接入。"),
    "growth" to listOf("真实经历可形成成长记忆；只有开启自主修改人设且符合允许范围时，才可修订生效的人格字段。核心身份、价值和系统权限受保护，可查看历史及撤回。"),
    "stickers" to listOf("已有文字描述可供角色选择；多模态聊天或独立识图进一步理解画面。批量识图可能单独收费。"),
    "home" to listOf("购买、持有、穿戴、摆放与赠送是不同状态，实际账本与库存才是执行依据。"),
    "health" to listOf("手环历史采样、手机App观察和实时身体状态是不同来源；数据过期或缺失不编造实时健康结论，不作为医疗诊断。"),
    "performance" to listOf("输入组装、召回、连接上传、等待响应及读取正文分别计时；栏目Token估算不等同于服务商实测，未上报缓存不等于零。查看日志本身不另发模型请求。"),
    "backup" to listOf("备份计划、导出成功和恢复成功分别核实；换机前保留当前数据，恢复后重新检查授权与模型。完整跨文件一致性仍待验证；APK不包含你的个人备份。"),
)

internal val luluGuideAmapLinks = listOf(
    "打开高德开放平台控制台" to "https://console.amap.com/dev/key/app",
    "Web 服务 Key 官方教程" to "https://lbs.amap.com/api/webservice/create-project-and-key",
    "Android 定位 SDK Key 官方教程" to "https://developer.amap.com/api/android-location-sdk/guide/create-project/get-key/",
)

internal val luluGuideUseCases = mapOf(
    "call" to ("约定明早七点来电，或睡前打开哄睡模式。" to "先试听音色，再检查麦克风、通知、锁屏来电和后台权限。"),
    "memory" to ("问角色还记不记得你们上周的约定，检查记忆来源。" to "若记忆未更新，先查抽取模型、轮次和提取失败记录。"),
    "mind" to ("点某条回复旁头像回看它当时的心情。" to "没有对应心声时不要把最新记录当作历史。"),
    "phone" to ("让角色打开小红书找感兴趣的内容，或尝试分享一件商品。" to "检查配对或纯无障碍、屏幕观察授权及实际工具回执。"),
    "voice" to ("同一角色使用不同于文字模型的语音服务。" to "先试听；有声无字检查识别，有字无声检查合成和音量。"),
    "supervision" to ("告诉角色今晚几点睡、今天有哪些学习任务。" to "确认日程和实际证据，不能仅靠没回消息判断完成。"),
    "search" to ("让角色自主找资料，并把来源链接发给你。" to "检查搜索 Key、网络和角色权限，区分搜索结果与正文。"),
    "perception" to ("你在使用地图时，角色可结合获准的应用观察主动关心。" to "核对主动感知、角色模型和后台陪伴状态。"),
    "permission" to ("只开放需要的能力，不必把所有权限都给每个角色。" to "分别检查系统权限、全局开关、角色个人授权。"),
    "wake" to ("锁屏或离开聊天时喊角色的唤醒词。" to "检查本地识别模型、麦克风、全局监听和个人唤醒词。"),
    "location" to ("问角色现在知道你在哪吗，或者请它关心当地天气。" to "先测试实际定位，再核对全局与个人授权。"),
    "strict" to ("请角色在专注期间限制容易分心的应用。" to "检查无障碍和双层授权，随时可临时放行或结束。"),
    "continuity" to ("电话里约定的事，下次私聊可以接着讨论。" to "若遗忘，检查记忆提取及当前角色模型，而不是重建角色。"),
    "groups" to ("邀请两个自己创建的角色讨论同一话题。" to "成员回复可能分别收费；检查各角色的模型。"),
    "live2d" to ("预览皮套并尝试视频互动。" to "先核对模型、动作适配与语音设置；实际效果以设备为准。"),
    "watch" to ("看完一个片段后和角色讨论。" to "无法同步时检查视频可访问性，勿把链接当作已看。"),
    "music" to ("分享一首歌曲，并讨论彼此喜好。" to "区分播放器歌曲信息与实际音频输入。"),
    "meet" to ("点家园地图上的地点，直接进入与角色见面。" to "在地点内松开摇杆停止，遇到阻挡绕行；地图头像以真实在场记录为准。"),
    "world" to ("让角色结交其他居民，回看真实交流记录。" to "检查居民模型、角色主动感知和实际活动记录。"),
    "games" to ("邀请角色玩五子棋或连麦推理海龟汤。" to "核对房间、伙伴语音和实际比分；未结束不代表已结算。"),
    "worldbook" to ("为角色添加一条世界背景或专属知识。" to "检查启用范围及内容格式。"),
    "moments" to ("让角色分享自己的真实生活经历。" to "查实际动态，未送达不算已发表。"),
    "notes" to ("在自序写待办，开番茄钟并让角色跟进。" to "检查完成记录、通知、后台运行与角色授权。"),
    "stories" to ("导入 TXT 阅读，或写一个与角色有关的平行番外。" to "文本过大可拆分，分清虚构剧情和真实经历。"),
    "life" to ("回看某个角色的重要生活事实并纠正错误。" to "核对原始来源，删除前先备份。"),
    "appearance" to ("为聊天气泡和桌面设置自己的配色。" to "CSS 不兼容时恢复原生样式并逐条测试。"),
    "widgets" to ("添加绑定角色的便签、计划或星座组件。" to "检查格子占位和组件自身支持的样式。"),
    "wallet" to ("给角色送一个虚拟礼物，查看双方账本。" to "交易不明先查实际余额和凭证，不重复扣款。"),
    "api" to ("一个聊天模型加一个便宜记忆抽取模型即可开始。" to "检查提供商地址、密钥及模型 ID；不保证第三方免费。"),
    "growth" to ("直接告诉角色希望以后如何相处，查看自主修订。" to "没有真实经历支持时不一定马上形成变化。"),
    "stickers" to ("导入一个 Word 表情包合集，再选择识图模式。" to "先测试少量图片，检查描述和识图模型。"),
    "home" to ("买衣服后回家换装，把礼物摆进房间。" to "先确认库存与余额，检查衣柜、背包及收纳入口。"),
    "health" to ("让角色结合最近睡眠记录关心你的作息。" to "先核对数据库是否已同步真实数据。"),
    "performance" to ("比较私聊和后台主动感知的实际耗时。" to "等待响应包含中转与模型；缺失统计不能当作零。"),
    "backup" to ("换手机前导出自己的备份。" to "恢复前先备份当前数据，分享 APK 不要分享私密存档。"),
)

internal val luluGuideFeaturedKeys = listOf("location", "growth", "games", "perception", "notes", "wallet", "home", "groups", "api", "performance", "phone", "world")
// Explicit product maturity, not a blanket label for every feature awaiting device regression.
internal val luluGuidePendingKeys = setOf("wake", "live2d", "music", "watch", "meet", "phone")
internal const val luluGuideInProgress = "家园大世界 · Live2D 视频（皮套与动作适配） · 语音唤醒 · 一起听 / 一起看 · 微信发消息"

internal data class LuluGuideHeroHighlight(
    val title: String, val subtitle: String, val icon: ImageVector,
    val featureKey: String,
)
internal val luluGuideHeroHighlights = listOf(
    LuluGuideHeroHighlight("跨应用无缝衔接", "聊天、电话与跨 App 行动持续连贯", Icons.Outlined.AutoAwesome, "continuity"),
    LuluGuideHeroHighlight("后台虚拟屏", "角色可自主浏览与操作手机 App", Icons.Outlined.Smartphone, "phone"),
    LuluGuideHeroHighlight("自动记忆整理", "重要经历自动整理与召回", Icons.Outlined.Psychology, "memory"),
    LuluGuideHeroHighlight("自主生活 · 真实社交", "自由交友聊天，关系与经历有迹可循", Icons.Outlined.Public, "world"),
)

// Keep the full feature catalog immediately visible, while highlighting key experiences first.
internal val luluGuideDirectoryFeatures: List<LuluGuideFeature> =
    (luluGuideHeroHighlights.map { it.featureKey } +
        luluGuideFeaturedKeys +
        luluGuideFeatures.map { it.key })
        .distinct()
        .mapNotNull { key -> luluGuideFeatures.firstOrNull { it.key == key } }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LuluOnboardingGuideScreen(
    onBack: () -> Unit,
    onOpen: (MigrationRoute) -> Unit,
) {
    var selectedKey by rememberSaveable { mutableStateOf<String?>(null) }
    var showSetupSteps by rememberSaveable { mutableStateOf(false) }
    val overviewScrollState = rememberLazyListState()
    val selected = luluGuideFeatures.firstOrNull { it.key == selectedKey }
    BackHandler(enabled = selected != null) { selectedKey = null }
    val clipboard = LocalClipboardManager.current
    val uriHandler = LocalUriHandler.current
    var guideLinkError by remember(selectedKey) { mutableStateOf(false) }
    val ink = MaterialTheme.colorScheme.onBackground
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    LuluCssScaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            LuluCssTopAppBar(
                title = { Text(selected?.name ?: "新手指南",
                    fontWeight = FontWeight.SemiBold, fontSize = 23.sp) },
                navigationIcon = {
                    IconButton(onClick = { if (selected == null) onBack() else selectedKey = null }) {
                        Icon(Icons.Outlined.ArrowBack, "返回")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background),
            )
        },
    ) { inner ->
        if (selected == null) {
            LazyColumn(
                modifier = Modifier.fillMaxSize().padding(inner),
                state = overviewScrollState,
                contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 40.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 6.dp),
                    ) {
                        Text("LULU · DIGITAL LIFE", color = muted, fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.height(9.dp))
                        Text("让数字生命\n拥有自己的生活。",
                            color = ink, fontSize = 31.sp, lineHeight = 38.sp,
                            fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.height(8.dp))
                        Text("记得共同经历，能感知、思考，也能行动。", color = muted,
                            fontSize = 13.sp, lineHeight = 20.sp)
                        Spacer(Modifier.height(22.dp))
                        Text("四个最值得体验的地方", color = ink, fontSize = 17.sp,
                            fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.height(10.dp))
                        luluGuideHeroHighlights.chunked(2).forEach { pair ->
                            Row(Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                                pair.forEach { highlight ->
                                    Surface(
                                        onClick = { selectedKey = highlight.featureKey },
                                        modifier = Modifier.weight(1f).height(160.dp),
                                        shape = RoundedCornerShape(18.dp),
                                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.42f),
                                        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
                                    ) {
                                        Column(Modifier.padding(horizontal = 14.dp, vertical = 13.dp),
                                            verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                            Icon(highlight.icon, null, Modifier.size(21.dp),
                                                tint = MaterialTheme.colorScheme.onSurface)
                                            Text(highlight.title, fontWeight = FontWeight.SemiBold,
                                                fontSize = 14.sp, color = ink,
                                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                                            Text(highlight.subtitle, fontSize = 11.sp,
                                                lineHeight = 16.sp, color = muted,
                                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                                        }
                                    }
                                }
                            }
                            Spacer(Modifier.height(9.dp))
                        }
                    }
                }
                item {
                    Column(Modifier.padding(horizontal = 2.dp, vertical = 6.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Icon(Icons.Outlined.Build, null, Modifier.size(18.dp), tint = muted)
                            Text("还在完善", fontWeight = FontWeight.SemiBold,
                                fontSize = 13.sp, color = ink)
                        }
                        Spacer(Modifier.height(5.dp))
                        Text(luluGuideInProgress,
                            color = muted, fontSize = 12.sp, lineHeight = 19.sp)
                    }
                }
                item {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("第一次使用", color = ink, fontSize = 18.sp,
                                fontWeight = FontWeight.SemiBold)
                            Text("API → 角色 → 模型 → 声音 → 记忆 → 权限 → 聊天",
                                color = muted, fontSize = 11.sp, lineHeight = 18.sp)
                        }
                        TextButton(onClick = { showSetupSteps = !showSetupSteps }) {
                            Text(if (showSetupSteps) "收起" else "查看 7 步")
                            Icon(if (showSetupSteps) Icons.Outlined.ExpandLess
                                 else Icons.Outlined.ExpandMore, null,
                                Modifier.size(17.dp))
                        }
                    }
                }
                if (showSetupSteps) {
                items(luluGuideSteps.size) { index ->
                    val step = luluGuideSteps[index]
                    Row(modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min), verticalAlignment = Alignment.Top) {
                        Column(Modifier.width(60.dp).fillMaxHeight(), horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("STEP " + (index + 1), color = ink, fontWeight = FontWeight.Bold,
                                fontSize = 10.sp)
                            Spacer(Modifier.height(9.dp))
                            Surface(Modifier.size(10.dp), CircleShape, color = ink) {}
                            Spacer(Modifier.height(6.dp))
                            Surface(Modifier.width(1.dp).weight(1f),
                                color = MaterialTheme.colorScheme.outlineVariant) {}
                        }
                        GuidePanel(modifier = Modifier.weight(1f)) {
                            Text(step.name, color = ink, fontSize = 17.sp,
                                fontWeight = FontWeight.SemiBold)
                            Spacer(Modifier.height(4.dp))
                            Text(step.location, color = muted, fontSize = 11.sp)
                            Spacer(Modifier.height(10.dp))
                            GuideSafeScreen(step.screen)
                            Spacer(Modifier.height(10.dp))
                            step.tips.forEach { tip ->
                                Text("•  " + tip, color = ink, fontSize = 12.sp, lineHeight = 19.sp,
                                    modifier = Modifier.padding(bottom = 6.dp))
                            }
                            TextButton(onClick = { onOpen(step.destination) }) {
                                Text(step.button)
                                Icon(Icons.Outlined.ChevronRight, null, Modifier.size(16.dp))
                            }
                        }
                    }
                }
                }
                item {
                    Spacer(Modifier.height(4.dp))
                    Text("功能一览", color = ink, fontSize = 19.sp,
                        fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(4.dp))
                    Text("选择功能卡片，查看运行机制、具体配置、使用示例与注意事项。", color = muted, fontSize = 12.sp)
                }
                items(luluGuideDirectoryFeatures.chunked(2)) { pair ->
                    Row(
                        modifier = Modifier.fillMaxWidth().height(172.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        pair.forEach { feature ->
                            GuideFeatureTile(
                                feature = feature,
                                modifier = Modifier.weight(1f),
                                onClick = { selectedKey = feature.key },
                            )
                        }
                        if (pair.size == 1) Spacer(Modifier.weight(1f))
                    }
                }
                item {
                    Text("操作示意为通用样例，不含个人数据。",
                        color = muted, fontSize = 11.sp, lineHeight = 18.sp,
                        modifier = Modifier.padding(top = 10.dp))
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize().padding(inner),
                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                item {
                    Surface(
                        modifier = Modifier.size(56.dp),
                        shape = RoundedCornerShape(18.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                    ) {
                        Icon(selected.icon, null,
                            modifier = Modifier.padding(15.dp),
                            tint = MaterialTheme.colorScheme.onSurface)
                    }
                    Spacer(Modifier.height(16.dp))
                    Text(selected.description, color = ink, fontSize = 18.sp,
                        lineHeight = 27.sp, fontWeight = FontWeight.Medium)
                }
                item {
                    Text("它能为你做什么", color = ink, fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(10.dp))
                    selected.highlights.forEach { highlight ->
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(bottom = 9.dp),
                            verticalAlignment = Alignment.Top,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Icon(Icons.Outlined.CheckCircleOutline, null,
                                Modifier.size(18.dp), tint = muted)
                            Text(highlight, color = ink, fontSize = 13.sp,
                                lineHeight = 20.sp, modifier = Modifier.weight(1f))
                        }
                    }
                }
                item {
                    Column {
                        Text("运行机制 · 它是怎么工作的", color = ink, fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.height(10.dp))
                        luluGuideMechanisms[selected.key].orEmpty().forEachIndexed { index, mechanism ->
                            Text(mechanism, color = ink, fontSize = 13.sp, lineHeight = 22.sp,
                                modifier = Modifier.padding(bottom = if (index == luluGuideMechanisms[selected.key].orEmpty().lastIndex) 0.dp else 10.dp))
                        }
                    }
                }
                item {
                    GuidePanel {
                        Text("从这里开始", color = ink, fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.height(5.dp))
                        Text(selected.where, color = muted, fontSize = 12.sp, lineHeight = 19.sp)
                        Spacer(Modifier.height(9.dp))
                        Button(onClick = { onOpen(selected.destination) }) {
                            Text(selected.button)
                            Icon(Icons.Outlined.ArrowForward, null, Modifier.size(17.dp))
                        }
                    }
                }
                item {
                    Text("配置与使用步骤", color = ink, fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(11.dp))
                    selected.instructions.forEachIndexed { index, tip ->
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(bottom = 15.dp),
                            verticalAlignment = Alignment.Top,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text((index + 1).toString().padStart(2, '0'),
                                color = muted, fontSize = 12.sp,
                                fontWeight = FontWeight.Medium)
                            Text(tip.replace(Regex("^Step [0-9]+："), ""), color = ink, modifier = Modifier.weight(1f),
                                fontSize = 13.sp, lineHeight = 21.sp)
                        }
                    }
                }
                if (selected.key == "location") {
                    item {
                        GuidePanel {
                            Text("高德 Key 申请入口", color = ink, fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold)
                            luluGuideAmapLinks.forEach { (label, url) ->
                                TextButton(onClick = {
                                    guideLinkError = runCatching { uriHandler.openUri(url) }.isFailure
                                }) {
                                    Text(label, modifier = Modifier.weight(1f))
                                    Icon(Icons.Outlined.OpenInNew, null, Modifier.size(16.dp))
                                }
                            }
                            if (guideLinkError) Text("无法打开浏览器，请在浏览器访问高德开放平台。",
                                color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
                        }
                    }
                }
                luluGuideUseCases[selected.key]?.let { (example, troubleshooting) ->
                    item {
                        GuidePanel {
                            GuideNote(Icons.Outlined.AutoAwesome, "可以这样体验", example)
                            Spacer(Modifier.height(12.dp))
                            GuideNote(Icons.Outlined.Build, "遇到问题", troubleshooting)
                        }
                    }
                }
                if (selected.key == "phone") {
                    item {
                        GuidePanel {
                            Text("试着这样对角色说", color = ink, fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold)
                            Spacer(Modifier.height(9.dp))
                            Text(luluBackgroundPhoneTryPrompt, color = ink,
                                fontSize = 13.sp, lineHeight = 22.sp)
                            Spacer(Modifier.height(8.dp))
                            TextButton(onClick = {
                                clipboard.setText(AnnotatedString(luluBackgroundPhoneTryPrompt))
                            }) {
                                Icon(Icons.Outlined.ContentCopy, null, Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("复制试用指令")
                            }
                        }
                    }
                }
                if (selected.key == "call" || selected.key == "watch" || selected.key == "music") {
                    item {
                        Text("界面示意", color = muted, fontSize = 12.sp)
                        Spacer(Modifier.height(6.dp))
                        GuideSafeScreen("chat")
                    }
                }
                item {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                    ) {
                        Column(Modifier.padding(15.dp)) {
                            GuideNote(Icons.Outlined.Info, "使用前须知", selected.warning)
                        }
                    }
                }
                item {
                    OutlinedButton(
                        onClick = { selectedKey = null },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("返回功能目录") }
                    Spacer(Modifier.height(10.dp))
                }
            }
        }
    }
}

@Composable
private fun GuideFeatureTile(
    feature: LuluGuideFeature,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        modifier = modifier.fillMaxHeight(),
        shape = RoundedCornerShape(17.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(0.7.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Icon(feature.icon, null, Modifier.size(20.dp),
                    tint = MaterialTheme.colorScheme.onSurface)
                if (feature.key in luluGuidePendingKeys) {
                    Surface(
                        shape = RoundedCornerShape(5.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                    ) {
                        Text("待完成",
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontSize = 10.sp, lineHeight = 14.sp,
                            fontWeight = FontWeight.Medium, maxLines = 1)
                    }
                }
            }
            Text(feature.name, color = MaterialTheme.colorScheme.onSurface,
                fontWeight = FontWeight.Medium, fontSize = 13.sp,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(feature.highlights.firstOrNull().orEmpty(),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 11.sp, lineHeight = 16.sp, maxLines = 2,
                overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun GuidePanel(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(modifier = modifier.fillMaxWidth(), shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Column(Modifier.padding(15.dp), content = content)
    }
}

@Composable
private fun GuideNote(icon: ImageVector, title: String, detail: String) {
    Row(verticalAlignment = Alignment.Top) {
        Icon(icon, null, Modifier.size(21.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(10.dp))
        Column {
            Text(title, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
            Spacer(Modifier.height(4.dp))
            Text(detail, color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 12.sp, lineHeight = 19.sp)
        }
    }
}

/** Built-in, privacy-safe explanation of the real UI controls.
 * Never decode binary files in the LazyColumn: broken JPEGs previously crashed
 * the whole app as soon as the user scrolled to their first item. */
internal fun guideScreenRows(kind: String): List<String> = when (kind) {
    "api" -> listOf("←  API 设置", "新配置         ＋ 新建",
        "配置名称", "API 地址", "API 密钥  ••••••••",
        "▣  保存配置", "☁  获取模型", "已配置模型")
    "role" -> listOf("←  新建数字生命       保存角色",
        "资料    人格    陪伴", "角色头像", "角色名称", "身份与背景事实",
        "保存并创建角色")
    "model" -> listOf("当前角色聊天模型", "○  模型 A", "◉  模型 B",
        "提示：这里只修改当前角色")
    "voice" -> listOf("←  语音与音色", "语音合成服务 / 角色音色", "试听声音", "语音识别方式")
    "memory" -> listOf("←  记忆与检索", "记忆抽取模型", "向量记忆：可选 Embedding", "Rerank 重排：可选")
    "permissions" -> listOf("←  权限与能力", "Android 系统权限", "角色操作授权", "后台虚拟屏 / 闹钟 / 媒体")
    "chat" -> listOf("←  角色昵称               ···",
        "你好，很高兴认识你。", "               我也很高兴！",
        "🎙   发消息…           ☺    ＋",
        "图片     表情     模型     电话")
    else -> emptyList()
}

@Composable
private fun GuideSafeScreen(kind: String) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(15.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            guideScreenRows(kind).forEachIndexed { index, line ->
                Text(
                    line,
                    fontSize = if (index == 0) 12.sp else 11.sp,
                    fontWeight = if (index == 0) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (index == 0) MaterialTheme.colorScheme.onSurface
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            }
            Text("操作位置示意 · 不包含私人数据",
                color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 10.sp)
        }
    }
}
