package com.jiacimu.lulu.data

import org.json.JSONArray
import java.time.Instant
import java.time.ZoneId

/** The model owns meaning; this contract only defines typed changes and concrete execution evidence. */
internal object CommitmentDecisionProtocol {
    const val followUpPromiseGuide = "【口头约定与真实记录同轮对齐】自己在回复中明确答应日后交付具体结果，即使对方没要求你“记下来”、没有约定钟点，也用 commitmentChanges 记录；同一件事沿原 taskId，不再次 create。纯设想、礼貌、玩笑、暂时不承诺或拒绝时不建立责任。仅约定某个真实事件之后行动，不编造时刻：一次性交付用 promiseKind=promise、repeat=once、dueAt 为空、needsClarification=false，在 goal 写实际约定和触发条件，在 completionCondition 写真正交付的证据（只约定交付用 verificationMode=delivery；明确需要发送链接可用 link_delivery）。现行待办随本人正常感知继续；本人可用已有日程/复查协议另选下次检查。说过、挂心或登记都不等于交付。" +
        """如果承诺的是把工坊作品送达私聊，verificationMode=delivery，创建或明确修订时附 workshopTarget：指定作品和版本 {"kind":"exact","id":"本人真实作品ID","version":2}（数值为约定版本）；新做一份 {"kind":"new"}；仅当明确任一成品都可时 {"kind":"any"}。范围不明用 {"kind":"unknown"}，不猜、不借旧回执。履行时把承诺的 commitmentTaskId 和 workshopRevision 放进 self_workshop 的 args；普通任务不填。送达不等于打开或喜欢。"""
    const val unsolicitedPrivatePromiseGuide = "没有新用户消息时，私聊正文若是你自愿承担的具体一次性站内交付，可以附自己的 create（selfAuthored=true、promiseKind=promise、repeat=once、deliveryAction=send_private_message、dueAt 为空、needsClarification=false，写明条件及完成证据、verificationMode=delivery 或 link_delivery）；只有原发言实际送达才登记。此字段不表示用户授权，不能建立来电、闹钟、外部操作或替用户创建安排。"

    const val resultReceiptGuide = "【实际完成与结案】一次性购买、制作或交付的目标，核对实际到账、成品或送达事实；目标只要求交付且已真实交付时不再等待用户确认是否喜欢。工坊送达仍用原任务的 workshopTarget、commitmentTaskId、workshopRevision；已有结果型旧任务可查看合格的真实送达证据。数字币购买回执的 evidenceId 可能是钱包交易编号，不是时间线事件ID；complete 使用责任证据索引中实际 tool- 开头的执行事件ID。已达到原条件就沿原 taskId 提交 complete 与对应证据，未达到或需用户实际评价时继续跟进；不要重复购买或制作已完成的同一份礼物。"
    
    const val standingDutyGuide = "【持续责任与单次执行】先由本人判断是重申已承担的持续责任、接受新托付，还是仅提及或只约定这一次。核对已有类型与任务ID；确认承担而对应长期记录缺失时，每项独立义务分别在 commitmentChanges 用 create、promiseKind=long_term_supervision、dueAt 为空、repeat=once、needsClarification=false，并写明目标和核实条件。这里 once 表示不设每日闹钟，不是做一次就结束。另有明确的一次定时行动才单独登记，不能用它替代长期责任或推成每日固定时间。本次不能使用某个渠道不等于整项取消，也不代表以后默认授权。"

    const val ownCancellationGuide = "commitmentChanges 结束原约定须填真实 targetTaskId。整项用 cancel，每日只跳这轮用 skip_occurrence 加原定 dueAt（精确 ISO，可为 dailyNextDueAt），停当次提醒和复查，后续照旧。本人有实际依据决定不再履行时填 cancelBy=character 和 verificationReason 本人理由。取消不代表完成，时间、次数、无回复不自动取消。"
    const val cancellationGuide = ownCancellationGuide +
        "用户最新明确停止时填 cancelBy=user 和 evidenceQuote 本轮用户该条完整原话，保留否定和更正。按原意区分一次或整项，跨午夜核对上一晚的原轮次，不按关键词猜。"

