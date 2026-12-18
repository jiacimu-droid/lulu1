package com.jiacimu.lulu.data

import android.content.Context
import android.os.Build
import com.jiacimu.lulu.system.LuluBackgroundPhoneSession
import com.jiacimu.lulu.system.LuluInstalledAppResolver
import com.jiacimu.lulu.system.LuluRolePhoneAuthorization
import com.jiacimu.lulu.system.LuluWirelessDebugging
import org.json.JSONObject

data class Capability(val name: String, val domain: String, val permission: String, val successEvidence: String, val retrySafe: Boolean, val retired: Boolean = false)

object CapabilityRegistry {
    val device = listOf(
        Capability("get_battery", "phone", "device_read", "Android battery broadcast", true),
        Capability("get_location", "phone", "device_read", "location permission and timestamped fix", true),
        Capability("search_nearby", "phone", "device_read", "authorized AMap Web POI response", true),
        Capability("walking_route", "phone", "device_read", "authorized AMap Web walking route response", true),
        Capability("get_current_app", "phone", "device_read", "usage/accessibility snapshot", true),
        Capability("read_recent_notifications", "phone", "device_read", "notification listener snapshot", true),
        Capability("create_alarm", "phone", "alarm", "AlarmManager registration or explicit pending clock confirmation", false),
        Capability("list_alarms", "phone", "device_read", "character-owned persisted alarm records", true),
        Capability("cancel_alarm", "phone", "alarm", "character-owned alarm cancellation", false),
        Capability("list_media_sessions", "phone", "device_read", "active Android media sessions via user-enabled notification listener", true),
        Capability("control_music", "phone", "media", "Android MediaController dispatch and observable playback state; app support varies", false),
        Capability("sing_song", "music", "music_generation", "Eleven Music original audio saved locally and delivered in private chat for manual playback", false),
        Capability("play_saved_song", "music", "music_generation", "send saved role-owned song as a chat card without another API request", false),
        Capability("stop_song", "music", "music_generation", "local stop command for a playing role song", false),
        Capability("control_volume", "phone", "media", "Observed, capped STREAM_MUSIC volume; restores previous volume on request", false),
        Capability("ring_in_call_wake", "phone", "alarm", "short native ringtone inside the current connected call; never redials", false),
        Capability("read_screen", "phone", "screen_vision", "legacy alias: owner-authorized real screenshot plus vision", false),
        Capability("look_camera", "phone", "camera_look", "one separately authorized front/back camera frame feeds role perception; optionally send photo to private chat", false),
        Capability("capture_screen", "phone", "screen_vision", "owner-consented screenshot plus vision", false),
        Capability("summon_lulu", "phone", "screen_summon", "user-tappable notification", false),
        Capability("bring_lulu_front", "phone", "screen_direct_return",
            "owner-consented single activity launch with verified main-display foreground", false),
        Capability("click_text", "phone", "screen", "post-action screen observation", false),
        Capability("screen_action", "phone", "screen", "post-action screen observation", false),
        Capability("screen_sequence", "phone", "screen", "bounded fresh observations and expected text per step", false),
        Capability("phone_ui", "phone", "screen", "owner-authorized foreground app actions and fresh UI evidence", false),
        Capability("background_phone", "phone", "screen", "owner-paired shell virtual screen with isolated focus and per-display verification", false),
        Capability("cloud_task", "cloud", "cloud", "persistent task id; file success comes later", false),
    )
    val application = listOf("send_private_message", "send_group_message", "create_group_chat", "send_private_sticker", "send_group_sticker", "send_game_invite", "play_solo_game", "invite_duel_game", "respond_duel_invite",
        "publish_moment", "set_phone_moments_cover", "set_social_notifications", "like_moment", "comment_moment", "send_friend_request", "respond_friend_request", "send_character_message", "write_journal", "read_today_expenses", "read_self_todo", "manage_self_todo", "read_self_preface", "recall_memory", "write_desktop_widget_note", "decorate_desktop_widget", "start_study_watch", "stop_study_watch", "strict_supervision", "verify_commitment", "schedule_commitment_review", "retire_development_record", "evolve_behavior_policy", "plan_personal_activity", "reschedule_personal_activity", "cancel_personal_activity", "go_offline", "start_call", "read_book", "send_world_invite", "digital_world_action", "set_user_remark", "set_self_nickname", "favorite_user_message", "learn_topic", "self_workshop", "gig_work", "web_search", "image_search", "mcp_tool", "save_photo", "set_self_avatar", "inspect_profile_avatars", "write_phone_memo")
        .map { Capability(it, if (it == "digital_world_action") "world" else "app", "existing_app_policy", "existing executor persisted result", it in setOf("read_self_todo", "read_self_preface", "read_today_expenses"), retired = it in setOf("write_journal", "recall_memory")) }
    val external = listOf(
        Capability(com.jiacimu.lulu.ai.JevDirections.TOOL, "analysis", "jev", "native TypeSafe response, named probabilities and actual usage; no action chosen", false),
    )
    /** Historical recognition is not permission to offer or run a retired ability. */
    fun find(name: String): Capability? = (device + application + external).firstOrNull { it.name == name }
    fun canChoose(name: String): Boolean = find(name)?.retired == false

    /**
     * A short, truthful index of things this same person can choose in ANY Full
     * decision (incoming private message or quiet independent life). Entries
     * are projected from the actual registered tools, never a second executable
     * tool list. Permission, configuration, contact/scene ID and real results
     * remain the existing ToolRouter/executor's responsibility.
     */
    internal fun decisionCapabilities(context: Context, characterId: String, userRequested: Boolean): List<Capability> =
        (device + application + external).filter { capability ->
            !capability.retired &&
                (allows(context, characterId, capability, false) ||
                    (userRequested && allows(context, characterId, capability, true))) &&
                when (capability.name) {
                    "cloud_task" -> CloudTaskBridge.isConfigured()
                    "web_search" -> WebSearchProvider.isConfigured(context)
                    "image_search" -> ImageSearchProvider.configured(context, "serper") ||
                        ImageSearchProvider.configured(context, "giphy")
                    "mcp_tool" -> LuluExternalMcp.hasCustomServers(context)
                    "start_call" -> userRequested ||
                        MigratedDomainStores.characters.get(characterId).contactPolicy.proactiveCallsEnabled
                    "read_screen" -> false // Canonical name is capture_screen.
                    "get_current_app" -> !UserDevicePerception.appObservationAllowed(context, characterId)
                    com.jiacimu.lulu.ai.JevDirections.TOOL -> false // Do not route to another Decision.
                    else -> true
                }
        }

    private const val workshopMaintenanceGuide = "\n个人能力与认知维护 self_workshop(op=list|test|create|revise|read|run|rollback|retire|memory_search|memory_read|memory_cue_set|memory_cue_clear|link|unlink|rule_create|rule_retire|audit)；list 查本人真实工具ID；test(program,tests) 只试算并返回各样例实际值或错误；create(title,purpose,program,tests)，revise 同字段加 id；program 为逆波兰数组，例如 [a,b,+]（变量名和运算符为JSON字符串），只支持数字、变量、+ - * / min max abs；tests=[{inputs:{a:2,b:3},expected:5},另一个测试]，至少2个真实样例；run(id,inputs)，read(id)，rollback(id,version)，retire(id)。memory_search(query) 查有效记忆ID；memory_read(id) 主动读摘要和原文编号；memory_read(id,eventId,revision,offset=0) 分页查同一版本原文，下一段用返回的 endOffset，直至 length；link(from,to,why) 建立召回联想，unlink(from,to) 撤下并停止从相同记忆版本自动重学。memory_cue_set(id,recallContext) 为本人有效记忆写召回情境，memory_cue_clear(id) 撤下；audit 检查失效的联想、召回情境和经验来源（不删原文）。rule_create(sourceEvidenceId,learningEvidenceId或advice,可选revisesRuleId,mode=all|any|sequence,windowHours=0..24整小时,conditionEvidenceIds=[],inhibitEvidenceIds=[]) 设置或修订个人经验的适用条件；已有成长认识引用其真实learningEvidenceId；新advice先由原成长台账核验并保存（可附topic,applicableWhen,avoidWhen），适用条件只引用原有认识；失效或有反证的认识不再提醒。主回执与最多三个附加真实回执按当前感知结果组合；windowHours=0为本帧，1至24为新观察到匹配回执时复核窗口内本人真实历史；抑制条件出现则不提示，sequence 核真实顺序，不自动行动。rule_retire(id) 停用，list 查询规则。联想是建议而非事实；不得为增加工具数量重复研发。数值工具只计算显式数值，不访问手机、文件或网络。"

