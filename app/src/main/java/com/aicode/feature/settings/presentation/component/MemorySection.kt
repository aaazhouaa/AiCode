package com.aicode.feature.settings.presentation.component

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.aicode.core.ui.AppIcon
import com.aicode.R
import com.aicode.core.theme.Spacing
import com.aicode.core.theme.semanticColors
import com.aicode.core.ui.CollapsibleGroupHeader
import com.aicode.core.ui.LazyGroupItem
import com.aicode.core.ui.SettingsGroup
import com.aicode.core.ui.SwipeToDeleteRow
import com.aicode.feature.agent.domain.memory.Memory
import com.aicode.feature.settings.presentation.MemoryUiState
import compose.icons.FeatherIcons
import compose.icons.feathericons.ChevronRight
import compose.icons.feathericons.Database

/**
 * 记忆管理页：分「全局记忆」「项目记忆」两组，每组可折叠；点击查看详情，左滑删除。
 */
@Composable
internal fun MemorySection(
    state: MemoryUiState,
    projectName: String?,
    onOpenMemory: (Memory) -> Unit,
    onRequestDelete: (Memory) -> Unit
) {
    var globalExpanded by rememberSaveable { mutableStateOf(true) }
    var projectExpanded by rememberSaveable { mutableStateOf(true) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = Spacing.lg,
            end = Spacing.lg,
            bottom = Spacing.xl
        ),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        item(key = "global-header", contentType = "header") {
            CollapsibleGroupHeader(
                text = stringResource(R.string.memory_group_global),
                expanded = globalExpanded,
                onToggle = { globalExpanded = !globalExpanded }
            )
        }
        if (globalExpanded) {
            if (state.globalMemories.isEmpty()) {
                item(key = "global-empty", contentType = "empty") {
                    SettingsGroup { MemoryEmptyHint(stringResource(R.string.memory_empty_global)) }
                }
            } else {
                itemsIndexed(
                    items = state.globalMemories,
                    key = { _, memory -> "global:${memory.name.lowercase()}" },
                    contentType = { _, _ -> "memory-row" }
                ) { _, memory ->
                    LazyGroupItem {
                        MemoryRow(
                            memory = memory,
                            onClick = { onOpenMemory(memory) },
                            onDelete = { onRequestDelete(memory) }
                        )
                    }
                }
            }
        }

        item(key = "project-header", contentType = "header") {
            CollapsibleGroupHeader(
                text = if (projectName != null) {
                    stringResource(R.string.memory_group_project_named, projectName)
                } else {
                    stringResource(R.string.memory_group_project)
                },
                expanded = projectExpanded,
                onToggle = { projectExpanded = !projectExpanded }
            )
        }
        if (projectExpanded) {
            if (state.projectMemories.isEmpty()) {
                item(key = "project-empty", contentType = "empty") {
                    SettingsGroup {
                        MemoryEmptyHint(
                            stringResource(
                                if (state.hasWorkspace) R.string.memory_empty_project
                                else R.string.memory_no_workspace
                            )
                        )
                    }
                }
            } else {
                itemsIndexed(
                    items = state.projectMemories,
                    key = { _, memory -> "project:${memory.name.lowercase()}" },
                    contentType = { _, _ -> "memory-row" }
                ) { _, memory ->
                    LazyGroupItem {
                        MemoryRow(
                            memory = memory,
                            onClick = { onOpenMemory(memory) },
                            onDelete = { onRequestDelete(memory) }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MemoryEmptyHint(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = Spacing.lg, vertical = 12.dp)
    )
}

@Composable
private fun MemoryRow(
    memory: Memory,
    onClick: () -> Unit,
    onDelete: () -> Unit
) {
    SwipeToDeleteRow(
        onDelete = onDelete,
        onClick = onClick
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = Spacing.lg, end = Spacing.sm, top = 12.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(8.dp)),
                contentAlignment = Alignment.Center
            ) {
                AppIcon(
                    imageVector = FeatherIcons.Database,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp)
                )
            }
            Spacer(modifier = Modifier.width(Spacing.md))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = memory.name,
                    style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (memory.description.isNotBlank()) {
                    Text(
                        text = memory.description,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Spacer(modifier = Modifier.width(Spacing.xs))
            AppIcon(
                imageVector = FeatherIcons.ChevronRight,
                contentDescription = null,
                tint = MaterialTheme.semanticColors.subtleText,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}
