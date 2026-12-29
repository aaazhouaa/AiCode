package com.aicode.feature.settings.presentation.component

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.aicode.R
import com.aicode.core.theme.Spacing
import com.aicode.core.ui.AppTextField
import com.aicode.core.ui.SettingsGroup
import com.aicode.core.ui.SettingsGroupHeader
import com.aicode.core.ui.settingsPageBackground
import com.aicode.feature.agent.domain.memory.Memory
import com.aicode.feature.agent.domain.memory.MemoryScope
import com.aicode.feature.settings.presentation.MemorySaveError
import com.aicode.feature.settings.presentation.MemorySaveState
import compose.icons.FeatherIcons
import compose.icons.feathericons.ArrowLeft

/**
 * 记忆新建/编辑页：自带顶栏（返回 + 保存），与 [SkillEditorScreen] 一致，不能嵌进设置页的 Scaffold。
 *
 * @param initial 编辑目标；null 表示新建。
 * @param hasWorkspace 没有选中工作区时项目作用域不可选。
 * @param onSaved 保存成功后回调，带回存盘后的名称（改过名就是新名），供调用方定位详情页。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MemoryEditorScreen(
    initial: Memory?,
    hasWorkspace: Boolean,
    saveState: MemorySaveState,
    onSave: (name: String, description: String, content: String, scope: MemoryScope) -> Unit,
    onSaved: (String) -> Unit,
    onNavigateBack: () -> Unit
) {
    var name by rememberSaveable { mutableStateOf(initial?.name ?: "") }
    var description by rememberSaveable { mutableStateOf(initial?.description ?: "") }
    var content by rememberSaveable { mutableStateOf(initial?.content ?: "") }
    var scopeIsProject by rememberSaveable { mutableStateOf(initial?.scope == MemoryScope.PROJECT) }

    LaunchedEffect(saveState) {
        if (saveState is MemorySaveState.Saved) onSaved(name.trim())
    }

    BackHandler { onNavigateBack() }

    val canSave = name.isNotBlank() && description.isNotBlank() && content.isNotBlank()

    Scaffold(
        containerColor = settingsPageBackground(),
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        stringResource(
                            if (initial == null) R.string.memory_editor_new else R.string.memory_editor_edit
                        )
                    )
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = settingsPageBackground(),
                    titleContentColor = MaterialTheme.colorScheme.onBackground
                ),
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(FeatherIcons.ArrowLeft, contentDescription = stringResource(R.string.common_back))
                    }
                },
                actions = {
                    TextButton(
                        enabled = canSave && saveState !is MemorySaveState.Saving,
                        onClick = {
                            onSave(
                                name.trim(),
                                description.trim(),
                                content.trim(),
                                if (scopeIsProject) MemoryScope.PROJECT else MemoryScope.GLOBAL
                            )
                        }
                    ) {
                        if (saveState is MemorySaveState.Saving) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        } else {
                            Text(stringResource(R.string.common_save))
                        }
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .consumeWindowInsets(padding)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Spacing.lg)
                .padding(bottom = Spacing.xl),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            (saveState as? MemorySaveState.Failed)?.let { failed ->
                Text(
                    text = stringResource(failed.error.messageRes()),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(top = Spacing.sm)
                )
            }

            SettingsGroupHeader(text = stringResource(R.string.memory_editor_basic))
            SettingsGroup {
                Column(
                    modifier = Modifier.padding(horizontal = Spacing.lg, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(Spacing.md)
                ) {
                    AppTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = stringResource(R.string.common_name),
                        placeholder = stringResource(R.string.memory_name_hint),
                        singleLine = true
                    )
                    AppTextField(
                        value = description,
                        onValueChange = { description = it },
                        label = stringResource(R.string.memory_field_description),
                        placeholder = stringResource(R.string.memory_description_hint),
                        singleLine = false,
                        minLines = 2,
                        maxLines = 4
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
                    ) {
                        Text(
                            text = stringResource(R.string.memory_field_scope),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        // 作用域决定记忆目录落在哪儿，改已有记忆的作用域等于搬文件，这里只允许新建时选。
                        FilterChip(
                            selected = !scopeIsProject,
                            enabled = initial == null,
                            onClick = { scopeIsProject = false },
                            label = { Text(stringResource(R.string.memory_scope_global)) }
                        )
                        FilterChip(
                            selected = scopeIsProject,
                            enabled = initial == null && hasWorkspace,
                            onClick = { scopeIsProject = true },
                            label = { Text(stringResource(R.string.memory_scope_project)) }
                        )
                    }
                }
            }

            SettingsGroupHeader(text = stringResource(R.string.memory_field_content))
            SettingsGroup {
                AppTextField(
                    value = content,
                    onValueChange = { content = it },
                    placeholder = stringResource(R.string.memory_content_hint),
                    singleLine = false,
                    minLines = 8,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Spacing.lg, vertical = 12.dp)
                )
            }
        }
    }
}

private fun MemorySaveError.messageRes(): Int = when (this) {
    MemorySaveError.INVALID_NAME -> R.string.memory_error_invalid_name
    MemorySaveError.NAME_CONFLICT -> R.string.memory_error_name_conflict
    MemorySaveError.EMPTY_DESCRIPTION -> R.string.memory_error_empty_description
    MemorySaveError.EMPTY_CONTENT -> R.string.memory_error_empty_content
    MemorySaveError.NO_WORKSPACE -> R.string.memory_error_no_workspace
    MemorySaveError.IO_FAILED -> R.string.memory_error_io
}