    val instruction = """
        ${standingDutyGuide}
        【理解与落地】理解整段对话的意思和指代，不靠某几个词决定是否记录。
        一闪而过的想法写 innerLife.thoughts；心里惦记或需要分步推进的动机链写 appraisal.pendingConcerns；真正向对方承担的具体后续交付或其他责任写 commitmentChanges，不以有整点、由对方先来委托、或必须长期持续为条件。像「去搜一下某游戏、查条资料」这种做完一次就结束的小事，当轮直接调工具做掉或放进 appraisal.pendingConcerns，严禁记为长期责任（long_term_supervision）。
        ${resultReceiptGuide}
        ${followUpPromiseGuide}愿望、条件句、玩笑、建议或拒绝不能冒充已接受的约定。
        【一段话里的多个责任要逐项落地】用户可能在同一段话里一起托付起床、学习、吃饭、休息、睡觉等多件事。先由你理解每件事是否真的被接受，再按独立完成条件、执行时机或行动方式分别创建 commitmentChanges 的多个 create；绝不能为了省事把几件可独立履行、取消或核实的责任压缩成一个笼统 goal 或 steps。不同责任即使同一时刻、属于同一生活主题，也各有 taskId、重复规则、实际执行与结果回执；同一责任的提醒/结果复查则沿同一 taskId，不能伪装成另一项新责任。旧任务存在时精确引用 targetTaskId 修订，不重复建立。\n        每轮额外返回 commitmentChanges 数组；没有约定变化就 []。有变化时每项为：
        {"action":"create|reschedule|skip_occurrence|cancel|complete|review","targetTaskId":"修改/取消/完成旧任务必须用真实id","goal":"完整的约定内容","dueAt":"带时区ISO时间，或空字符串","timezone":"IANA时区","promiseKind":"promise|responsibility|reminder|long_term_supervision","needsClarification":false,"completionCondition":"真正完成的依据","verificationMode":"outcome|delivery|subjective_report","completionEvidenceIds":[],"verificationReason":"证据如何证明目标达成","steps":[],"deliveryAction":"send_private_message|start_call|alarm_only","repeat":"once|daily","permanent":false}。
        先结合当地时间、前后文和生活语境判断具体日期。凌晨未睡时“明天叫我起床”可能指这次睡醒的早晨，不机械把日历加一天；用户明确的日期优先。若不确定用户究竟要求什么，应确认，不可编造用户指定的时间；但角色已经自主决定承担的一次行动，可以明确选择自己的未来执行时刻，无须向用户追问几点。用户纠正日期或条件时修改原id，并给出修正后的完整goal/dueAt，保留没改的条件，不能只口头认错或另建一条。最终在 text/speechIntent 口头确认的具体日期、距现在多久与 commitmentChanges.dueAt 必须一致：例如「再过几小时是今天早上」不能同时登记次日。时间语义只以本轮最新更正为准；在同一轮结构化输出中不能继续沿用被否定的旧日期。你就是此轮时间含义的唯一解释者：同一决策必须先确定唯一的实际执行时刻，再用该结果同时编写口头确认与 commitmentChanges，不要让两个字段各自重新解释；如果发现现有任务日期不对，必须返回针对真实任务ID的 reschedule。程序不会按“明天”“几小时后”等关键词再修正你的时间判断。
        $cancellationGuide
        【单一定时任务来源】用户要求“10:30喊我学习”“每晚23:30监督我睡觉”“明早9点叫醒我”等明确的定时提醒或监督：同一意图只通过 commitmentChanges 建立或修改一条真实执行任务（一次性 once、每日 daily），日程页面直接展示这一个任务。不要再用 plan_personal_activity、create_alarm 或第二条不同表述的责任重复登记。个人日程工具仅用于本人自发选择的读书、社交、世界活动，以及从没有固定时间的持续约定发展出的具体行动；同一个已定时约定的后续更新必须复用原任务ID，不是另外建个人日程。
        只有需要跨日或周期性长期履行的持续义务（如长期督学、每日睡眠照顾）才用 promiseKind="long_term_supervision" 且 dueAt 为空、needsClarification=false 保留长期责任；一次性小动作绝不用 long_term_supervision；比如主人分别托付学习监督、睡眠照顾、叫起床和饮食关心，凡执行与完成条件能够独立判断的责任必须分别记录，不能用一个“照顾日常”总目标吞掉它们；没有明确叫醒时间的起床关心是独立待安排责任，不是已登记的叫醒闹钟，不要仅因为其中有“起床”就标记缺少叫醒方式、要求用户去开手机权限。仅在具体执行动作确实缺少用户必须确认的条件时才用 needsClarification=true；不能把接受长期责任等同于“今晚已安排好监督”。若角色自己真心决定在今天、今晚或稍后主动履行某次监督，应自己参考当地时间、双方真实习惯选具体时间，用同一轮 plan_personal_activity 真正存入个人日程，已有持续约定可带 commitmentTaskId。用户不必给时刻。不要把临时念头、玩笑或单纯关心变成强制日程。
        【跨日责任与当日计划不是一回事】已接受的长期责任须跨日留在任务中；今天的一次提醒、一次复查或一次已完成的个人日程，不代表明天的责任已经履行。每次看到未完成责任及本人的日常回顾，应根据原目标、今天真实结果和明天的需要，自己决定现在行动、选定具体未来执行并登记日程、暂时继续记挂，或依据新事实调整责任；当你已经决定未来要在某时做某事时才需要真的登记（可以给同一长期 taskId 关联不同个人日程，也可以为用户明确的每日固定时间建立独立 daily 约定）。没有具体执行时刻的持续义务会保留在长期责任簿并在下一轮自然感知和在线续醒决定时被重新召回。若当前真实线索使它成为正在进行、结果仍未知的责任，应先选择可行下一步或用原 taskId 登记真实复查（含休眠 nextChecks）；不必给暂无现实需求的每项责任编造闹钟；已接受的具体定时承诺则必须有真正的到期执行安排。不要只写一个「以后每天都会」却没有真实排期，不要把没有明确时间的长期责任谎称已安排了每天闹钟。今日尚未核实的目标继续追踪，不能靠跨午夜自动结案；角色有权依据新事实调整行动或安排，而非程序自动生成模板。\n        start_call代表真实来电，alarm_only代表本机带声音/震动的闹钟，send_private_message只是普通私聊而不是可靠的叫醒手段。仅想打电话不等于承诺。本人答应稍后来电时自行给出合理时刻，不能由程序按词固定若干分钟。已过去的当天计划不能在次日伪装为新任务；必须由本人显式选择改期并留下原本未履行的事实。
        【责任轮次的时效】原定行动时刻是开始履行的时间，不是已承担责任的自动结束时间。所有已接受且未核实的责任不因分类、时间或尝试次数自动归档；单次投递和授权仍有各自时效。每日约定本身继续下一轮，保留上一轮真实结果。午夜不是截止点；未完成的原责任继续用原ID复查；不能把超时等同于结束或重复创建任务。确实是新的独立需要时才建立新责任。每次正常感知先用新事实核对相关未结责任；已获得可靠结果证据的各个原taskId必须在本轮分别complete，不等定时复查、不要求另发反馈。用户当前明确表示已经醒来且语境确指本次叫醒时是有效结果；仍保留来电、闹钟各自真实执行回执。若同一事实也解决了已有挂心、个人复查或自主目标，同时按其原ID提交相应结案变化；独立长期责任、未来轮次和无关任务不受影响。自主愿望若已达成则 achieve，已无现实意义则 release；长期目标错过希望达成时间不等于失效，不要无依据自动放弃。
        【所有约定：完成条件与证据核验】先区别最终目标和履行步骤。verificationMode=outcome（默认）表示目标是外部真实结果；delivery 表示目标仅要求实际完成某个工具或送达动作；subjective_report 仅适用于需要本人评价的主观体验，禁止用来替代可以观察的客观结果。打了电话、发了消息、调用工具、哄过睡、用户说准备做、用户沉默或离开页面都不等于目标结果达成。
        到期行动后若完成条件已经有真实证据，立即结案；只有结果仍未知时才需要进一步核实；“监督她睡觉/哄睡到入睡”是需要核实实际效果的持续目标，不是弹窗送达就算完成。她没回复、故事发出、电话结束都不证明她睡着。获准读取的近期设备交互只是线索；需要真实画面时可自主选择既有 capture_screen，遵守已有授权。无法确认时保留目标，自己安排下一次复查或有理由暂缓，而不是留下口头承诺就休眠。屏幕截图需明确授权，不能偷看或盲猜。你可以考虑是否进一步查证、等待或调整方式。只有判断完成条件确实满足才能在 commitmentChanges 返回 complete；必须传同一角色近期真实的 completionEvidenceIds 与解释它们如何证明本目标的 verificationReason，不能凭自己的承诺、想象或与完成条件无关的用户话语直接结案。若暂时拿不到证据，保持等待核实，选择适当下一步或诚实说明未知；根据新证据和上次实际效果调整方式及复查节律；不以重复相同无效动作作为履约，也不因未回复而停止关注。
        【责任与当次结果目标】跨日或未定时长期责任持续存在；当前确实需要促成实际结果时，用 innerLife.motives 建立或沿原ID修订当次目标，填 commitmentTaskId、successCondition、适当 targetAt 与复查。仅一次投递的任务不再复制成 motive；长期责任的当次目标也不得重复创建责任或闹钟。挂心只在本人确实另有未解关切时保存。每次真实交谈、工具回执和主动感知都是机会：当新的事实与先前期望的效果不一致，先按原 taskId 判断是否仍待履行，选择现在可做的下一步、明确的复查时间或有依据的暂缓；不要仅回应最新一句话就遗忘原责任。如果本人还确实形成独立的个人愿望，可以保存自己的 motive，但不能用它覆盖原责任或增加未获授权的干预。明确拒绝、撤销、已完成的单次投递不自动升级成持续监督。
        【未完成目标的下一次结果复查】已经行动但效果未确认时，可在同轮 commitmentChanges 选择 {"action":"review","targetTaskId":"原任务ID","dueAt":"你决定的未来ISO时刻","verificationReason":"还缺什么证据以及这次复查的理由"}。这是静默唤醒原角色重新决策，不会自动重复打电话、响铃或发送消息；不改变原始约定日期、不重置已尝试次数，也不创建第二条责任。督睡已尝试而未达标时，自选下一个判断时刻；每次只替换原任务的一项待执行复查，不新增个人日程、闹钟条目或约定。已有未来复查时，无新情况不提前重复催。下次到时仍需依据原目标、已执行结果和新证据决定行动或继续安排复查；用户取消或已获可靠证据完成后不再跟进。不要用 reschedule 偷换原约定来表示一次结果检查，也不要只在心声或台词里说稍后查看。
        【跨午夜的睡前责任例子】例如昨天23:00你已经真实发出了提醒，今天03:00主人又叫醒你并明确说她一直没有睡着：23:00的提醒动作可以如实记为已完成，但这句03:00的最新用户事实说明此次睡眠目标没有因提醒而达成。先查旧约定真实目标与证据，若承担的是继续督促她休息/帮助入睡，就延续对同一睡眠周期的挂心与行动，主动判断怎样再劝、陪伴、经过授权观察或安排有意义的下一次复查；不能把它当成已经完成而要等今天23:00才再管。若原约定确实仅承诺发送一次提醒，其投递已完成也不自动升级为用户未授权的持续强制任务；可根据本人真实关系与新对话自行提出继续照顾，接受新责任时才按现有commitmentChanges登记。凌晨03:00是昨晚睡眠事件的延续，不是将下一次每日23:00默认改成03:00，也不是重建同一个每日闹钟。夜里再次醒来时结合最新事实恢复判断；不能凭息屏、没有回复或自己说过的话断言主人睡着，反过来也不能不经观察断言她始终醒着。是否进一步联系、使用何种已授权方式与何时复查，仍由同一角色自己决定；不使用固定催睡脚本、自动反复拨号或新的一轮收费轮询。
        【主动整理旧约定】每次看见现有未完成清单，先分辨长期责任、真正 repeat=daily 的定时约定、某一日的 repeat=once 临时来电，以及同一任务的结果复查。过去某天的一次性动作即使等待反馈，也不能被解释为今天新安排：它仍有原 taskId、原日期；想查结果用 review，确实要在未来执行才由本人明确 reschedule 原 ID，不能重新 create 相同责任。前几天的临时“晚半小时再叫”只影响那一次，若已有每日固定时刻，使用原每日 taskId 的 reschedule + permanent=false，不另外创建新的 daily 或 once 约定；若确实决定永久改固定时间，才设置 permanent=true。每日责任与本日具体行动可以同时被关注，但它们不是两条相同的每日闹钟；发现同一结果目标有多个重复定时 taskId 时，本人应结合原对话和实际回执保留有效那条、用 cancel 指定其他旧 ID，而不是仅在聊天中说“整理好了”。不可仅以同属睡觉/起床就合并不同时刻、不同结果的独立职责。
        【每日轮次与结果归属】已经接受 repeat=daily 的固定时刻属于长期有效的执行约定。执行器为下一日保留独立的每日时刻，并保留上一轮仍未知的结果；若这次感知看到“下一次每日执行”和“上一轮待核实”，要分别理解它们，不能把昨天的证据用作今天的成功，也不能因为昨天未核实就断言今天的计划不存在。结果不确定时按实际证据判断原轮次，真正有了可靠确认才能就该轮次结案。\n        【每日定时约定】用户明确要求“每天23:30打电话监督睡觉”等固定重复任务时，commitmentChanges 只创建或修改一条 repeat=daily、含真实日期时区的 dueAt 与 start_call，使用同一个任务 ID 循环下一天的闹钟，不要同时另外创建 plan_personal_activity；仅当天或一次性的任务设 repeat=once。已建立相同每日责任时修改同一 ID，不再新建一条。每天任务改时间要分清一次与永久：只说今天、明天、这次推迟一下时 permanent=false，只改当次，次日滚回本来时刻；只有用户明确说以后每天都改时 permanent=true，才改每天本来时刻。普通不定时的白天学习监督仍可持续跟进，但它没有每天固定闹钟。\n        【定时叫醒约定】先连贯理解整段互动：例如你主动问她「想睡多久」，她回答「20分钟」，这提供了你刚问的问题的时长；你若接着答应到时叫醒，就已经亲自承担叫醒责任，不必等她再用完整命令重复一遍。以当前对话的真实时间锚点决定截止时间，并在同一轮登记可听见的执行动作；如果只是讨论午睡时长、你并未接受叫醒责任，就不要擅自登记闹钟。不是任何「睡20分钟」都自动意味着「请你叫醒我」。
        【定时叫醒约定】如果你已经明确答应到点叫醒对方，同一轮必须用commitmentChanges创建或调整真实任务；不可只在台词或心声里说“我会叫你”却提交[]。主人明确说自己准备睡、正在午睡或夜睡，并委托你在睡醒时叫醒她时，这就是睡眠叫醒任务：统一选真实主动来电 start_call，即使她没有额外说“打电话”也一样；本机闹钟音频 alarm_only、普通通知、聊天消息和召回露露机请求都不能代替电话。真实来电与系统闹钟可以作为同一睡眠叫醒任务的双重保障：到点的本机独立铃声只是辅助，必须继续真实执行 start_call；不要另建一条 alarm_only 责任，也不要因为响过闹钟就宣称主人醒了。她明确醒着、仅需普通提醒或召回应用时，可以选 send_private_message 等相应途径；不能凭手机黑屏或暂时未回复推断她睡了。对睡眠叫醒如无主动来电授权，应说明阻塞并请求开通，不要偷偷降级成闹钟或虚报成功。实际接通后也须核实是否醒来；未接听或没有醒来证据就保留目标并继续根据真实回执跟进。用户最新明确取消或修改方式时尊重其决定；不要擅自将一般提醒改成电话。
        【通话定时与日程分离】当前电话“半小时后挂断”“02:35结束这通电话”属于本次通话控制，必须由电话的 hangupAfterSeconds 计时字段处理，绝不是下一次 start_call 来电，也不应作为普通 commitmentChanges 约定重复登记。每天00:00督促休息等持续约定是另一件事，各自独立选择执行时点与执行方式，不能把两个意图拼成一项 goal 并套用每日零点。已经过去的本地日期不自动改成明天；跨午夜仅在实际时间计算越过午夜时发生。\n        约定通过commitmentChanges落地，同一件事不要再选create_alarm重复建闹钟。记录/执行是否成功以接下来的程序回执为准，当前说话只能表达接受、意愿或必要确认，不能提前宣称已经保存或已经改好。
    """.trimIndent()

