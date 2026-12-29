package com.aicode.feature.git.data.repository

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.aicode.core.datastore.preferencesCorruptionHandler
import dagger.hilt.android.qualifiers.ApplicationContext
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.first

private val Context.releaseTagHistoryDataStore by preferencesDataStore(
    name = "git_release_tag_prefs",
    corruptionHandler = preferencesCorruptionHandler
)

/**
 * 发布页 Tag 的历史记录：按项目持久化上次选择或输入的 Tag，重新进入发布页时默认填入。
 * 键取项目键（工作区实例 + 仓库路径）的 SHA-256 摘要，各项目互不影响。
 */
@Singleton
class ReleaseTagHistoryRepository @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    /** 读取 [projectKey] 项目上次保存的 Tag；无记录返回 null。 */
    suspend fun load(projectKey: String): String? =
        runCatching { context.releaseTagHistoryDataStore.data.first()[key(projectKey)] }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }

    suspend fun save(projectKey: String, tag: String) {
        val trimmed = tag.trim()
        if (trimmed.isEmpty()) return
        runCatching {
            context.releaseTagHistoryDataStore.edit { it[key(projectKey)] = trimmed }
        }
    }

    private fun key(projectKey: String) = stringPreferencesKey(
        "release_tag_" + MessageDigest.getInstance("SHA-256")
            .digest(projectKey.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    )
}
