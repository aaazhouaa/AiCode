package com.aicode.feature.git.presentation

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aicode.R
import com.aicode.core.net.GitHubApiException
import com.aicode.core.net.GitHubRateLimitException
import com.aicode.feature.git.data.repository.GitHubReleaseRepository
import com.aicode.feature.git.data.repository.NoGitHubTokenException
import com.aicode.feature.git.data.repository.PickedReleaseFile
import com.aicode.feature.git.data.repository.ReleaseDraft
import com.aicode.feature.git.data.repository.ReleaseDraftFile
import com.aicode.feature.git.data.repository.ReleaseDraftStore
import com.aicode.feature.git.data.repository.ReleaseRepoResolution
import com.aicode.feature.git.data.repository.ReleaseTagHistoryRepository
import com.aicode.feature.git.domain.GitHubRepoRef
import com.aicode.feature.git.domain.model.ReleasePublishSource
import com.aicode.feature.git.domain.model.ReleasePublishStage
import com.aicode.feature.git.domain.model.UploadNameError
import com.aicode.feature.git.domain.model.ensureReleaseTagVPrefix
import com.aicode.feature.git.domain.model.hasDuplicateUploadNames
import com.aicode.feature.git.domain.model.validateUploadName
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import javax.inject.Inject
import kotlin.math.ceil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** 当前项目仓库解析失败的原因，文案由 UI 映射到字符串资源。 */
enum class ReleaseRepoError {
    NO_GIT_REPO,
    NO_REMOTE,
    UNSUPPORTED_REMOTE,
    INVALID_REMOTE
}

/** 发布弹层里的文件条目：默认扫描的构建产物或自选文件。 */
data class ReleaseFileItem(
    val id: String,
    val name: String,
    val uploadName: String,
    val size: Long,
    val lastModified: Long,
    val sourceDir: String?,
    val picked: Boolean,
    val containerPath: String?,
    val localFile: File?,
    val selected: Boolean
)

data class ReleaseSuccess(
    val htmlUrl: String,
    val uploadedCount: Int
)