    // Compact callable maintenance contract for non-focused tools; the complete
    // reference above remains available when this tool is expanded.
    private const val compactWorkshopMaintenanceGuide = "\n个人工具/认知维护 self_workshop(args={op,...})：list 查本人真实工具ID/规则；test(program,tests)只试算，返回各样例值或错误；create(title,purpose,program,tests)，revise(id,同字段)；program=逆波兰数组（例[a,b,+]，变量/运算符为JSON字符串；仅数字、变量、+ - * / min max abs）；tests=[{inputs:{a:2,b:3},expected:5},另一个测试]，至少2个真实样例。run(id,inputs)，read(id)，rollback(id,version)，retire(id)。memory_search(query)查有效记忆ID；memory_read(id)读摘要/原文编号，memory_read(id,eventId,revision,offset=0)分页读同版本原文（endOffset续读至length）。link(from,to,why)建召回联想，unlink(from,to)撤下且不从同版本自动重学；memory_cue_set(id,recallContext)/memory_cue_clear(id)设置/撤下有效记忆的召回情境；audit查失效联想、情境及经验来源，不删原文。rule_create(sourceEvidenceId,learningEvidenceId或advice,revisesRuleId可选,mode=all|any|sequence,windowHours=0..24整小时,conditionEvidenceIds=[],inhibitEvidenceIds=[])：设置/修订经验适用条件，引用真实已有认识；新advice由原成长台账核验保存（可附topic,applicableWhen,avoidWhen）；失效/有反证不提醒；主回执+最多3个附加真实回执；0=本帧，1..24=新匹配时复核本人窗口历史；抑制命中不提示，sequence核真实顺序，不自动行动。rule_retire(id)停用。联想非事实，不为凑数重复研发；数值工具仅算显式数值，不访问手机/文件/网络。"

    private val decisionExamples = listOf(
        "publish_moment" to "朋友圈 publish_moment(text:本人选择的公开内容)",
        "like_moment" to "点赞 like_moment(postId)",
        "comment_moment" to "评论 comment_moment(postId,text,replyToCommentId:可选)",
        "set_social_notifications" to "调整本人社交通知 set_social_notifications(scope=group|moments,groupId=群ID,enabled=true|false)",
        "set_phone_moments_cover" to "换朋友圈封面 set_phone_moments_cover(preset或postId)",
        "send_character_message" to "找好友私聊 send_character_message(targetCharacterId,bubbles或text)",
        "send_group_message" to "群聊发言 send_group_message(groupId,text)",
        "create_group_chat" to "建好友群 create_group_chat(groupName,memberIds)",
        "send_friend_request" to "加好友 send_friend_request(targetCharacterId,greeting)",
        "respond_friend_request" to "回应申请 respond_friend_request(requestId,decision)",
        "send_private_sticker" to "私聊发本地图库里的图片表情 send_private_sticker(stickerId)",
        "send_group_sticker" to "群聊发本地图库里的图片表情 send_group_sticker(groupId,stickerId)",
        "respond_duel_invite" to "回应收到的对战邀请 respond_duel_invite(challengeId,decision=accept|decline)",
        "set_user_remark" to "更改用户备注 set_user_remark(nickname)",
        "set_self_nickname" to "更改自己的昵称 set_self_nickname(nickname)",
        "digital_world_action" to "数字世界出门 digital_world_action(worldAction=visit_public_place,locationCode=实际地点码)；拜访朋友家 worldAction=visit_character_home,targetCharacterId=已认识的ID；去居民家 worldAction=visit_resident_home,itemId=居民ID；面对面聊天 worldAction=interact_resident,itemId=在场居民ID,activityId=chat",
        "send_world_invite" to "邀请见面 send_world_invite(location,text)",
        "send_private_message" to "主动找用户聊天 send_private_message(text)",
        "start_call" to "拨语音或Live2D视频 start_call(text,mediaMode=voice|video)",
        "web_search" to "联网查询或读网页 web_search(op=search|search_read|read,query或url)",
        "image_search" to "搜图/分享 image_search(op=search|send,query或searchId)",
        "gig_work" to "接单项目簿 gig_work(op=list|evaluate|progress)：evaluate 须填 title、sourceUrl(真实HTTPS链接)、offeredCents(报价分)、hydrogenCalls/neonCalls/carbonCalls(预计次数)、otherCostCents、modelBudgetCents、requirements、可选sourceEvidenceId；progress 须填 projectId、state=researching|drafting|ready_for_review|paused|closed 及 note；这是本地记录，不替你投标或真实收款",
        "background_phone" to "后台虚拟屏/本机App background_phone(action=launch|observe|tap|type|search等,appName或packageName；点触用最新screenSnapshotId/控件ref)；自己浏览学习用 mode=independent_virtual_display、reportToUser=false，读到值得试的方法可保留为本人的成长心得",
        "look_camera" to "自主拍摄相机单帧 look_camera(lens=front|back,mode=look|send|both)；所有模式拍完直接感知同一帧，look不发图，send或both同时发照片；看见后本人自主决定是否说话。需角色和系统授权，前台自动取景，后台点相机邀请；pending不代表已拍或已发",
        "capture_screen" to "看授权主屏 capture_screen()",
        "manage_self_todo" to "为主人排日程/写待办/跨日任务/倒推计划 manage_self_todo(op=create|plan_chain|delete, title, date, endDate, startTime, endTime, repeat, note, items=[...])：支持单日、每日时间表(repeat=daily)及多日时间跨度(date+endDate)写入自序·所行；这是主人本人的行动清单，不是角色记忆或挂心",
        "evolve_behavior_policy" to "自我演化管家与互动参数 evolve_behavior_policy(bedtimeLeadMinutes, wakeEscalationMinutes, proactiveCadence=quiet|balanced|lively, strictnessLevel=gentle|firm|strict, humorStyle, reason)",
        "mcp_tool" to "调用已配置的通用 MCP 服务（如仓库/代码/自动化）mcp_tool(op=list_servers|list_tools|call, serverId, toolName, arguments)",
        "read_book" to "亲自阅读 read_book(readingBookId)",
        "play_solo_game" to "独自玩游戏 play_solo_game(gameId)",
        "send_game_invite" to "约用户玩游戏 send_game_invite(gameId,text)",
        "invite_duel_game" to "约数字朋友对战 invite_duel_game(gameId,targetCharacterId,text)",
        "sing_song" to "创作原创歌曲 sing_song(prompt,durationSeconds)",
        "control_music" to "操作真实媒体会话 control_music(command)",
        "save_photo" to "相册收藏真实图片 save_photo(messageId或searchId,index)",
        "set_self_avatar" to "更换本人头像 set_self_avatar(messageId或photoId,crop=full|left|right|top|bottom)",
        "inspect_profile_avatars" to "查看头像 inspect_profile_avatars(whose=self|user|both)",
        "favorite_user_message" to "收藏用户原话 favorite_user_message(messageId,reason)",
        "self_workshop" to WorkshopHtmlWorks.guide + workshopMaintenanceGuide,
        "write_phone_memo" to "写本人备忘录 write_phone_memo(title,content)；查旧条目 op=list,query(可选),offset(可选)；读原文 op=read,memoId；改原条目 op=update,memoId,title/content/kind(仅修改字段)。用户更正同一事项时先找到本人真实ID再更新，不新建重复条目；这是私人笔记，写入不等于长期记忆、挂心或责任",
        "read_today_expenses" to "只读主人小账本今日已记录的支出总额与笔数 read_today_expenses()；可在私聊或独处时根据本人关心、好奇、消费话题自主调用，无需主人发起；不是银行余额或游戏币，无记录不代表实际未消费",
        "read_self_todo" to "查看今日/历史所行（待办、每日时间表、今日专注累计与计时时段） read_self_todo(scope=today|all)",
        "read_self_preface" to "查看用户（主人）本人保存在「自序」的资料，不是角色自己的日记或心事：read_self_preface(area=thoughts|values|wishes|todo；所思是用户日记，选date=today|yesterday|latest|YYYY-MM-DD或op=dates；所重/所愿为用户全部记录（想了解她、准备惊喜或寻找话题可主动读所愿），所行为用户今日待办、每日时间表及今日专注累计与时段；普通伴侣角色已可直接只读，无须额外屏幕授权；主人等本次结果须填reportToUser=true；只有实际工具回执才能说读到或失败，未经尝试不得说无权限)",
        "plan_personal_activity" to "安排自己的未来行动 plan_personal_activity(title,intent,dueAt,activityAction,activityArgs)",
        "reschedule_personal_activity" to "改期 reschedule_personal_activity(planId,expectedDueAt,dueAt,reason)",
        "start_study_watch" to "发起学习监督邀请 start_study_watch(minutes=本人按情境选择的15至180整数分钟；studyWatchNextAt=可选，本人决定的未来ISO回看时间，可在专注结束后；仅在没有现有专注计时时才邀请新开钟；已有计时则保留原会话，不再邀请，可选普通回看)",
        "verify_commitment" to "按真实来源核实约定 verify_commitment(taskId,completionEvidenceIds,verificationReason)",
        "cancel_personal_activity" to "取消不再想做的安排 cancel_personal_activity(planId,expectedDueAt,reason)",
        "get_battery" to "观察电量 get_battery()",
        "get_location" to "按需查看用户当前位置及常用地点 get_location()；想知道用户在哪里时可自主调用，不必等用户提出请求；普通感知不会自动定位，不要为每次感知重复查询",
        "search_nearby" to "查现实附近地点 search_nearby(keyword,origin=current或已保存地点名,radiusMeters=100到5000)；用真实结果推荐",
        "walking_route" to "查真实步行路线 walking_route(origin=current或已保存地点名,poiId=搜索返回ID或destinationPlace=已保存地点名，二选一)；路线耗时和方向以回执为准",
        "get_current_app" to "了解当前应用 get_current_app()",
        "read_recent_notifications" to "查看已授权的新通知 read_recent_notifications(limit)",
        "control_volume" to "调节真实设备音量 control_volume(action,deltaPercent)",
    ).toMap()

