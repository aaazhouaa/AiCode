package com.aicode.feature.workspace.presentation.component

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aicode.core.ui.AppIcon
import com.aicode.R
import com.aicode.core.theme.Radius
import com.aicode.core.theme.Spacing
import com.aicode.core.ui.ChevronRotationStyle
import com.aicode.core.ui.ExpandableChevronIcon
import com.aicode.core.workspace.model.Workspace
import com.aicode.core.workspace.model.WorkspaceRef
import com.aicode.core.workspace.model.WorkspaceType
import com.aicode.feature.workspace.presentation.WorkspaceViewModel
import compose.icons.FeatherIcons
import compose.icons.feathericons.Folder
import compose.icons.feathericons.HardDrive
import compose.icons.feathericons.MoreVertical
import compose.icons.feathericons.Plus

/**
 * 聊天顶栏的工作区入口：显示当前工作区名称，点击在名称下方展开工作区悬浮列表。
 *
 * 首行固定为新建 / 添加外部工作区，其后列出全部工作区，每项右侧有更多菜单（重命名 / 删除）。
 * 选中工作区走调用方传入的 [onSelectWorkspace]（与侧栏共用切换确认与编辑器保存守卫）。
 */
@Composable
fun WorkspaceHeaderSelector(
    viewModel: WorkspaceViewModel,
    isWorkspaceBusy: (Workspace) -> Boolean,
    onSelectWorkspace: (Workspace) -> Unit,
    modifier: Modifier = Modifier
) {
    val workspaces by viewModel.workspaces.collectAsStateWithLifecycle()
    val current by viewModel.current.collectAsStateWithLifecycle()
    val isLocalMode by viewModel.isLocalMode.collectAsStateWithLifecycle()
    val sidebarPreferences by viewModel.sidebarPreferences.collectAsStateWithLifecycle()
    val deleteExternalWorkspaceSessions by viewModel.deleteExternalWorkspaceSessions.collectAsStateWithLifecycle()
    val displayName: (Workspace) -> String = { ws ->
        ws.displayNameFor(sidebarPreferences.alias(ws.ref))
    }
    val createLabel = stringResource(
        if (isLocalMode) R.string.workspace_new_internal else R.string.workspace_new_workspace
    )

    var expanded by remember { mutableStateOf(false) }
    var showCreateDialog by remember { mutableStateOf(false) }
    var moreRef by remember { mutableStateOf<WorkspaceRef?>(null) }
    var renameRef by remember { mutableStateOf<WorkspaceRef?>(null) }
    var deleteRef by remember { mutableStateOf<WorkspaceRef?>(null) }

    val startAddExternal = rememberExternalWorkspaceAdd(
        viewModel = viewModel,
        active = true,
        onAdded = { created -> onSelectWorkspace(created) }
    )

    LaunchedEffect(expanded) {
        if (expanded) viewModel.refreshAvailability()
    }

    Box(modifier = modifier) {
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(Radius.sm))
                .clickable { expanded = true }
                .padding(vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.xs)
        ) {
            Text(
                text = stringResource(R.string.workspace_current_prefix),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1
            )
            Text(
                text = current?.let(displayName) ?: stringResource(R.string.workspace_select),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            ExpandableChevronIcon(
                expanded = expanded,
                style = ChevronRotationStyle.UP_DOWN,
                size = 14.dp,
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            modifier = Modifier.widthIn(max = 320.dp),
            shape = RoundedCornerShape(Radius.xl)
        ) {
            WorkspaceHeaderAction(
                icon = FeatherIcons.Plus,
                label = createLabel,
                onClick = {
                    expanded = false
                    showCreateDialog = true
                }
            )
            if (isLocalMode) {
                WorkspaceHeaderAction(
                    icon = FeatherIcons.HardDrive,
                    label = stringResource(R.string.workspace_add_external),
                    onClick = {
                        expanded = false
                        startAddExternal.start()
                    }
                )
            }
            HorizontalDivider(modifier = Modifier.padding(vertical = Spacing.xs))
            workspaces.forEach { ws ->
                WorkspaceHeaderRow(
                    workspace = ws,
                    displayName = displayName(ws),
                    selected = ws.ref == current?.ref,
                    onClick = {
                        expanded = false
                        onSelectWorkspace(ws)
                    },
                    onMore = {
                        expanded = false
                        moreRef = ws.ref
                    }
                )
            }
        }

        if (showCreateDialog) {
            CreateWorkspaceDialog(
                title = createLabel,
                existingNames = workspaces.flatMap { listOf(it.name, displayName(it)) },
                onConfirm = { name, onResult ->
                    viewModel.createWorkspace(name) { created ->
                        if (created != null) onSelectWorkspace(created)
                        onResult(created != null)
                    }
                },
                onDismiss = { showCreateDialog = false }
            )
        }

        moreRef?.let { ref ->
            val workspace = workspaces.firstOrNull { it.ref == ref }
            if (workspace != null) {
                WorkspaceMoreSheet(
                    displayName = displayName(workspace),
                    canDelete = workspace.canDelete && workspaces.size > 1,
                    onCreateWorktree = null,
                    onRename = {
                        moreRef = null
                        renameRef = workspace.ref
                    },
                    onDelete = {
                        moreRef = null
                        deleteRef = workspace.ref
                    },
                    onDismiss = { moreRef = null }
                )
            } else {
                LaunchedEffect(ref) { moreRef = null }
            }
        }

        renameRef?.let { ref ->
            val workspace = workspaces.firstOrNull { it.ref == ref }
            if (workspace != null) {
                RenameWorkspaceDialog(
                    workspace = workspace,
                    workspaces = workspaces,
                    viewModel = viewModel,
                    onDismiss = { renameRef = null }
                )
            } else {
                LaunchedEffect(ref) { renameRef = null }
            }
        }

        deleteRef?.let { ref ->
            val workspace = workspaces.firstOrNull { it.ref == ref }
            if (workspace != null && workspace.canDelete && workspaces.size > 1) {
                WorkspaceDeleteConfirmDialog(
                    workspace = workspace,
                    displayName = displayName(workspace),
                    deleteExternalWorkspaceSessions = deleteExternalWorkspaceSessions,
                    isWorkspaceBusy = isWorkspaceBusy,
                    onConfirm = { viewModel.deleteWorkspace(it.ref) },
                    onDismiss = { deleteRef = null }
                )
            } else {
                LaunchedEffect(ref) { deleteRef = null }
            }
        }
    }
}

