package com.aicode.feature.git.data.repository

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.aicode.core.datastore.preferencesCorruptionHandler
import com.aicode.feature.git.domain.GitRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

private val Context.gitLogDataStore by preferencesDataStore(
    name = "git_log_prefs",
    corruptionHandler = preferencesCorruptionHandler
)

/**
 * 持久化提交列表的浏览状态：已加载条数与提交者筛选。
 *
 * 已加载条数在每次「加载更多」后更新，重新进入 Git 页时按此条数恢复，避免用户反复手动上滑；
 * 提交者筛选同样记住，下次打开提交列表继续按该提交者过滤。
 */
@Singleton
class GitLogPreferencesRepository @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    private companion object {
        val LOADED_COMMIT_LIMIT_KEY = intPreferencesKey("loaded_commit_limit")
        val AUTHOR_FILTER_KEY = stringPreferencesKey("author_filter")
    }

    /** 已加载的提交条数，默认一页（[GitRepository.GRAPH_PAGE_SIZE]）。 */
    val loadedCommitLimit: Flow<Int> = context.gitLogDataStore.data.map { prefs ->
        (prefs[LOADED_COMMIT_LIMIT_KEY] ?: GitRepository.GRAPH_PAGE_SIZE)
            .coerceAtLeast(GitRepository.GRAPH_PAGE_SIZE)
    }

    suspend fun setLoadedCommitLimit(limit: Int) {
        context.gitLogDataStore.edit { it[LOADED_COMMIT_LIMIT_KEY] = limit }
    }

    /** 选中的提交者；null 表示不过滤。 */
    val authorFilter: Flow<String?> = context.gitLogDataStore.data.map { prefs ->
        prefs[AUTHOR_FILTER_KEY]?.takeIf { it.isNotBlank() }
    }

    suspend fun setAuthorFilter(author: String?) {
        context.gitLogDataStore.edit { prefs ->
            if (author.isNullOrBlank()) prefs.remove(AUTHOR_FILTER_KEY) else prefs[AUTHOR_FILTER_KEY] = author
        }
    }
}