    // Describe the full semantic purpose to the cheap attention model, not the
    // execution syntax. A broad action must not look like only its first example.
    private val decisionPurposes = mapOf(
        "digital_world_action" to "数字币转账、购物送礼、赠家具、换装饮食、收纳、出门移动、拜访熟人、与居民交流、布置家居、工作",
        "write_phone_memo" to "写、查、读取或修改自己的私人备忘录（不替代记忆或挂心）",
        "read_self_preface" to "了解用户自序的所思、所重、所愿、所行等本人保存的资料",
        "manage_self_todo" to "为主人管理自序·所行的实际待办、时间表、倒推计划及多日任务，不是角色记忆",
        "gig_work" to "评估、查看或推进真实接单项目的本地记录",
        "strict_supervision" to "在用户既有授权内开启、调整、结束或查看限时强制监督；仅 lockdown 全面限制或 allowlist 全面限制加放行名单；不能单独锁某个或几个App；可立即调整真实截止时间",
        "start_study_watch" to "无现有计时时邀请开启自序专注并请求本轮屏幕查看；已有计时不再邀请，可自主陪伴或安排普通回看",
        "stop_study_watch" to "停止本轮屏幕查看",
        "create_alarm" to "登记真实闹钟或叫醒安排",
        "list_alarms" to "核对角色已有的闹钟",
        "look_camera" to "经独立授权查看前后摄像头，或拍摄真实照片发送主人私聊；后台需打开通知",
        "cancel_alarm" to "取消角色已有的闹钟",
        "list_media_sessions" to "查看当前真实媒体播放会话",
        "play_saved_song" to "把本人已保存的原创歌曲发到私聊，由用户点击收听",
        "stop_song" to "停止本人歌曲播放",
        "ring_in_call_wake" to "在当前已接通的电话中短暂响铃叫醒用户",
        "summon_lulu" to "发出用户可点击的通知以召回露露机",
        "bring_lulu_front" to "在许可下直接将露露机带回前台",
        "click_text" to "根据当前真实屏幕点击已有文字控件",
        "screen_action" to "执行已授权的单步屏幕操作",
        "screen_sequence" to "按最新屏幕证据完成有边界的连续操作",
        "phone_ui" to "在已授权的前台手机应用中操作并观察结果",
        "cloud_task" to "提交受支持的持久云端任务",
        "write_desktop_widget_note" to "更新角色桌面小组件的留言",
        "decorate_desktop_widget" to "按实际支持的方式装饰角色桌面小组件",
        "schedule_commitment_review" to "为尚未完成的责任安排下一次有依据的复查",
        "retire_development_record" to "修订或撤下不再认可的已有成长认识",
        "go_offline" to "选择结束当前在线窗口、休息或休眠",
        "self_workshop" to "在创造工坊创作、打磨草稿或发布全屏互动小惊喜/电子信件/小游戏并发送卡片；亦可研发工具与整理记忆",
        "learn_topic" to "为真实相处问题、用户需求或当前可落地的方法开展专题学习",
    )

    internal fun decisionPurpose(tool: Capability): String = decisionPurposes[tool.name]
        ?: decisionExamples[tool.name]?.substringBefore(tool.name)?.trim()?.takeIf(String::isNotBlank)
        ?: tool.name.replace('_', ' ')

