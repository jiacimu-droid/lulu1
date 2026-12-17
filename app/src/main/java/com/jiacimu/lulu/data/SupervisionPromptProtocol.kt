package com.jiacimu.lulu.data

/** Single application-authored supervision capability contract. The executor
 * owns permission, lease and observation; this text never chooses behavior. */
internal object SupervisionPromptProtocol {
    const val guide = """【strict_supervision 实际JSON参数｜两种锁定范围】{"tool":"strict_supervision","args":{"action":"start","mode":"allowlist","minutes":20,"exceptAppNames":["应用准确显示名称"]}} 仅放行指定应用；{"tool":"strict_supervision","args":{"action":"start","mode":"lockdown","minutes":20}} 全面限制普通应用。mode=observe仅观察。start/adjust/stop/status；start剩余分钟5..120，adjust 1..120、不传minutes保持原截止；goal/goalTaskId/reason可选，allowlist也可传exceptPackages真实包名数组，旧指定应用锁定已停用。以实际安全租约和endsAtLocal回执为准；不因参数错误扩大范围。系统、通话、支付应用受保护，主人可随时停止或撤权；角色在有效授权内自行选择动作、时机及方式。锁机、息屏、沉默不等于入睡、专注或责任完成，核验只用真实新证据。"""
}
