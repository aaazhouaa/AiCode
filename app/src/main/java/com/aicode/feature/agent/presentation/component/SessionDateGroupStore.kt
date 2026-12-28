package com.aicode.feature.agent.presentation.component

import android.content.Context
import com.aicode.core.workspace.model.WorkspaceRef
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * 侧栏会话列表日期分组的展开状态：按工作区持久化用户手动改过的分组（日期 → 是否展开）。
 * 未记录的分组按默认规则展示：只展开最近的一组。
 */
class SessionDateGroupStore(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    private val _overrides = MutableStateFlow(readOverrides())

    /** 工作区 [WorkspaceRef.stableKey] →（日期 → 是否展开）。 */
    val overrides: StateFlow<Map<String, Map<String, Boolean>>> = _overrides.asStateFlow()

    /** 记录某工作区某个日期分组的手动展开状态并落盘。 */
    fun setExpanded(ref: WorkspaceRef, dateKey: String, expanded: Boolean) {
        val key = ref.stableKey
        val forWorkspace = _overrides.value[key].orEmpty() + (dateKey to expanded)
        _overrides.value = _overrides.value + (key to forWorkspace)
        prefs.edit().putString(key, json.encodeToString(forWorkspace)).apply()
    }

    private fun readOverrides(): Map<String, Map<String, Boolean>> =
        prefs.all.mapNotNull { (key, value) ->
            val raw = value as? String ?: return@mapNotNull null
            runCatching { json.decodeFromString<Map<String, Boolean>>(raw) }
                .getOrNull()
                ?.let { key to it }
        }.toMap()

    private companion object {
        const val PREFS_NAME = "session_date_group_expansion"
    }
}
