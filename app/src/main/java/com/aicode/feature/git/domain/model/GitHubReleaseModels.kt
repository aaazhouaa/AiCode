package com.aicode.feature.git.domain.model

import java.io.File

/** 默认目录扫描到的 release 构建产物文件。 */
data class ReleaseBuildFile(
    /** 容器视角的完整路径（`~/workspace/...`）。 */
    val containerPath: String,
    val name: String,
    val size: Long,
    /** 最后修改时间（epoch 毫秒）。 */
    val lastModified: Long,
    /** 相对仓库根的来源目录，如 `app/build/outputs/apk/armsolo/release`。 */
    val sourceDir: String
)

/** 发布时的文件来源：构建产物（上传前经 FileAccessProvider 取本地文件）或自选文件（已在本地缓存）。 */
sealed interface ReleasePublishSource {
    val uploadName: String

    data class BuildOutput(
        val containerPath: String,
        override val uploadName: String
    ) : ReleasePublishSource

    data class Picked(
        val file: File,
        override val uploadName: String
    ) : ReleasePublishSource
}

/** 发布过程阶段，供 UI 显示进度。 */
sealed interface ReleasePublishStage {
    data class PreparingFiles(val index: Int, val total: Int, val uploadName: String) : ReleasePublishStage
    data object CheckingRelease : ReleasePublishStage
    data class CreatingTag(val tag: String) : ReleasePublishStage
    data class UpdatingRelease(val releaseId: Long) : ReleasePublishStage
    data class DeletingAssets(val index: Int, val total: Int, val assetName: String) : ReleasePublishStage
    data class Uploading(
        val index: Int,
        val total: Int,
        val uploadName: String,
        val bytesSent: Long,
        val totalBytes: Long
    ) : ReleasePublishStage
}

/** 发布结果：Release 记录与本次上传的文件数。 */
data class ReleasePublishResult(
    val releaseId: Long,
    val htmlUrl: String,
    val uploadedCount: Int
)

/** 上传文件名校验结果；文案由 UI 层按枚举映射到字符串资源。 */
enum class UploadNameError {
    BLANK,
    INVALID_CHARACTER,
    INVALID_NAME,
    DUPLICATE
}

private val ILLEGAL_UPLOAD_NAME_CHARS = charArrayOf('/', '\\')

/**
 * 校验上传到 Release 资产的文件名（只改远端资产名，不改本地文件）。
 * 不允许空、路径分隔符、`.` / `..` 以及首尾空白造成的空名。
 */
fun validateUploadName(raw: String): UploadNameError? {
    val name = raw.trim()
    if (name.isEmpty()) return UploadNameError.BLANK
    if (name.any { it in ILLEGAL_UPLOAD_NAME_CHARS }) return UploadNameError.INVALID_CHARACTER
    if (name == "." || name == "..") return UploadNameError.INVALID_NAME
    return null
}

/** 选中的文件里是否存在重复上传名（忽略大小写由 GitHub 资产名规则决定，这里按精确匹配）。 */
fun hasDuplicateUploadNames(names: List<String>): Boolean = names.size != names.toSet().size

/** 输入值不在已加载的远端 Tag 列表中时视为新 Tag（发布时由 GitHub 自动创建）。 */
fun isNewTagInput(input: String, tags: List<String>): Boolean {
    val tag = input.trim()
    return tag.isNotEmpty() && tags.none { it == tag }
}

/** 手动填写的 Tag 缺少 `v` 前缀时自动补全，如 `1.0` → `v1.0`；空白或已带前缀时仅去首尾空白。 */
fun ensureReleaseTagVPrefix(input: String): String {
    val tag = input.trim()
    if (tag.isEmpty()) return tag
    return if (tag.first() == 'v' || tag.first() == 'V') tag else "v$tag"
}