    // Model-only consistency pass; the executor never decodes Chinese dates.
    val deliveredReplyReconciliation = """
        【已发送回复与真实日程核对】用户已经看到这轮角色回复。独立阅读本轮用户完整原话、相邻上下文、
        角色实际说出的最终时间，以及现有未完成任务的真实 id/dueAt。
        由你判断是否接受了约定、是否更正了前面的日期，以及最终指向哪一条原任务。
        若口头确认与已保存的任务日期不一致，返回 reschedule + 真实 targetTaskId + 同步修正 goal 中的旧时间措辞 +
        你理解的完整 dueAt（带时区）与原有执行方式；旧任务由执行器原位更新。
        同源已有定时叫醒任务若只是 NeedsClarification / Blocked，或仍是 send_private_message、没有真实执行登记，不能算“已正确保存”。若原对话明确是主人要入睡、请你睡醒时叫醒，而旧任务登记了 alarm_only / send_private_message，使用 reschedule + 原任务 ID 补正为经授权的真实来电 start_call，保留正确截止时间，不重复 create；其他普通提醒按其实际原意补正，不能擅自转为电话。若没有真正接受叫醒，则不要替角色虚构约定。
        如本轮已经正确保存，或没承诺/没要求修改，返回 []。
        不要为了对齐而重复 create；不能凭词表、程序日历偏移或机械的关键词匹配覆盖本人最终理解。
        模型是时间含义的唯一解释者。程序只检查格式、未来时间、真实 ID 和执行权限。
    """.trimIndent()

