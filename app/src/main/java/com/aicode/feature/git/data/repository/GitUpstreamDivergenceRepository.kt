package com.aicode.feature.git.data.repository

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.aicode.core.datastore.preferencesCorruptionHandler
import com.aicode.feature.git.domain.model.GitRemoteDivergence
import dagger.hilt.android.qualifiers.ApplicationContext
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.gitUpstreamDivergenceDataStore by preferencesDataStore(
    name = "git_upstream_divergence_prefs",
    corruptionHandler = preferencesCorruptionHandler
)

/**
 * 持久化「origin 相对上游仓库的领先/落后」结果与分支页眼睛图标的显示开关。
 * 领先/落后按项目（工作区与仓库）与当前分支区分；眼睛开关全局一份，默认睁开。
 */
@Singleton
class GitUpstreamDivergenceRepository @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    private companion object {
        val SHOW_DIVERGENCE_KEY = booleanPreferencesKey("show_upstream_divergence")
    }

    /** 分支页『远程』后是否显示领先/落后数字；默认 true（睁开）。 */
    val showDivergenceFlow: Flow<Boolean> = context.gitUpstreamDivergenceDataStore.data.map { prefs ->
        prefs[SHOW_DIVERGENCE_KEY] ?: true
    }

    suspend fun setShowDivergence(visible: Boolean) {
        runCatching {
            context.gitUpstreamDivergenceDataStore.edit { it[SHOW_DIVERGENCE_KEY] = visible }
        }
    }

    /** 读取 [repoKey] 项目、[branch] 分支上次保存的领先/落后；无记录或分支不匹配返回 null。 */
    suspend fun load(repoKey: String, branch: String): GitRemoteDivergence? {
        val raw = runCatching {
            context.gitUpstreamDivergenceDataStore.data.first()[key(repoKey)]
        }.getOrNull() ?: return null
        val parts = raw.split('\u001f')
        if (parts.size < 3 || parts[2] != branch) return null
        val ahead = parts[0].toIntOrNull() ?: return null
        val behind = parts[1].toIntOrNull() ?: return null
        return GitRemoteDivergence(ahead, behind)
    }

    suspend fun save(repoKey: String, branch: String, divergence: GitRemoteDivergence) {
        runCatching {
            context.gitUpstreamDivergenceDataStore.edit {
                it[key(repoKey)] = "${divergence.ahead}\u001f${divergence.behind}\u001f$branch"
            }
        }
    }

    private fun key(repoKey: String) = stringPreferencesKey(
        "divergence_" + MessageDigest.getInstance("SHA-256")
            .digest(repoKey.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    )
}
