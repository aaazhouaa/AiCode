package com.aicode.feature.settings.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aicode.feature.agent.domain.memory.Memory
import com.aicode.feature.agent.domain.memory.MemoryRepository
import com.aicode.feature.agent.domain.memory.MemoryScope
import com.aicode.feature.agent.domain.memory.MemorySource
import com.aicode.feature.workspace.domain.repository.WorkspaceRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/** 记忆管理页状态：全局记忆与当前项目的项目记忆分开列出。 */
data class MemoryUiState(
    val globalMemories: List<Memory> = emptyList(),
    val projectMemories: List<Memory> = emptyList(),
    val projectRoot: String = "",
    val loading: Boolean = true
) {
    val hasWorkspace: Boolean get() = projectRoot.isNotBlank()
}

/** 记忆编辑页的保存结果：UI 据此决定是退回列表还是就地报错。 */
sealed interface MemorySaveState {
    data object Idle : MemorySaveState
    data object Saving : MemorySaveState
    data object Saved : MemorySaveState
    data class Failed(val error: MemorySaveError) : MemorySaveState
}

enum class MemorySaveError {
    INVALID_NAME,
    NAME_CONFLICT,
    EMPTY_DESCRIPTION,
    EMPTY_CONTENT,
    NO_WORKSPACE,
    IO_FAILED
}

/**
 * 记忆管理页状态：读写走 [MemoryRepository]，列表刷新统一在 IO 线程。
 */
@HiltViewModel
class MemoryViewModel @Inject constructor(
    private val memoryRepository: MemoryRepository,
    private val workspaceRepository: WorkspaceRepository
) : ViewModel() {

    private val _state = MutableStateFlow(MemoryUiState())
    val state: StateFlow<MemoryUiState> = _state.asStateFlow()

    private val _saveState = MutableStateFlow<MemorySaveState>(MemorySaveState.Idle)
    val saveState: StateFlow<MemorySaveState> = _saveState.asStateFlow()

    init {
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            _state.value = loadState(workspaceRepository.currentPath())
        }
    }

    private suspend fun loadState(projectRoot: String): MemoryUiState = withContext(Dispatchers.IO) {
        MemoryUiState(
            globalMemories = memoryRepository.listGlobalMemories(),
            projectMemories = memoryRepository.listProjectMemories(projectRoot),
            projectRoot = projectRoot,
            loading = false
        )
    }

    /**
     * 保存记忆。[originalName] 为编辑前的名称，新建时为 null。
     * 改名时先写新文件再删旧文件，避免写入失败时丢内容。
     */
    fun saveMemory(
        name: String,
        description: String,
        content: String,
        scope: MemoryScope,
        originalName: String? = null
    ) {
        if (_saveState.value is MemorySaveState.Saving) return
        _saveState.value = MemorySaveState.Saving
        viewModelScope.launch {
            val projectRoot = workspaceRepository.currentPath()
            val result = withContext(Dispatchers.IO) {
                save(projectRoot, name, description, content, scope, originalName)
            }
            if (result is MemorySaveState.Saved) {
                _state.value = loadState(projectRoot)
            }
            _saveState.value = result
        }
    }

    private fun save(
        projectRoot: String,
        name: String,
        description: String,
        content: String,
        scope: MemoryScope,
        originalName: String?
    ): MemorySaveState {
        val trimmedName = name.trim()
        val trimmedDescription = description.trim()
        val trimmedContent = content.trim()
        if (trimmedName.isBlank() || MemorySource.sanitizeName(trimmedName) != trimmedName) {
            return MemorySaveState.Failed(MemorySaveError.INVALID_NAME)
        }
        if (trimmedDescription.isBlank()) {
            return MemorySaveState.Failed(MemorySaveError.EMPTY_DESCRIPTION)
        }
        if (trimmedContent.isBlank()) {
            return MemorySaveState.Failed(MemorySaveError.EMPTY_CONTENT)
        }
        if (scope == MemoryScope.PROJECT && projectRoot.isBlank()) {
            return MemorySaveState.Failed(MemorySaveError.NO_WORKSPACE)
        }

        val existing = when (scope) {
            MemoryScope.GLOBAL -> memoryRepository.listGlobalMemories()
            MemoryScope.PROJECT -> memoryRepository.listProjectMemories(projectRoot)
        }
        val conflict = existing.any { memory ->
            val isOriginal = originalName != null && memory.name.equals(originalName, ignoreCase = true)
            !isOriginal && memory.name.equals(trimmedName, ignoreCase = true)
        }
        if (conflict) return MemorySaveState.Failed(MemorySaveError.NAME_CONFLICT)

        val saved = memoryRepository.saveMemory(trimmedName, trimmedDescription, trimmedContent, scope, projectRoot)
        if (!saved) return MemorySaveState.Failed(MemorySaveError.IO_FAILED)
        if (originalName != null && originalName != trimmedName) {
            memoryRepository.deleteMemory(originalName, scope, projectRoot)
        }
        return MemorySaveState.Saved
    }

    fun deleteMemory(name: String, scope: MemoryScope) {
        viewModelScope.launch {
            val projectRoot = workspaceRepository.currentPath()
            withContext(Dispatchers.IO) {
                memoryRepository.deleteMemory(name, scope, projectRoot)
            }
            _state.value = loadState(projectRoot)
        }
    }

    fun clearSaveState() {
        _saveState.value = MemorySaveState.Idle
    }
}