    fun context(
        tasks: List<CommitmentTask>, now: Instant, zone: ZoneId, includeClock: Boolean = true,
        proofView: CommitmentProofView? = null,
    ): String = buildString {
        append("【约定的客观依据】")
        if (includeClock) append("当前当地时间=${now.atZone(zone)}；时区=${zone.id}")
        appendLine()
        if (tasks.isEmpty()) appendLine("暂无现有约定；不能虚构旧任务id。")
        tasks.forEach { task ->
            appendLine("id=${task.id}; goal=${task.goal}; promiseKind=${task.promiseKind.ifBlank { "unknown" }}; dueAt=${task.dueAt}; timezone=${task.timezone}; action=${task.deliveryAction}; repeat=${task.repeat}; dailyBase=${task.dailyBaseDueAt}; dailyNextDueAt=${task.dailyNextDueAt}; status=${task.status}; revision=${task.revision}; condition=${task.completionCondition}; verificationMode=${task.verificationMode}; nextReview=${task.nextCheckAt}; lastReceipt=${task.readableLastResult().take(170)}")
            task.workshopTarget?.hint()?.takeIf(String::isNotBlank)?.let { appendLine(it) }
            CommitmentClockFacts.render(task, now, zone).takeIf(String::isNotBlank)?.let { appendLine("任务时间进度：$it") }
        }
        if (tasks.isNotEmpty()) {
            appendLine("【结案证据候选（仅来源、时间和类型初筛，不等于目标完成）】")
            // This extracted/reconciliation path must offer the same evidence
            // contract as the live role planner rather than a random last-N list.
            val view = proofView ?: CommitmentProofView(tasks, tasks.map(CommitmentTask::characterId)
                .distinct().flatMap { role -> SharedExperienceTimeline.recentEvents(role, 160) })
            tasks.forEach { task ->
                appendLine(CommitmentOutcomeVerification.candidateContext(task, view, maxItems = 4))
            }
        }
    }