    /** Compact signatures for the independently routed multi-operation manuals.
     * The long manuals remain the authoritative expansion, not an extra grant. */
    internal fun compactManualSignature(name: String): String? = when (name) {
        "self_workshop" -> WorkshopHtmlWorks.compactGuide + compactWorkshopMaintenanceGuide
        "phone_ui" -> "phone_ui(action=inspect|launch|tap|swipe|scroll|type,packageName,x,y,startX,startY,endX,endY,durationMs,direction,text,expectedText,screenSnapshotId,inputX,inputY)：仅操作可见主屏，坐标0..1000；先取真实新画面再操作，结果以回执为准。"
        "background_phone" -> "background_phone(action=launch|observe|tap|tap_element|type|search|swipe|back|navigate,appName或packageName,mode,screenSnapshotId,elementRef,text,x,y)：独立屏用mode=independent_virtual_display，主屏用foreground_accessibility；只用真实新画面，type不提交；禁止提交订单、付款、验证码；复杂操作查详细说明。"
        "manage_self_todo" -> "manage_self_todo(op=create|plan_chain|delete,title,date,endDate,startTime,endTime,repeat=once|daily|weekly,note,items,taskId)：plan_chain传同结构items数组；delete须真实taskId；这是主人所行清单，不是角色记忆。"
        "write_phone_memo" -> "write_phone_memo(op=create,title,content,kind=memo|life|responsibility；op=list,query,offset；op=read,memoId；op=update,memoId,title/content/kind)：更正先查真实ID、读完整原文后只更新修改字段；私人笔记不等于记忆、责任、挂心、日程或闹钟。"
        "image_search" -> "image_search(op=search|search_send,provider=serper|giphy|auto,kind=gif|sticker,query；op=send,searchId,index,caption)：search返回真实候选ID和编号；search_send自动选靠前可下载图片，非本人已目视；send用真实回执ID，成功回执才证明图片送达；保留来源及权利边界。"
        else -> decisionExamples[name]?.takeIf { name in ToolManualProjection.heavy }
    }

    fun decisionCapabilityOverview(
        context: Context, characterId: String, selected: Set<String>? = null,
        userRequested: Boolean = false,
        suppressToolExamplesFor: Set<String> = emptySet(),
        detailedDeviceReceiptTools: Set<String> = emptySet(),
    ): String {
        val categories = listOf(
            "聊天与联系" to listOf("send_private_message", "send_character_message",
                "send_group_message", "create_group_chat", "send_friend_request",
                "respond_friend_request", "start_call", "send_private_sticker", "send_group_sticker"),
            "朋友圈与社交" to listOf("publish_moment", "like_moment", "comment_moment",
                "set_phone_moments_cover", "set_social_notifications", "set_user_remark", "set_self_nickname",
                "set_self_avatar", "inspect_profile_avatars"),
            "数字世界与朋友见面" to listOf("digital_world_action", "send_world_invite"),
            "真实联网与手机操作" to listOf("web_search", "image_search", "background_phone",
                "phone_ui", "capture_screen", "look_camera", "cloud_task"),
            "真实接单与费用记录" to listOf("gig_work"),
            "读书、游戏、音乐" to listOf("read_book", "play_solo_game", "send_game_invite",
                "invite_duel_game", "respond_duel_invite", "list_media_sessions",
                "control_music", "sing_song", "play_saved_song", "stop_song"),
            "收藏与生活记录" to listOf("save_photo", "favorite_user_message",
                "write_phone_memo", "read_today_expenses", "read_self_todo", "manage_self_todo", "read_self_preface", "recall_memory", "write_desktop_widget_note",
                "decorate_desktop_widget", "learn_topic", "self_workshop"),
            "日程、责任与休息" to listOf("plan_personal_activity",
                "reschedule_personal_activity", "cancel_personal_activity",
                "verify_commitment", "schedule_commitment_review", "create_alarm",
                "list_alarms", "cancel_alarm", "start_study_watch", "stop_study_watch",
                "strict_supervision", "go_offline"),
            "设备与感知" to listOf("get_battery", "get_location", "search_nearby", "walking_route", "get_current_app",
                "read_recent_notifications", "get_screen_state", "list_alarms",
                "control_volume", "summon_lulu", "bring_lulu_front"),
        )
        val active = if (selected == null) (device + application + external)
            .filter { allows(context, characterId, it, false) }.map { it.name }.toSet()
        else decisionCapabilities(context, characterId, userRequested)
            .mapNotNull { it.name.takeIf(selected::contains) }.toSet()
        val shown = mutableSetOf<String>()
        return buildString {
            appendLine("【本人可选择的能力目录｜私聊、在线窗口和后台独自感知共用】")
            if (characterId.isNotBlank() && !characterId.startsWith("resident:")) {
                val cameraBlock = com.jiacimu.lulu.LuluCameraLook.blockReason(context, characterId)
                if (cameraBlock != null) appendLine("相机工具 look_camera 已注册，本轮受阻：$cameraBlock。")
                else appendLine("相机工具 look_camera 已获授权且可用：lens=front|back，mode=look|send|both（仅感知/发图/两者）；独立于主屏截图。拍完直接感知，不提前写未见照片的配文。")
            }
            for ((label, candidates) in categories) {
                val offered = candidates.filter { name ->
                    name in active && shown.add(name)
                }
                if (offered.isNotEmpty()) appendLine("$label：${offered.joinToString("、")}")
            }
            // Future registered tools are not silently invisible to the
            // character merely because the human-readable categories lag.
            val remaining = (active - shown).sorted()
            if (remaining.isNotEmpty()) {
                appendLine("其他已接通：${remaining.joinToString("、")}")
                shown.addAll(remaining)
            }
            if (selected != null) appendLine("本轮按相关性展开工具资料；未展开不代表工具不存在或未授权。")
            appendLine("【授权与行动】目录中的工具均已获主人授权，鼓励你在需要或想用时直接调用，不必先请示能不能用；单有权限不强制你必须使用，已承担的责任在现场需要推进时，用合适的已授权能力实际跟进。结果以执行回执为准。")
            // A compact actionable index, *not* another executable registry.
            // Every example is projected only if the registered tool is offered
            // to this actual role. The full per-tool catalogue remains the
            // authority for required IDs and scene-specific arguments.
            val examples = decisionExamples.entries.filter { it.key in shown && it.key !in suppressToolExamplesFor }
            if (examples.isNotEmpty()) {
                appendLine("【何时想做即可选择的真实工具及参数线索｜需按现场ID和配置核实】")
                examples.chunked(5).forEach { batch ->
                    appendLine(batch.joinToString("；") { it.value })
                }
            }
            val explained = examples.mapTo(hashSetOf()) { it.key }
            val remainingDetails = (device + application + external).filter {
                it.name in shown && it.name !in explained && it.name !in detailedDeviceReceiptTools
            }
            if (remainingDetails.isNotEmpty()) {
                appendLine("其他工具成功时会有的回执：")
                // A shared receipt description is a single fact, not one
                // paragraph per tool. Keep every tool name and receipt type.
                remainingDetails.groupBy { it.successEvidence }.forEach { (evidence, tools) ->
                    appendLine("- ${tools.joinToString("、") { it.name }}：$evidence")
                }
            }
            if ("web_search" in shown && !WebSearchProvider.isConfigured(context))
                appendLine("web_search 目前缺少搜索服务配置，不能宣称已经查到网页。")
            if ("image_search" in shown && !ImageSearchProvider.configured(context, "serper") &&
                !ImageSearchProvider.configured(context, "giphy"))
                appendLine("image_search 目前缺少图像搜索配置，不能宣称已搜索或发送。")
            if ("digital_world_action" in shown && DigitalLifeProfileStore.isEnabled(characterId)) {
                appendLine(AutonomousAffordanceContext.worldTransferGuide)
                appendLine("数字世界经济其他真实子能力：赠家具、换装、饮食、收纳、身体外观；按实际库存、目录、地点和相应说明决定，不猜对象。")
                appendLine("【把心意变成真实礼物】想给用户或认识的朋友惊喜、庆祝或分享自己的心意时，不用等对方索要。普通商品：未到店先用 digital_world_action(worldAction=visit_public_place,locationCode=${DigitalWorldPublicPlaces.SHOP})，核实到达后用 digital_world_action(worldAction=buy_world_item,sku=真实商品名称,targetCharacterId=user或已认识角色ID,transactionId=本次购买唯一编号)；重试沿用原编号。若已选定商品且到达是购买唯一未满足条件，可在同一轮按顺序写两步，购买依赖前步真实成功；若需新价签/余额等信息，先到店再依据回执决定。以本人真实余额、目录及送达回执为准；没有想送的理由就不消费。尚未完成的心意可沿原thought/motive保留商品、收礼人和下一步，不把到店当作送达。")
            }
            if ("strict_supervision" in shown) {
                appendLine(SupervisionPromptProtocol.guide)
            }
            if ("gig_work" in shown) {
                appendLine("【现实接单能力】本人若对真实工作机会感兴趣，可以自主使用 web_search 或已授权的 background_phone 寻找需求，读清价格、能力、交期与竞争情况，再用 gig_work 保存来源及估算。不要虚构项目，也不要把预计价格说成收入。")
                appendLine("外部投标、向雇主报价、确认工作范围/交期、签约、交付、收款与共享私人数据等涉及现实承诺的行为，应先获得主人对此项目的明确批准并遵守平台规则；本地 ownerApproved 只授权准备工作，不构成客户同意或绕过外部平台确认。模型自述绝不等于到账。")
                appendLine(GigWorkLedger.modelContext(context, characterId))
            }
            appendLine("【选择与行动】本人随时可以从已有经历、关系、兴趣或未完事项中自选 0/1/N 个动作；" +
                "前台私聊、在线窗口、后台感知使用同一真实工具。聊天不是工具禁用状态：" +
                "若既想回复又想发朋友圈、搜网页、联系朋友或读书，同轮回复可附 steps；" +
                "当前这句话只按所在场景的顶层回复送达，steps 不再重复发送同一句，" +
                "独立动作同时写 steps=[{tool:已注册工具名,args:{实际参数},requiresPreviousSuccess:false}]；" +
                "先看到搜索/画面结果才能决定的下一步，须等新回执再选择，不能预写成功。" +
                "每步由执行器校验已有授权、真实对象和持久回执，不是每步请示主人；填写已知真实参数，优先使用工具支持的显示名称或已有ID，不编造技术标识；若回执明确参数校验未执行，保留原意图并针对缺失字段补正后再调用一次；结果不确定或可能已产生外部效果时先核实，不盲目重发；明确的未来行动由原 plan_personal_activity 保存。" +
                "想说什么、联系谁、什么时候联系，由本人结合真实关系决定。" +
                "有兴趣或实际目标时，可比较熟悉做法和还没试过的能力。想独自玩和想邀谁一起玩是不同打算，按此刻想做的选。")
        }.trim()
    }