@Composable
private fun WorkspaceHeaderAction(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = Spacing.md, vertical = Spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        AppIcon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(18.dp)
        )
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.primary,
            maxLines = 1
        )
    }
}

@Composable
private fun WorkspaceHeaderRow(
    workspace: Workspace,
    displayName: String,
    selected: Boolean,
    onClick: () -> Unit,
    onMore: () -> Unit
) {
    val external = workspace.type == WorkspaceType.EXTERNAL_LOCAL
    val disabled = !workspace.available
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 44.dp)
            .clickable(enabled = !disabled, onClick = onClick)
            .padding(start = Spacing.md, end = Spacing.xs),
        verticalAlignment = Alignment.CenterVertically
    ) {
        AppIcon(
            imageVector = if (external) FeatherIcons.HardDrive else FeatherIcons.Folder,
            contentDescription = null,
            tint = when {
                disabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                selected -> MaterialTheme.colorScheme.primary
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            },
            modifier = Modifier.size(18.dp)
        )
        Spacer(Modifier.width(Spacing.sm))
        Text(
            text = displayName,
            style = MaterialTheme.typography.bodyMedium,
            color = when {
                disabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                selected -> MaterialTheme.colorScheme.primary
                else -> MaterialTheme.colorScheme.onSurface
            },
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        IconButton(onClick = onMore, modifier = Modifier.size(32.dp)) {
            AppIcon(
                imageVector = FeatherIcons.MoreVertical,
                contentDescription = stringResource(R.string.common_more),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(16.dp)
            )
        }
    }
}
