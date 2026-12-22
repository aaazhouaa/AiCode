package com.aicode.feature.git.data.repository

import javax.inject.Inject
import javax.inject.Singleton

/** 发布表单草稿中的文件条目。 */
data class ReleaseDraftFile(
    val id: String,
    val name: String,
    val uploadName: String,
    val size: Long,
    val lastModified: Long,
    val sourceDir: String?,
    val picked: Boolean,
    val containerPath: String?,
    val localFilePath: String?,
    val selected: Boolean
)

/** 发布表单草稿（表单字段 + 文件列表；自选文件仅保存缓存路径）。 */
data class ReleaseDraft(
    val repoFullName: String,
    val tag: String,
    val title: String,
    val body: String,
    val files: List<ReleaseDraftFile>,
    /** Tag 是否由手动输入（而非下拉选择），用于失焦/发布时补全 v 前缀。 */
    val tagManual: Boolean = false
)

/**
 * Release 发布表单的进程内草稿：只保存在内存中，关闭应用（进程结束）即自动清除。
 * 单例保证关闭弹层、切换页面或重建 ViewModel 后仍能恢复草稿。
 */
@Singleton
class ReleaseDraftStore @Inject constructor() {
    @Volatile
    private var draft: ReleaseDraft? = null

    fun load(): ReleaseDraft? = draft

    fun save(draft: ReleaseDraft) {
        this.draft = draft
    }

    fun clear() {
        draft = null
    }
}