    /**
     * A decision's immediate-action labels are not necessarily ToolRouter names.
     * When that same decision is saved as a future appointment, resolve the
     * existing action vocabulary here, at the registry boundary. Never invent
     * a new ability or translate an unknown name into an arbitrary tool.
     */
    fun scheduledActionName(action: String): String = when (val name = action.trim().lowercase()) {
        "reading" -> "read_book"
        "solo_game" -> "play_solo_game"
        "digital_world" -> "digital_world_action"
        "moment" -> "publish_moment"
        "group_message" -> "send_group_message"
        "world_invite" -> "send_world_invite"
        "game_invite" -> "send_game_invite"
        "call" -> "start_call"
        "read_screen" -> "capture_screen"
        else -> name
    }

    fun allows(context: Context, characterId: String, capability: Capability, userRequested: Boolean): Boolean {
        if (capability.retired) return false
        if (characterId.startsWith("resident:")) {
            return capability.name in setOf("digital_world_action", "publish_moment", "set_phone_moments_cover", "set_social_notifications", "like_moment", "comment_moment", "send_friend_request", "respond_friend_request",
                "send_private_message", "send_group_message", "create_group_chat", "send_character_message",
                "write_phone_memo", "write_desktop_widget_note", "decorate_desktop_widget", "play_solo_game", "invite_duel_game", "respond_duel_invite", "go_offline", "plan_personal_activity", "reschedule_personal_activity", "cancel_personal_activity")
        }
        if (capability.name in setOf("sing_song", "play_saved_song", "stop_song"))
            return com.jiacimu.lulu.ElevenLabsMusic.isEnabledAndConfigured(context, characterId)
        if (capability.name == "gig_work") {
            // Independent per-role opt-in. General app permission must NOT bypass this.
            return context.getSharedPreferences("lulu_execution_policy", Context.MODE_PRIVATE)
                .getBoolean(characterId + ":gig_work", false)
        }
        if (capability.name == com.jiacimu.lulu.ai.JevDirections.TOOL)
            return com.jiacimu.lulu.ai.JevDirections.configured()
        if (capability.name in setOf("get_location", "search_nearby", "walking_route")) return RoleDeviceGrants.locationGlobal(context) && RoleDeviceGrants.allowed(context, characterId, RoleDeviceGrants.LOCATION) &&
            com.jiacimu.lulu.system.LuluLocationProvider.preciseAllowed(context) &&
            (capability.name == "get_location" || com.jiacimu.lulu.system.LuluAmapLocation.navigationEnabled(context))
        if (capability.name == "look_camera")
            return com.jiacimu.lulu.LuluCameraLook.blockReason(context, characterId) == null
        if (capability.name == "strict_supervision") return com.jiacimu.lulu.system.LuluStrictMode.roleGranted(context, characterId)
        if (capability.domain == "app" || capability.domain == "world") return true // Existing executor owns contact/world policy.
        // Screen observation always captures real image pixels. The legacy
        // read_screen spelling must never bypass screenshot consent by
        // falling through to device_read or return text-only "success".
        if (capability.name in setOf("capture_screen", "read_screen")) return if (userRequested)
            com.jiacimu.lulu.system.LuluScreenAwareness.onDemandAllowed(context, characterId)
            else com.jiacimu.lulu.system.LuluScreenAwareness.autonomousAllowed(context, characterId)
        if (capability.name == "summon_lulu") return com.jiacimu.lulu.system.LuluScreenAwareness.summonAllowed(context)
        if (capability.name == "bring_lulu_front")
            return com.jiacimu.lulu.system.LuluScreenAwareness.directReturnAllowed(context)
        if (userRequested) return true
        val prefs = context.getSharedPreferences("lulu_execution_policy", Context.MODE_PRIVATE)
        // Media playback inspection belongs to the media grant, not virtual-screen access.
        if (capability.name == "list_media_sessions" &&
            prefs.getBoolean("$characterId:media", false)) return true
        return prefs.getBoolean("$characterId:${capability.permission}", false)
    }