@HiltViewModel
class GitHubReleaseViewModel @Inject constructor(
    private val repository: GitHubReleaseRepository,
    private val draftStore: ReleaseDraftStore,
    private val tagHistoryRepository: ReleaseTagHistoryRepository,
    @param:ApplicationContext private val context: Context
) : ViewModel() {

    data class UiState(
        val loading: Boolean = true,
        val repo: GitHubRepoRef? = null,
        val repoError: ReleaseRepoError? = null,
        val hasToken: Boolean = true,
        val tags: List<String> = emptyList(),
        val localTags: List<String> = emptyList(),
        val tagsLoading: Boolean = false,
        val tagsError: String? = null,
        val files: List<ReleaseFileItem> = emptyList(),
        val tag: String = "",
        val title: String = "",
        val body: String = "",
        val importingPicked: Boolean = false,
        val publishing: Boolean = false,
        val progressText: String? = null,
        val releaseUrl: String? = null,
        val errorText: String? = null,
        val success: ReleaseSuccess? = null
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    /** 当前 Tag 是否来自手动输入；手动输入在失焦或发布时补全 v 前缀。 */
    private var tagManual: Boolean = false

    /** 当前项目键；按项目区分草稿与 Tag 历史。 */
    private var projectKey: String? = null

    private var tagsRefreshJob: Job? = null

    /** 打开弹层时加载；加载完成后重复调用不重置表单（例如配置变更重建组合）。 */
    fun load() {
        val current = _state.value
        if (current.publishing || !current.loading) return
        _state.value = UiState(loading = true)
        viewModelScope.launch {
            val storedDraft = draftStore.load()
            // 新进程没有草稿时清掉上次会话残留的自选文件缓存；有草稿则保留其引用的缓存文件。
            if (storedDraft == null) runCatching { repository.cleanupPickedFiles() }
            val hasToken = runCatching { repository.hasGitHubToken() }.getOrDefault(false)
            val resolution = runCatching { repository.resolveCurrentRepo() }.getOrNull()
            if (resolution !is ReleaseRepoResolution.Ready) {
                _state.update {
                    it.copy(
                        loading = false,
                        hasToken = hasToken,
                        repoError = when (resolution) {
                            ReleaseRepoResolution.NoRemote -> ReleaseRepoError.NO_REMOTE
                            ReleaseRepoResolution.UnsupportedRemote -> ReleaseRepoError.UNSUPPORTED_REMOTE
                            ReleaseRepoResolution.InvalidRemote -> ReleaseRepoError.INVALID_REMOTE
                            else -> ReleaseRepoError.NO_GIT_REPO
                        }
                    )
                }
                return@launch
            }
            val repo = resolution.repo
            val key = repository.repoProjectKey()
            projectKey = key
            val draft = storedDraft?.takeIf { it.projectKey == key }
            val lastTag = tagHistoryRepository.load(key).orEmpty()
            val scanned = runCatching {
                repository.listReleaseBuildFiles(repository.repoRootContainerPath())
            }.getOrDefault(emptyList())
            val draftFiles = draft?.files.orEmpty().associateBy { it.id }
            val buildItems = scanned.map { file ->
                val id = "build:${file.containerPath}"
                val saved = draftFiles[id]
                ReleaseFileItem(
                    id = id,
                    name = file.name,
                    uploadName = saved?.uploadName ?: file.name,
                    size = file.size,
                    lastModified = file.lastModified,
                    sourceDir = file.sourceDir,
                    picked = false,
                    containerPath = file.containerPath,
                    localFile = null,
                    selected = saved?.selected ?: false
                )
            }
            val pickedItems = draftFiles.values.filter { it.picked }.mapNotNull { saved ->
                val local = saved.localFilePath?.let(::File)
                if (local == null || !local.isFile) return@mapNotNull null
                ReleaseFileItem(
                    id = saved.id,
                    name = saved.name,
                    uploadName = saved.uploadName,
                    size = local.length(),
                    lastModified = saved.lastModified.takeIf { it > 0 } ?: local.lastModified(),
                    sourceDir = null,
                    picked = true,
                    containerPath = null,
                    localFile = local,
                    selected = saved.selected
                )
            }
            val localTags = runCatching { repository.loadLocalTags() }.getOrDefault(emptyList())
            tagManual = draft?.tagManual ?: false
            _state.update {
                it.copy(
                    loading = false,
                    repo = repo,
                    hasToken = hasToken,
                    files = buildItems + pickedItems,
                    tag = draft?.tag?.takeIf { it.isNotBlank() } ?: lastTag,
                    title = draft?.title.orEmpty(),
                    body = draft?.body.orEmpty(),
                    localTags = localTags
                )
            }
        }
    }

    /** 离开页面时保存草稿；应用运行期间再次进入会恢复。 */
    fun onPageClosed() {
        persistDraft()
    }

    /** 保存当前表单与文件列表到进程内草稿；应用关闭（进程结束）后草稿自然清除。 */
    private fun persistDraft() {
        val current = _state.value
        if (current.loading || current.publishing || current.importingPicked || current.success != null) return
        val key = projectKey ?: return
        draftStore.save(
            ReleaseDraft(
                projectKey = key,
                tag = current.tag,
                title = current.title,
                body = current.body,
                tagManual = tagManual,
                files = current.files.map { item ->
                    ReleaseDraftFile(
                        id = item.id,
                        name = item.name,
                        uploadName = item.uploadName,
                        size = item.size,
                        lastModified = item.lastModified,
                        sourceDir = item.sourceDir,
                        picked = item.picked,
                        containerPath = item.containerPath,
                        localFilePath = item.localFile?.absolutePath,
                        selected = item.selected
                    )
                }
            )
        )
    }

    /** 刷新云端与本地 Tag 列表（不重置表单）；每次展开 Tag 下拉时调用，确保列表及时更新。 */
    fun refreshTags() {
        val current = _state.value
        if (current.loading || current.publishing) return
        val repo = current.repo ?: return
        if (tagsRefreshJob?.isActive == true) return
        _state.update { it.copy(tagsLoading = true, tagsError = null) }
        tagsRefreshJob = viewModelScope.launch {
            val cloudResult = runCatching { repository.loadTags(repo) }
            val localTags = runCatching { repository.loadLocalTags() }.getOrElse { _state.value.localTags }
            _state.update { state ->
                state.copy(
                    tags = cloudResult.getOrElse { state.tags },
                    localTags = localTags,
                    tagsLoading = false,
                    tagsError = cloudResult.exceptionOrNull()?.let(::errorMessage)
                )
            }
        }
    }

    fun onTagChange(value: String) {
        if (_state.value.publishing) return
        tagManual = true
        _state.update { it.copy(tag = value, errorText = null) }
        persistDraft()
        persistLastTag(ensureReleaseTagVPrefix(value))
    }

    /** 从下拉列表选择 Tag：保持原名，不自动补全 v 前缀。 */
    fun onTagSelected(tag: String) {
        if (_state.value.publishing) return
        tagManual = false
        _state.update { it.copy(tag = tag, errorText = null) }
        persistDraft()
        persistLastTag(tag)
    }

    /** Tag 输入框失焦时，对手动填写的新 Tag 补全 v 前缀。 */
    fun normalizeTagOnBlur() {
        if (_state.value.publishing || !tagManual) return
        val current = _state.value
        val normalized = ensureReleaseTagVPrefix(current.tag)
        if (normalized != current.tag) {
            _state.update { it.copy(tag = normalized, errorText = null) }
            persistDraft()
            persistLastTag(normalized)
        }
    }

    /** 按项目保存上次选择或输入的 Tag，重新进入发布页时默认填入。 */
    private fun persistLastTag(tag: String) {
        val key = projectKey ?: return
        if (tag.isBlank()) return
        viewModelScope.launch { tagHistoryRepository.save(key, tag) }
    }

    fun onTitleChange(value: String) {
        if (_state.value.publishing) return
        _state.update { it.copy(title = value, errorText = null) }
        persistDraft()
    }

    fun onBodyChange(value: String) {
        if (_state.value.publishing) return
        _state.update { it.copy(body = value, errorText = null) }
        persistDraft()
    }

    fun toggleFile(id: String) {
        if (_state.value.publishing || _state.value.importingPicked) return
        _state.update { state ->
            state.copy(
                files = state.files.map { if (it.id == id) it.copy(selected = !it.selected) else it },
                errorText = null
            )
        }
        persistDraft()
    }

    /** 校验改名：格式与已选文件中的重名。返回 null 表示可提交。 */
    fun validateRename(id: String, newName: String): UploadNameError? {
        validateUploadName(newName)?.let { return it }
        val trimmed = newName.trim()
        val duplicate = _state.value.files.any { it.id != id && it.selected && it.uploadName.trim() == trimmed }
        return if (duplicate) UploadNameError.DUPLICATE else null
    }

    fun renameFile(id: String, newName: String) {
        if (_state.value.publishing) return
        val trimmed = newName.trim()
        _state.update { state ->
            state.copy(
                files = state.files.map { if (it.id == id) it.copy(uploadName = trimmed) else it },
                errorText = null
            )
        }
        persistDraft()
    }

    fun removePickedFile(id: String) {
        if (_state.value.publishing) return
        val item = _state.value.files.firstOrNull { it.id == id && it.picked } ?: return
        _state.update { it.copy(files = it.files.filterNot { file -> file.id == id }, errorText = null) }
        persistDraft()
        item.localFile?.let { file ->
            viewModelScope.launch(Dispatchers.IO) { runCatching { file.delete() } }
        }
    }

    /** 删除构建产物文件（真实删除磁盘文件）；删除成功后从列表移除。 */
    fun deleteBuildFile(id: String) {
        if (_state.value.publishing || _state.value.importingPicked) return
        val item = _state.value.files.firstOrNull { it.id == id && !it.picked } ?: return
        val containerPath = item.containerPath ?: return
        viewModelScope.launch {
            val result = runCatching { repository.deleteBuildFile(containerPath) }
            val error = result.exceptionOrNull()
            if (error == null) {
                _state.update { state ->
                    state.copy(files = state.files.filterNot { file -> file.id == id }, errorText = null)
                }
                persistDraft()
            } else {
                _state.update {
                    it.copy(
                        errorText = context.getString(
                            R.string.git_release_error_delete_file,
                            error.message?.takeIf { msg -> msg.isNotBlank() }
                                ?: context.getString(R.string.git_release_error_unknown)
                        )
                    )
                }
            }
        }
    }

    fun addPickedUris(uris: List<Uri>) {
        if (uris.isEmpty() || _state.value.publishing || _state.value.importingPicked) return
        _state.update { it.copy(importingPicked = true, errorText = null) }
        viewModelScope.launch {
            val added = mutableListOf<ReleaseFileItem>()
            var failed = false
            for (uri in uris) {
                val picked: PickedReleaseFile? = runCatching { repository.importPickedUri(uri) }.getOrNull()
                if (picked == null) {
                    failed = true
                    continue
                }
                added += ReleaseFileItem(
                    id = "picked:${picked.file.absolutePath}",
                    name = picked.name,
                    uploadName = picked.name,
                    size = picked.size,
                    lastModified = picked.lastModified,
                    sourceDir = null,
                    picked = true,
                    containerPath = null,
                    localFile = picked.file,
                    selected = true
                )
            }
            _state.update {
                it.copy(
                    files = it.files + added,
                    importingPicked = false,
                    errorText = if (failed) context.getString(R.string.git_release_error_pick_failed) else it.errorText
                )
            }
            persistDraft()
        }
    }

    fun publish() {
        val snapshot = _state.value
        if (snapshot.publishing || snapshot.loading || snapshot.importingPicked) return
        val repo = snapshot.repo ?: return
        val tag = if (tagManual) ensureReleaseTagVPrefix(snapshot.tag) else snapshot.tag.trim()
        if (tag != snapshot.tag) {
            _state.update { it.copy(tag = tag) }
            persistDraft()
        }
        persistLastTag(tag)
        val selected = snapshot.files.filter { it.selected }
        val validation = when {
            !snapshot.hasToken -> context.getString(R.string.git_release_error_no_token)
            tag.isEmpty() -> context.getString(R.string.git_release_required_tag)
            selected.isEmpty() -> context.getString(R.string.git_release_required_files)
            hasDuplicateUploadNames(selected.map { it.uploadName.trim() }) ->
                context.getString(R.string.git_release_duplicate_names)
            else -> null
        }
        if (validation != null) {
            _state.update { it.copy(errorText = validation) }
            return
        }
        val sources = selected.mapNotNull { item ->
            val uploadName = item.uploadName.trim()
            if (item.picked) {
                item.localFile?.let { ReleasePublishSource.Picked(it, uploadName) }
            } else {
                item.containerPath?.let { ReleasePublishSource.BuildOutput(it, uploadName) }
            }
        }
        if (sources.size != selected.size) {
            _state.update { it.copy(errorText = context.getString(R.string.git_release_error_pick_failed)) }
            return
        }
        _state.update {
            it.copy(tag = tag, publishing = true, progressText = null, releaseUrl = null, errorText = null, success = null)
        }
        viewModelScope.launch {
            var lastPercent = -1
            try {
                val result = repository.publish(
                    repo = repo,
                    tag = tag,
                    title = snapshot.title,
                    body = snapshot.body,
                    sources = sources,
                    onReleaseReady = { _, htmlUrl ->
                        _state.update { it.copy(releaseUrl = htmlUrl.takeIf { url -> url.isNotBlank() }) }
                    },
                    onStage = { stage ->
                        if (stage is ReleasePublishStage.Uploading && stage.totalBytes > 0) {
                            val percent = ((stage.bytesSent * 100) / stage.totalBytes).toInt().coerceIn(0, 100)
                            if (percent != lastPercent) {
                                lastPercent = percent
                                _state.update {
                                    it.copy(
                                        progressText = context.getString(
                                            R.string.git_release_stage_uploading_progress,
                                            stage.uploadName,
                                            stage.index,
                                            stage.total,
                                            percent
                                        )
                                    )
                                }
                            }
                        } else {
                            _state.update { it.copy(progressText = stageText(stage)) }
                        }
                    }
                )
                draftStore.clear()
                _state.update {
                    it.copy(
                        publishing = false,
                        progressText = null,
                        success = ReleaseSuccess(result.htmlUrl, result.uploadedCount)
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(publishing = false, progressText = null, errorText = errorMessage(e)) }
            }
        }
    }

    private fun stageText(stage: ReleasePublishStage): String = when (stage) {
        is ReleasePublishStage.PreparingFiles ->
            context.getString(R.string.git_release_stage_preparing, stage.uploadName, stage.index, stage.total)
        ReleasePublishStage.CheckingRelease -> context.getString(R.string.git_release_stage_checking)
        is ReleasePublishStage.CreatingTag ->
            context.getString(R.string.git_release_stage_creating_tag, stage.tag)
        is ReleasePublishStage.UpdatingRelease -> context.getString(R.string.git_release_stage_updating)
        is ReleasePublishStage.DeletingAssets ->
            context.getString(R.string.git_release_stage_deleting, stage.assetName, stage.index, stage.total)
        is ReleasePublishStage.Uploading ->
            context.getString(R.string.git_release_stage_uploading, stage.uploadName, stage.index, stage.total)
    }

    private fun errorMessage(error: Throwable): String = when (error) {
        is GitHubRateLimitException -> {
            val minutes = ceil((error.resetAtEpochSeconds * 1000 - System.currentTimeMillis()) / 60_000.0)
                .toInt()
                .coerceAtLeast(1)
            context.getString(R.string.git_release_error_rate_limited, minutes)
        }
        is GitHubApiException -> when (error.statusCode) {
            401 -> context.getString(R.string.git_release_error_unauthorized)
            403 -> context.getString(R.string.git_release_error_forbidden)
            404 -> context.getString(R.string.git_release_error_not_found)
            else -> context.getString(R.string.git_release_error_http, error.statusCode, error.message.orEmpty())
        }
        is NoGitHubTokenException -> context.getString(R.string.git_release_error_no_token)
        is IOException -> context.getString(R.string.git_release_error_network, error.message.orEmpty())
        else -> error.message?.takeIf { it.isNotBlank() }
            ?: context.getString(R.string.git_release_error_unknown)
    }
}
