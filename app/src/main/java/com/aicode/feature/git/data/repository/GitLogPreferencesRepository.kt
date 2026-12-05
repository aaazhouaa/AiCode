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

private val Context.gitLogDataStore by preferencesDataStore(
    name = "git_log_prefs",
    corruptionHandler = preferencesCorruptionHandler
)

/**
 * 持久化提交列表的浏览状态：提交者筛选。
 *
 * 提交者筛选会被记住，下次打开提交列表继续按该提交者过滤。
 */
@Singleton
class GitLogPreferencesRepository @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    private companion object {
        val AUTHOR_FILTER_KEY = stringPreferencesKey("author_filter")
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
