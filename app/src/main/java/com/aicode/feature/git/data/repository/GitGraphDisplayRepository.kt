package com.aicode.feature.git.data.repository

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.aicode.core.datastore.preferencesCorruptionHandler
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

private val Context.gitGraphDisplayDataStore by preferencesDataStore(
    name = "git_graph_display_prefs",
    corruptionHandler = preferencesCorruptionHandler
)

/** 提交拓扑图的显示方式。 */
enum class GitGraphDisplayMode {
    /** 紧凑拓扑：拓扑区宽度设上限，列多时等比压缩泳道，保留分叉关系。 */
    COMPACT,
    /** 隐藏拓扑：不绘制连线，提交信息占满整行。 */
    HIDDEN
}

/** 持久化提交拓扑图显示方式；默认 [GitGraphDisplayMode.COMPACT]。 */
@Singleton
class GitGraphDisplayRepository @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    private companion object {
        val MODE_KEY = stringPreferencesKey("git_graph_display_mode")
    }

    val modeFlow: Flow<GitGraphDisplayMode> = context.gitGraphDisplayDataStore.data.map { prefs ->
        // 旧版本可能存过已删除的 FULL，valueOf 失败时按默认紧凑处理。
        prefs[MODE_KEY]?.let { runCatching { GitGraphDisplayMode.valueOf(it) }.getOrNull() }
            ?: GitGraphDisplayMode.COMPACT
    }

    suspend fun setMode(mode: GitGraphDisplayMode) {
        context.gitGraphDisplayDataStore.edit { it[MODE_KEY] = mode.name }
    }
}