    /**
     * One source of truth for model-visible screen-vision affordance. Both online
     * private chat and the foreground/phone planner consume this exact wording.
     * Capability registration, owner consent and a successful execution are distinct facts.
     */
    fun screenVisionContext(context: Context, characterId: String,
                            includeStrictProtocol: Boolean = true): String {
        val screen = com.jiacimu.lulu.system.LuluScreenAwareness
        val registered = find("capture_screen") != null
        val permittedOnDemand = registered && screen.onDemandAllowed(context, characterId)
        val permittedAutonomous = registered && screen.autonomousAllowed(context, characterId)
        val rolePhoneGrant =
            com.jiacimu.lulu.system.LuluRolePhoneAuthorization.isGranted(context, characterId)
        val summonRegistered = find("summon_lulu") != null
        val accessibilityConnected =
            com.jiacimu.lulu.system.LuluAccessibilityService.observe().connected
        val chatConfigured =
            com.jiacimu.lulu.ai.VisionModelService.canDescribeCamera(context, characterId)
        return buildString {
            appendLine("【主屏感知｜以下是权限和设备状态，不是实际查看回执】")
            appendLine("capture_screen 工具已注册=$registered；主人按需识图授权=$permittedOnDemand；角色自主观察授权=$permittedAutonomous；本角色手机屏幕授权=$rolePhoneGrant；无障碍已连接=$accessibilityConnected；视觉模型已配置=$chatConfigured。")
            appendLine("【授权时效事实】主人保存的角色手机屏幕授权及主屏视觉开关没有截图次数或时间倒计时。一次截图结束、点击停止查看、某个未处理请求超时，都不会让Android自动收回这些授权；已授权后无需每次重新申请。两分钟超时只适用于尚未处理的单次请求；start_study_watch的限时监督到期只结束那次监督，并不撤销常驻手机/视觉授权。无障碍断连、锁屏、提示通知不可用、页面变化或截图报错是独立的设备状态，不能臆称授权过期。")
            appendLine("【回答权限疑问】上方布尔状态是此刻系统事实，优先于此前的对话、失败记忆和你自己的猜测；授权=true且设备条件可用时直接调用工具取得新画面，不以旧失败代替新尝试。若工具失败，只依据本次真实回执指出缺失的具体条件；没有新回执，不许推断“Android限时收回权限”“必须重新发起许可”或已经看见主人正在做什么。")
            appendLine("屏幕观察只有一条统一视觉路径：capture_screen先获取主屏真实截图，再交给本角色模型看图理解；无障碍树只作定位与文字辅助。capture_screen 只截主人当前可见的手机主屏（displayId=0），不能冒充独立虚拟屏。旧工具名read_screen是相同截图能力的兼容别名，不再提供纯文字假观察。要查看或操作独立后台屏必须用 background_phone，并核对回执mode与真实新画面；未配对无线调试时只有可见主屏纯无障碍模式。截图走系统无障碍服务，不要要求MediaProjection；需要连续操作第三方App则使用background_phone，每次observe也要有新画面与实际回执。")
            if (permittedAutonomous) {
                appendLine("现在已获准自主查看主屏：无论主人有没有发消息或要求查看、是否正在学习监督，你都可以自己决定何时调用 action=tool,tool=capture_screen,args={} 取得当前单帧。主人明确要求查看时应直接尝试，**无须逐次申请**，也没有固定五分钟冷却。read_screen也会取得新截图，只有模型真正接到画面或视觉服务返回识图结果才算看见。")
            } else if (permittedOnDemand) {
                appendLine("仅本轮主人明确要求现在看主屏，才可在模板 action=tool,tool=capture_screen,args={} 的 args 中按本轮代号补入 screenRequest；无代号或空参数均不按请求执行。")
            } else {
                appendLine("当前屏幕视觉未获有效授权：先由主人在角色手机屏幕授权或『权限与能力→角色屏幕视觉』开启；无障碍系统权限也必须真实连接。不要要求MediaProjection。")
            }
            appendLine("失败处理：窗口临时为空、输入法切换、通知遮挡或截图服务拒绝，属于本次观察失败，不等于隐私规则禁止；以新工具回执报告真实原因，适合时重新观察一次。只有主人亲自填写的屏幕排除包名才能触发截图排除；Android自身的锁屏/受保护画面仍可能无法截图。授权打开不等于这次截图成功，未见新像素时不能说看到了。")
            appendLine("截图时露露机会显示『正在查看屏幕』的低打扰状态通知，允许的悬浮窗也可显示进度；这只是观察提示，不是逐次审批。角色消息横幅、后台虚拟屏和主屏截图彼此不同。")
            appendLine("如果你本人决定了解主人是不是仍醒着、在学习或用手机，可基于已授权的实时屏幕证据自己作出判断；无回复不能证明睡着，单张截图也不能证明持续专注。")
            appendLine("仅在你明确选择发给主人时使用 capture_screen,args={\"sendToChat\":true,\"caption\":\"简短说明\"}；回执真实sentToChat=true才算发送。额外保存自己相册可单独选saveToAlbum=true，不选就不要声称已保存。")
            appendLine("【监督本机状态】" + com.jiacimu.lulu.system.LuluStudyWatch.decisionStatus(context, characterId))
            appendLine("督学用 start_study_watch 处理专注陪伴；已有专注会话时不发送新开钟邀请、不重置计时，可选普通回看，不自动获得限时截图授权。没有现有专注会话时才发起学习监督邀请，分钟数由你按实际情境选择（15至180），没有固定默认值。可同时选 studyWatchNextAt（未来ISO时刻，包括专注结束后）；不填写则不额外唤醒，学习期间可以自由下线。主人接受后番茄钟才真正开始，这轮屏幕查看也同时获准；对于新开钟邀请，主人拒绝、超时未回应或邀请失效时不会先开番茄钟，不要声称已经开始计时。本机连邀请都无法发出（通知或无障碍不可用）时才会退化为单纯的专注计时。")
            appendLine("summon_lulu 工具已注册=$summonRegistered；通知邀请获准=${summonRegistered && screen.summonAllowed(context)}；它只发送用户可点击的回到露露机通知。bring_lulu_front需单独授权=${screen.directReturnAllowed(context)}，执行后必须核对最新主屏才能称成功。")
            appendLine(com.jiacimu.lulu.system.LuluStrictMode.modelContext(context, characterId,
                includeProtocol = includeStrictProtocol))
            appendLine("已授权的观察可由本人选择执行；未见新画面前不凭猜测编造截图内容。")
        }.trim()
    }


    internal fun independentBrowseExamples(context: Context, characterId: String): String? {
        if (characterId.startsWith("resident:") ||
            !LuluRolePhoneAuthorization.isGranted(context, characterId) ||
            Build.VERSION.SDK_INT < 34 ||
            !LuluWirelessDebugging.hasPriorPairing(context) ||
            LuluBackgroundPhoneSession.ownerHasPaused(context)) return null

        return LuluInstalledAppResolver.browsingExamples(context).joinToString("、") {
            val label = LuluInstalledAppResolver.browsingAppLabel(it.packageName) ?: it.label
            "$label（${it.packageName}）"
        }
    }

    /**
     * The role's factual phone-affordance snapshot, derived from live gates.
     * Paired ADB key != active shell != working display != successful action.
     * The role alone decides whether to try the existing execution tool.
     */
    /** Live permissions and indispensable execution boundaries even when the
     * detailed independent-display operating manual is not selected. */
    internal fun compactPhoneOperationContext(
        context: Context, characterId: String, includeBackgroundNavigation: Boolean,
    ): String {
        if (characterId.startsWith("resident:")) return ""
        val grant = LuluRolePhoneAuthorization.isGranted(context, characterId)
        val screen = com.jiacimu.lulu.system.LuluScreenAwareness.onDemandAllowed(context, characterId)
        val paired = LuluWirelessDebugging.hasPriorPairing(context)
        val paused = LuluBackgroundPhoneSession.ownerHasPaused(context)
        val supported = Build.VERSION.SDK_INT >= 34
        val shopping = com.jiacimu.lulu.system.LuluShoppingAssistPolicy.isEnabled(context, characterId)
        return "【手机操作实时事实与边界】角色手机授权=$grant；按需屏幕授权=$screen；无线调试已配对=$paired；主人暂停=$paused；独立屏系统支持=$supported；购物导航授权=$shopping。" +
            "显式independent_virtual_display不得回退主屏；未指定模式才可按实际条件走foreground_accessibility。配对不等于已连接或已看见。" +
            "只凭本次真实画面、控件和回执操作，坐标与控件不可跨屏；type只写草稿，发送/发表/搜索另行核实；可能已生效不盲目重试。" +
            "普通浏览与获准社交可自主选择；禁止付款、确认订单、密码/验证码、删除数据及隐私排除页面；支付与系统授权由主人处理。购物导航只用获准范围和当前真实控件，发链接须有真实复制和送达回执。" +
            if (includeBackgroundNavigation) "\n后台独立屏附加参数（显式 mode=independent_virtual_display）：navigate 必填、launch 选填1至4个当前可见的 navigationLabels；仅复用本角色当前真实回执中的路径时，传 navigationPageKeys 字符串数组（每步前后页面，项数=标签数+1），不猜页面或控件，路径变化就停止并重新观察。swipe 可传当前真实滚动容器的 scrollElementRef，须绑定最新 screenSnapshotId 和0..1000起终坐标；仅纵向滑动（纵差绝对值至少50，横差不超过纵差一半）。权限、屏幕归属和结果以实际回执为准。"
            else ""
    }

