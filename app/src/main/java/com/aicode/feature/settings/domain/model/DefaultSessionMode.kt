package com.aicode.feature.settings.domain.model

import com.aicode.feature.agent.domain.model.AgentMode

/** 新会话的初始模式偏好；[REMEMBER_LAST] 为默认。 */
enum class DefaultSessionMode {
    /** 记住上次选择（默认）：沿用上一个会话的模式（含进入 PLAN 前的模式）；没有可沿用的会话时沿用上次手动切到的 BUILD / AUTO。 */
    REMEMBER_LAST,

    /** 新会话模式固定为 BUILD，其余仍沿用上一个会话。 */
    BUILD,

    /** 新会话模式固定为 PLAN（只读，先讨论方案再手动切换），其余仍沿用上一个会话。 */
    PLAN,

    /** 新会话模式固定为 AUTO（普通权限直接放行），其余仍沿用上一个会话。 */
    AUTO
}

/** 偏好里显式固定的模式；[DefaultSessionMode.REMEMBER_LAST] 时为 null。 */
fun DefaultSessionMode.explicitMode(): AgentMode? = when (this) {
    DefaultSessionMode.REMEMBER_LAST -> null
    DefaultSessionMode.BUILD -> AgentMode.BUILD
    DefaultSessionMode.PLAN -> AgentMode.PLAN
    DefaultSessionMode.AUTO -> AgentMode.AUTO
}

/**
 * 没有可沿用的会话时，新会话实际使用的模式：显式设置优先；「记住上次」取用户上次手动选的模式。
 * 「记住上次」里 PLAN 不沿用，回落到 BUILD。
 */
fun resolveNewSessionMode(setting: DefaultSessionMode, lastUserMode: AgentMode?): AgentMode =
    setting.explicitMode() ?: if (lastUserMode == AgentMode.AUTO) AgentMode.AUTO else AgentMode.BUILD