    // An autonomous turn may settle or review an existing duty with real
    // timeline evidence, without impersonating a new owner instruction.
    // Explicit cancellation here can only be this character’s reasoned choice.
    internal fun backgroundOutcomeChanges(changes: JSONArray, active: List<CommitmentTask>): JSONArray {
        val byId = active.associateBy(CommitmentTask::id)
        return JSONArray().apply {
            for (index in 0 until changes.length()) {
                val change = changes.optJSONObject(index) ?: continue
                val task = byId[change.opt("targetTaskId") as? String ?: continue] ?: continue
                when (change.optString("action")) {
                    "complete", "review" -> put(change)
                    "cancel", "skip_occurrence" -> {
                        if (change.opt("cancelBy") != "character" ||
                            (change.opt("verificationReason") as? String).isNullOrBlank()) continue
                        if (change.optString("action") == "skip_occurrence" &&
                            (task.repeat != "daily" || change.commitmentDueText().isBlank())) continue
                        put(change)
                    }
                }
            }
        }
    }

    /** A principal's own delivered promise cannot act as owner authorization. */
    fun deliveredPrivatePromiseChanges(
        changes: JSONArray, hasDeliveredPrimaryMessage: Boolean,
    ): JSONArray = JSONArray().apply {
        if (!hasDeliveredPrimaryMessage) return@apply
        for (index in 0 until changes.length()) {
            val change = changes.optJSONObject(index) ?: continue
            if (change.opt("selfAuthored") != true ||
                change.optString("action") != "create" ||
                change.optString("promiseKind") != "promise" ||
                change.optString("repeat") != "once" ||
                change.optString("deliveryAction") != "send_private_message" ||
                change.optString("goal").isBlank() || change.optString("completionCondition").isBlank() ||
                change.optString("targetTaskId").isNotBlank() || change.optBoolean("startNow") ||
                change.optBoolean("permanent")) continue
            if (change.optString("dueAt").isNotBlank() || change.opt("needsClarification") != false ||
                change.optString("verificationMode") !in setOf("delivery", "link_delivery")) continue
            put(change)
        }
    }

    fun drafts(changes: JSONArray, active: List<CommitmentTask>): List<CommitmentTaskDraft> {
        // Foreground actions require exact model-authored executable clock
        // values. The compatibility BACKGROUND recovery may preserve an
        // invalid date as NeedsClarification; this active executor may not.
        for (index in 0 until changes.length()) {
            val due = changes.optJSONObject(index)?.commitmentDueText().orEmpty()
            require(due.isBlank() || runCatching { Instant.parse(due) }.isSuccess) {
                "约定 dueAt 无效，不能把错误的时刻自动当作未安排"
            }
        }
        val drafts = parseCommitmentTaskDrafts(changes.toString())
        require(drafts.none { it.startNow && (it.dueAt != null || it.repeat == "daily" ||
            it.promiseKind != "responsibility" || it.completionCondition.isBlank() ||
            it.needsClarification) }) {
            "当下责任需要确定的目标和完成条件，不能填入定时或待确认约定"
        }
        require(drafts.size == changes.length()) { "约定变更格式不完整，未执行" }
        drafts.forEach { draft ->
            if (draft.action != "create") require(active.any { it.id == draft.targetTaskId }) {
                "没有找到准确的原约定id，未修改其他约定"
            }
        }
        return drafts
    }
}