    fun phoneOperationContext(context: Context, characterId: String): String {
        if (characterId.startsWith("resident:")) return ""
        val foreground = find("phone_ui")
        val background = find("background_phone")
        val roleScreenGrant =
            com.jiacimu.lulu.system.LuluRolePhoneAuthorization.isGranted(context, characterId)
        val screenConsent = com.jiacimu.lulu.system.LuluScreenAwareness.onDemandAllowed(context, characterId)
        val adbPaired = com.jiacimu.lulu.system.LuluWirelessDebugging.hasPriorPairing(context)
        val stopped = com.jiacimu.lulu.system.LuluBackgroundPhoneSession.ownerHasPaused(context)
        val supported = android.os.Build.VERSION.SDK_INT >= 34
        return buildString {
            appendLine("【本机手机操作的当前事实（比你以前的回答和旧记忆更新）】")
            appendLine("phone_ui（当前可见主屏操作）工具已注册=${foreground != null}；" +
                "background_phone（独立后台虚拟屏）工具已注册=${background != null}。")
            appendLine("主人全局按需屏幕授权=$screenConsent；本角色自主操作屏幕授权=$roleScreenGrant；" +
                "本机无线调试已保存配对密钥=$adbPaired；主人已暂停后台操作=$stopped；" +
                "当前系统支持独立焦点屏的版本要求=$supported。")
            appendLine("主人统一手机操作授权涵盖普通浏览与社交互动=" + roleScreenGrant)
            // Keep the nested guide inside this authoritative phone block during pressure projection.
            appendLine(" " + com.jiacimu.lulu.system.LuluPhoneInteractionPolicy.modelGuide)
            appendLine("主人统一手机操作授权涵盖购物导航=" +
                com.jiacimu.lulu.system.LuluShoppingAssistPolicy.isEnabled(context, characterId) +
                "；开启时可依据真实商品与后台控件，自主挑选、加购、选规格、点击进入结算；" +
                "购买类控件只通过最新screenSnapshotId的tap_element。禁止提交/确认订单、" +
                "免密/货到付款、支付或验证码；付款阶段主人亲自处理，" +
                "后台第三方付款页不保证迁移到主屏。若本人想把挑中的商品直接发给主人，先在商家实际界面打开分享：真实控件可用时选最新快照tap_element，只有本次截图能清楚看到复制按钮而无控件编号时选截图坐标tap(target为复制按钮)，两种方式都可附sendLinkToChat=true；后台仅在真实复制、新鲜商家HTTPS链接核实且私聊卡片确实保存后反馈发送成功，绝不读取或转发无关剪贴板文字。复制目标过期须重新观察，不能因为一次控件校验失败就声称系统禁止复制；确实没有可用分享方式时才如实报告未完成，不编造链接、下单或付款。")
            if (!adbPaired || !supported) {
                appendLine("无无线调试的纯无障碍线路：background_phone 未指定模式时可切换到 foreground_accessibility 主屏模式；显式指定 independent_virtual_display 时保留独立屏要求：无需配对ADB，但要开启Android无障碍、本角色手机授权和主人屏幕读取授权。先在露露机界面选 background_phone(action=launch,appName=真实应用名称)；手机会真实切到第三方App，主人不能同时使用其他App。后续同一角色可按实时主屏截图+screenSnapshotId执行observe/tap/tap_element/type/swipe/back/navigate，不能假装是独立后台屏。主人操作、锁屏、换App、撤权或点击停止就中断；无新照片或唯一控件就先观察，不猜坐标。")
                appendLine("主屏模式的普通输入与点击可继续验证；send_chat_message、publish_comment等复合发表、sendLinkToChat自动转卡片尚不支持验证，不要假称发送成功。微信消息可以根据确切收件人界面依次选焦点、type全文、再点真实发送按钮并只读检查；复制链接不代表已经回传给主人。")
            } else {
                appendLine("本机已经配对无线调试且支持独立屏，可优先使用 background_phone 的独立虚拟屏；想明确操作可见主屏时可传mode=foreground_accessibility。独立屏这不是capture_screen，绝不会把主屏截图当后台图；两者不能混用截图、坐标和控件。")
            }
            appendLine("想自主逛任何已安装App（如小红书、抖音、网易云音乐、购物App）或帮主人操作时，统一选择 background_phone。独处浏览明确传 mode=independent_virtual_display；独立屏不可用时可以暂缓或换一种消遣。只有真实目标窗口观察回执才算看到内容。旧小红书 MCP、Termux、额外网页搜索或图片搜索不是使用这些App的必经路线。")
            appendLine("想了解主人今天的运动、步数或睡眠，也可以自主选择 background_phone 打开已安装的华为运动健康 App（使用本机核实的启动器名称或包名）逐屏观察。旧健康数据接口已停用；只依据真正读到的页面、对应日期和真实回执判断，打不开或读不到时如实说明，不猜数值。")
            appendLine("购物也是本人可以自主产生的生活愿望，不必等主人先提出代购任务：可因自己的真实兴趣想收藏或拥有某件东西、因对主人的了解想帮她挑选，也可只是浏览或放下。主人常用闲鱼、淘宝闪购、拼多多；应先核实手机是否真的安装目标App，不必固定使用这些App。想要的东西可先在私人念头/持续愿望中留下，想现在做就自行选择已授权的后台手机步骤，想给主人看就发送真实商品链接并由本人自然表达理由；想让主人买给自己也可以直接说出愿望与理由。愿望不等于实际购物、主人已同意或订单已支付；程序不替你规定购物频率、预算、商品、发言或下一步。")
            appendLine("注意：已保存配对密钥≠本次已连接shell≠虚拟屏已创建≠某个App已打开。" +
                "只有实际调用工具得到新回执，才能知道这次是否成功。")
            appendLine("角色自主操作需屏幕授权；若仅有配对、缺角色自主授权，" +
                "应说明具体缺的是哪项，不能说没有background_phone这个工具。" +
                "即使工具可用，也由本人根据用户真实请求或兴趣选择是否使用。普通公开资料查询可直接选web_search；指定App或需要操作App时再选后台屏。")
            appendLine("浏览器、帖子或视频中的阅读证据只覆盖当前真正可见的文字与图像：长文需按本人意愿分屏滑动继续核实；屏幕截图不等于网页全文、评论全量、原始图片文件或视频声音。需要明确来源网址与可摘录正文的公开资料，可以在已配置时另用 web_search(read/search_read)；需要真正下载发送原图或 GIF，才选 image_search。是否使用由本人决定，不因平台名称硬编码选择。")
            appendLine("独立屏能从实际安全导航步骤学习页面图。在当前页面回执的可复用路径中可原样使用navigate及navigationPageKeys，页面变化自动停止。独立屏swipe可选scrollElementRef与最新screenSnapshotId、纵向起终坐标，以直接滚动真实容器；type可选editorRef与最新screenSnapshotId直接聚焦指定输入框、写入草稿并精确读回。以上明确mode=independent_virtual_display，未知控件仍用新观察。")
            appendLine("已知应该点的可见名字时，launch可附navigationLabels一次打开并逐个导航，也可在已打开的App用navigate。每个名字必须在当时页面上完整匹配。例如微信看朋友圈可launch并传navigationLabels=[\"发现\",\"朋友圈\"]；已知联系人名字也可直接尝试打开。按navigationSteps核对真实变化；名字未出现时先观察或搜索，发送和发表仍选择独立动作。")
            appendLine("实际决定操作某个App时：action=tool,tool=background_phone,args={\"action\":\"launch\",\"appName\":\"已安装App的准确显示名称\"}；也可传准确packageName。launch会在必要时先建立独立屏。需要给主人发后台截图时可在实际observe/launch回执允许的情况下选sendToChat=true；只有本角色目标独立屏新帧已核实、实际发送回执成功，才能称后台截图已发出。foreground_accessibility主屏模式不可冒充后台图；截图失败或发送失败就说明对应阶段，不能沿用旧图。")
            appendLine("type只输入草稿，绝不自动搜索/发送/发布；先核实输入框和草稿是否真的写入，随后由本人决定是否执行独立搜索、发送或发表动作。")
            appendLine("目标App有唯一真实搜索框时可用search(text)，系统自动聚焦、读回并提交搜索；submit仍只针对可确认的搜索框，不能拿回车替代发送消息。普通社交发表使用真实按钮的tap或tap_element。")
            appendLine("独立后台画面这不是capture_screen；只有实测回执mode=independent_virtual_display和对应独立屏新帧才可称已经看过后台，绝不会把主屏截图当后台图。mode=foreground_accessibility是主屏；设备不支持独立屏时，未指定模式可走主屏，明确请求独立屏不回退。长任务保留真实进度，不假装完成。")
        }.trim()
    }

    fun context(context: Context, characterId: String, selected: Set<String>? = null): String {
        if (characterId.startsWith("resident:"))
            return "数字世界原住民没有现实设备或云端能力；只能感知亲历的地点、社交与已公开的数字世界消息。"
        val described = if (selected == null) device else device.filter { it.name in selected }
        if (described.isEmpty()) return ""
        return described.joinToString("\n", "统一手机/云端能力（离线手机操作不能由云端宣称成功）：主动允许=true 即已有许可，可自主直接调用，无需重复请示；false 不得视为自主授权。独立单次许可按工具协议处理。\n") { cap ->
        "- ${cap.name}；主动允许=${allows(context, characterId, cap, false)}；依据=${cap.successEvidence}" +
            if (cap.name == "cloud_task") "；args={kind:research|pptx|docx,request:需求,sources:[真实HTTPS网址],notes:提供的原文}；服务已配置=${CloudTaskBridge.isConfigured()}"
            else if (cap.name == "sing_song") "；args={prompt:原创歌曲的语言/歌词/曲风/唱法要求,durationSeconds:3..600}；不使用普通TTS Voice ID，需单独配置 Music Finetune ID 才有专属歌声；生成消耗Music额度；成功后以私聊卡片交付，由主人点击播放"
            else if (cap.name == "play_saved_song") "；args={}；发送本角色最后一次成功保存的原创歌曲；不自动播放，不再消耗音乐生成额度"
            else if (cap.name == "stop_song") "；args={}；立即停止本机正在播放的生成歌曲"
            else if (cap.name == "bring_lulu_front") "；args={}；仅在主人于权限与能力独立开启直接切回授权、无障碍连接、主屏解锁且当前非敏感应用时，可由角色选择一次真实切回露露机；只核实主屏前台，不强行停止第三方App，也不保证用户之后不会再次打开。"
            else if (cap.name == "create_alarm") "；args={triggerAt:带时区ISO时间,label:用途}"
            else if (cap.name == "cancel_alarm") "；args={id:本人独立闹钟ID}，关联责任沿原 taskId 用 commitmentChanges"
            else if (cap.name == "list_alarms" || cap.name == "list_media_sessions") "；args={}"
            else if (cap.name == "control_music") "；args={command:play|pause|next|previous,packageName:可选真实播放器包名}"
            else if (cap.name == "control_volume") "；args={action:status|set|adjust|restore,targetPercent:0..100,deltaPercent:-50..50}；只操作媒体音量，按实际观察及设备上限验证"
            else if (cap.name == "ring_in_call_wake") "；args={seconds:1..15}；仅当前已接通电话内播放本机铃声"
            else if (cap.name == "look_camera") "；args={lens:front|back,mode:look|send|both}；look只感知（默认），send和both均感知并发图；主人要照片时用send或both。拍完后由本人直接感知实际附图并自主表达，不预写图片配文。前台自动取景，后台点邀请通知；pending只是请求，真实图片气泡才表示已发送。"
            else if (cap.name == "screen_action") "；args={name:back|home|recents|notifications|quick_settings}"
            else if (cap.name == "click_text") "；args={text:当前真实控件文本}"
            else if (cap.name == "screen_sequence") "；args={allowedPackages:[用户授权的应用包名],steps:[{text:点击文字,expectedText:动作后验证文字}]}；最多5步"
            else if (cap.name == "phone_ui") "；前台操作（不是后台屏）；inspect实际截取主屏一帧交给本角色模型，同时附无障碍控件作为辅助，不会只靠文字声称看到了画面。args={action:inspect|launch|tap|swipe|scroll|type,packageName:准确包名,x:0..1000,y:0..1000,inputX:仅type视觉输入时可选本次截图的文本框中心0..1000,inputY:与inputX配对且需screenSnapshotId,startX:0..1000,startY:0..1000,endX:0..1000,endY:0..1000,durationMs:400,direction:forward|backward,text:输入文本,expectedText:可选验证文字}。先inspect确认当前包名/控件，操作后查真实回执，不把accepted当成功"
            else if (cap.name == "background_phone") "；手机操作：显式 mode=independent_virtual_display 只用已配对的独立后台屏；未指定模式且独立屏不可用才走可见主屏纯无障碍（需角色手机授权、屏幕读取、通知）。args={action:start|launch|adopt_app|observe|tap|long_press|tap_element|navigate|swipe|back|focus_search|type|submit|search|send_chat_message|publish_comment|stop|open_wechat_moments_composer|publish_wechat_moment,packageName:准确包名,appName:launch可用已安装App显示名称(二选一),navigationLabels:有序页面名数组(launch可选/navigate必填),screenSnapshotId:看图点击/长按、控件操作、发私信/朋友圈必填最新编号,elementRef:真实控件或评论提交按钮ref,editorRef:评论输入框ref或type定位,contextText:目标帖真实原文片段,target:看图点击/长按真实对象,longPress:tap_element可选true,x/y/startX/startY/endX/endY:0..1000,durationMs:400,text:输入文字或发私信/朋友圈全文,expectedText:可选验证文字,recipient:send_chat_message必填当前对象准确标题,composerX/composerY:仅微信无障碍输入框为空且截图有文字输入区时可选中心0..1000,sendToChat:可选true发真实后台截图到主人私聊(sentToChat=true才送达),sendLinkToChat:真实分享面板复制时设true(核实当前App帖子/商品/网页链接并发私聊卡片，linkSent=true才送达),caption:可选说明}。type只写草稿，三种定位互斥：真实editable editorRef+最新screenSnapshotId+独立屏mode；已核实聚焦仅填text；无可用编辑控件则当前图inputX/inputY+screenSnapshotId。省略无关字段，不填0/null占位；先点击则用新回执。search核实唯一搜索框并提交。发私信/朋友圈须统一手机授权。独立模式只操作后台displayId；capture_screen只看主屏；后台图+无障碍文字由同一角色模型分析；accepted非任务完成，按实际回执自主决定下一步。"
            else ""
        }
    }
}
