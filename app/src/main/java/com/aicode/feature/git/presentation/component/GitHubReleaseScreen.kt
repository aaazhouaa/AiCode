package com.aicode.feature.git.presentation.component

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aicode.core.ui.AppIcon
import com.aicode.R
import com.aicode.core.theme.Radius
import com.aicode.core.theme.Spacing
import com.aicode.core.ui.AppTextField
import com.aicode.core.ui.dialogTextFieldColors
import com.aicode.core.ui.settingsPageBackground
import com.aicode.feature.git.domain.model.UploadNameError
import com.aicode.feature.git.domain.model.isNewTagInput
import com.aicode.feature.git.presentation.GitHubReleaseViewModel
import com.aicode.feature.git.presentation.ReleaseFileItem
import com.aicode.feature.git.presentation.ReleaseRepoError
import compose.icons.FeatherIcons
import compose.icons.feathericons.ArrowLeft
import compose.icons.feathericons.ChevronDown
import compose.icons.feathericons.Cloud
import compose.icons.feathericons.Edit2
import compose.icons.feathericons.UploadCloud
import compose.icons.feathericons.X
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * 发布 GitHub Release 全屏页面：选择/输入 Tag、填写标题与描述、勾选 release 构建产物或自选文件，
 * 支持编辑上传文件名。同一 Tag 已有 Release 时由仓库层删除其已有资源并重新上传。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GitHubReleaseScreen(
    viewModel: GitHubReleaseViewModel,
    onNavigateBack: () -> Unit,
    onNavigateToGit: (() -> Unit)? = null
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val uriHandler = LocalUriHandler.current
    var tagsExpanded by remember { mutableStateOf(false) }
    var tagFocused by remember { mutableStateOf(false) }
    var renameTarget by remember { mutableStateOf<ReleaseFileItem?>(null) }
    var renameText by remember { mutableStateOf("") }
    var renameError by remember { mutableStateOf<UploadNameError?>(null) }
    var deleteTarget by remember { mutableStateOf<ReleaseFileItem?>(null) }

    LaunchedEffect(Unit) { viewModel.load() }
    DisposableEffect(Unit) {
        onDispose { viewModel.onPageClosed() }
    }

    val pickFilesLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
        viewModel.addPickedUris(uris)
    }

    // 发布中禁止返回，避免中断创建 Release / 上传资产。
    BackHandler(enabled = state.publishing) { }

    Scaffold(
        containerColor = settingsPageBackground(),
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.git_release_title)) },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = settingsPageBackground(),
                    titleContentColor = MaterialTheme.colorScheme.onBackground
                ),
                navigationIcon = {
                    IconButton(onClick = onNavigateBack, enabled = !state.publishing) {
                        AppIcon(
                            FeatherIcons.ArrowLeft,
                            contentDescription = stringResource(R.string.common_back)
                        )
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
                .padding(top = Spacing.sm, bottom = Spacing.xl),
            verticalArrangement = Arrangement.spacedBy(Spacing.md)
        ) {
            when {
                state.loading -> {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = Spacing.lg),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        Text(
                            text = stringResource(R.string.git_release_loading),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                state.repoError != null -> RepoErrorContent(
                    error = state.repoError!!,
                    hasToken = state.hasToken,
                    onNavigateToGit = onNavigateToGit
                )
                else -> {
                    val repo = state.repo
                    if (repo != null) {
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            shape = RoundedCornerShape(Radius.mdLarge),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(Spacing.md),
                                verticalArrangement = Arrangement.spacedBy(Spacing.xs)
                            ) {
                                Text(
                                    text = stringResource(R.string.git_release_repo_label, repo.fullName),
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                if (!state.hasToken) {
                                    Text(
                                        text = stringResource(R.string.git_release_no_token_hint),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.error
                                    )
                                    if (onNavigateToGit != null) {
                                        TextButton(onClick = onNavigateToGit) {
                                            Text(stringResource(R.string.git_release_go_git))
                                        }
                                    }
                                }
                            }
                        }
                    }

                    val cloudTagSet = state.tags.toSet()
                    val localOnlyTags = state.localTags.filterNot { it in cloudTagSet }
                    val displayTags = state.tags + localOnlyTags
                    Box(modifier = Modifier.fillMaxWidth()) {
                        AppTextField(
                            value = state.tag,
                            onValueChange = viewModel::onTagChange,
                            modifier = Modifier
                                .fillMaxWidth()
                                .onFocusChanged { focusState ->
                                    if (focusState.isFocused) {
                                        tagFocused = true
                                    } else if (tagFocused) {
                                        tagFocused = false
                                        viewModel.normalizeTagOnBlur()
                                    }
                                },
                            label = stringResource(R.string.git_release_tag_label),
                            placeholder = stringResource(R.string.git_release_tag_hint),
                            singleLine = true,
                            enabled = !state.publishing,
                            colors = dialogTextFieldColors(),
                            trailingIcon = {
                                IconButton(
                                    onClick = {
                                        tagsExpanded = true
                                        viewModel.refreshTags()
                                    },
                                    enabled = !state.publishing
                                ) {
                                    AppIcon(
                                        FeatherIcons.ChevronDown,
                                        contentDescription = stringResource(R.string.git_release_tag_label),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        )
                        DropdownMenu(expanded = tagsExpanded, onDismissRequest = { tagsExpanded = false }) {
                            if (displayTags.isEmpty()) {
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            stringResource(
                                                if (state.tagsLoading) R.string.git_release_tags_loading
                                                else R.string.git_release_tags_empty
                                            )
                                        )
                                    },
                                    onClick = { tagsExpanded = false }
                                )
                            } else {
                                displayTags.forEach { tag ->
                                    DropdownMenuItem(
                                        text = {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(Spacing.xs)
                                            ) {
                                                if (tag in cloudTagSet) {
                                                    AppIcon(
                                                        FeatherIcons.Cloud,
                                                        contentDescription = null,
                                                        modifier = Modifier.size(16.dp),
                                                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                                                    )
                                                }
                                                Text(tag)
                                            }
                                        },
                                        onClick = {
                                            viewModel.onTagSelected(tag)
                                            tagsExpanded = false
                                        }
                                    )
                                }
                            }
                        }
                    }
                    state.tagsError?.let { error ->
                        Text(
                            text = stringResource(R.string.git_release_tags_load_failed, error),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                    val trimmedTag = state.tag.trim()
                    if (trimmedTag.isNotEmpty() && localOnlyTags.any { it == trimmedTag }) {
                        Text(
                            text = stringResource(R.string.git_release_tag_local_create_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else if (isNewTagInput(state.tag, state.tags + state.localTags)) {
                        Text(
                            text = stringResource(R.string.git_release_tag_new_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    AppTextField(
                        value = state.title,
                        onValueChange = viewModel::onTitleChange,
                        label = stringResource(R.string.git_release_title_label),
                        placeholder = stringResource(R.string.git_release_title_hint),
                        singleLine = true,
                        enabled = !state.publishing,
                        colors = dialogTextFieldColors()
                    )

                    AppTextField(
                        value = state.body,
                        onValueChange = viewModel::onBodyChange,
                        label = stringResource(R.string.git_release_body_label),
                        singleLine = false,
                        minLines = 3,
                        maxLines = 6,
                        enabled = !state.publishing,
                        colors = dialogTextFieldColors()
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = stringResource(R.string.git_release_files_title),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        TextButton(
                            onClick = { pickFilesLauncher.launch("*/*") },
                            enabled = !state.publishing && !state.importingPicked
                        ) {
                            AppIcon(FeatherIcons.UploadCloud, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(Spacing.xs))
                            Text(stringResource(R.string.git_release_pick_files))
                        }
                    }

                    if (state.files.isEmpty()) {
                        Text(
                            text = stringResource(R.string.git_release_files_empty),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                            state.files.forEach { item ->
                                ReleaseFileRow(
                                    item = item,
                                    enabled = !state.publishing && !state.importingPicked,
                                    onToggle = { viewModel.toggleFile(item.id) },
                                    onLongPress = if (item.picked) null else ({ deleteTarget = item }),
                                    onRename = {
                                        renameTarget = item
                                        renameText = item.uploadName
                                        renameError = null
                                    },
                                    onRemove = { viewModel.removePickedFile(item.id) }
                                )
                            }
                        }
                        Text(
                            text = stringResource(R.string.git_release_files_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    Text(
                        text = stringResource(R.string.git_release_overwrite_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    state.errorText?.let { error ->
                        Surface(
                            color = MaterialTheme.colorScheme.errorContainer,
                            shape = RoundedCornerShape(Radius.mdLarge),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(Spacing.md),
                                verticalArrangement = Arrangement.spacedBy(Spacing.xs)
                            ) {
                                Text(
                                    text = stringResource(R.string.git_release_error_prefix, error),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer
                                )
                                val releaseUrl = state.releaseUrl
                                if (releaseUrl != null) {
                                    Text(
                                        text = stringResource(R.string.git_release_release_link_hint),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onErrorContainer
                                    )
                                    TextButton(onClick = { uriHandler.openUri(releaseUrl) }) {
                                        Text(stringResource(R.string.git_release_open_in_browser))
                                    }
                                }
                            }
                        }
                    }

                    state.success?.let { success ->
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            shape = RoundedCornerShape(Radius.mdLarge),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(Spacing.md),
                                verticalArrangement = Arrangement.spacedBy(Spacing.xs)
                            ) {
                                Text(
                                    text = stringResource(R.string.git_release_success),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                Text(
                                    text = stringResource(R.string.git_release_success_count, success.uploadedCount),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                                    if (success.htmlUrl.isNotBlank()) {
                                        TextButton(onClick = { uriHandler.openUri(success.htmlUrl) }) {
                                            Text(stringResource(R.string.git_release_open_in_browser))
                                        }
                                    }
                                    TextButton(onClick = onNavigateBack) {
                                        Text(stringResource(R.string.git_release_close))
                                    }
                                }
                            }
                        }
                    }

                    if (state.success == null) {
                        Button(
                            onClick = viewModel::publish,
                            enabled = !state.publishing && !state.importingPicked && state.hasToken,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            if (state.publishing) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.onPrimary
                                )
                                Spacer(modifier = Modifier.width(Spacing.sm))
                                Text(state.progressText ?: stringResource(R.string.git_release_publishing))
                            } else {
                                Text(stringResource(R.string.git_release_publish))
                            }
                        }
                    }
                }
            }
        }
    }

    renameTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { if (!state.publishing) renameTarget = null },
            properties = DialogProperties(dismissOnClickOutside = false),
            title = { Text(stringResource(R.string.git_release_rename_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    AppTextField(
                        value = renameText,
                        onValueChange = {
                            renameText = it
                            renameError = null
                        },
                        singleLine = true,
                        enabled = !state.publishing,
                        colors = dialogTextFieldColors()
                    )
                    renameError?.let { error ->
                        Text(
                            text = uploadNameErrorText(error),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val error = viewModel.validateRename(target.id, renameText)
                    if (error != null) {
                        renameError = error
                    } else {
                        viewModel.renameFile(target.id, renameText)
                        renameTarget = null
                    }
                }) {
                    Text(stringResource(R.string.git_release_rename_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { renameTarget = null }) {
                    Text(stringResource(R.string.git_release_rename_cancel))
                }
            }
        )
    }

    deleteTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text(stringResource(R.string.git_release_delete_file_title)) },
            text = { Text(stringResource(R.string.git_release_delete_file_message, target.name)) },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.deleteBuildFile(target.id)
                    deleteTarget = null
                }) {
                    Text(stringResource(R.string.git_release_delete_file_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }) {
                    Text(stringResource(R.string.git_release_rename_cancel))
                }
            }
        )
    }
}

@Composable
private fun RepoErrorContent(
    error: ReleaseRepoError,
    hasToken: Boolean,
    onNavigateToGit: (() -> Unit)?
) {
    val messageRes = when (error) {
        ReleaseRepoError.NO_GIT_REPO -> R.string.git_release_error_no_git_repo
        ReleaseRepoError.NO_REMOTE -> R.string.git_release_error_no_remote
        ReleaseRepoError.UNSUPPORTED_REMOTE -> R.string.git_release_error_unsupported_remote
        ReleaseRepoError.INVALID_REMOTE -> R.string.git_release_error_invalid_remote
    }
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        shape = RoundedCornerShape(Radius.mdLarge),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(Spacing.md),
            verticalArrangement = Arrangement.spacedBy(Spacing.xs)
        ) {
            Text(
                text = stringResource(messageRes),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onErrorContainer
            )
            if (!hasToken) {
                Text(
                    text = stringResource(R.string.git_release_no_token_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer
                )
            }
            if (onNavigateToGit != null) {
                TextButton(onClick = onNavigateToGit) {
                    Text(stringResource(R.string.git_release_go_git))
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ReleaseFileRow(
    item: ReleaseFileItem,
    enabled: Boolean,
    onToggle: () -> Unit,
    onLongPress: (() -> Unit)?,
    onRename: () -> Unit,
    onRemove: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(
                enabled = enabled,
                onClick = onToggle,
                onLongClick = onLongPress
            )
            .padding(vertical = Spacing.xs),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Checkbox(checked = item.selected, onCheckedChange = { onToggle() }, enabled = enabled)
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Spacing.xs)
            ) {
                Text(
                    text = item.uploadName,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                if (item.picked) {
                    Text(
                        text = stringResource(R.string.git_release_picked_badge),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
            val subtitle = buildString {
                formatDateTime(item.lastModified)?.let { append(it).append(" · ") }
                append(formatBytes(item.size))
                item.sourceDir?.takeIf { it.isNotBlank() }?.let { append(" · ").append(it) }
            }
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis
            )
        }
        IconButton(onClick = onRename, enabled = enabled) {
            AppIcon(
                FeatherIcons.Edit2,
                contentDescription = stringResource(R.string.git_release_file_rename),
                modifier = Modifier.size(16.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (item.picked) {
            IconButton(onClick = onRemove, enabled = enabled) {
                AppIcon(
                    FeatherIcons.X,
                    contentDescription = stringResource(R.string.git_release_remove),
                    modifier = Modifier.size(16.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun uploadNameErrorText(error: UploadNameError): String = when (error) {
    UploadNameError.BLANK -> stringResource(R.string.git_release_rename_error_blank)
    UploadNameError.INVALID_CHARACTER -> stringResource(R.string.git_release_rename_error_invalid_character)
    UploadNameError.INVALID_NAME -> stringResource(R.string.git_release_rename_error_invalid_name)
    UploadNameError.DUPLICATE -> stringResource(R.string.git_release_rename_error_duplicate)
}

private val fileDateTimeFormatter: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.getDefault())

private fun formatDateTime(epochMs: Long): String? =
    if (epochMs <= 0L) null
    else Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault()).format(fileDateTimeFormatter)

private fun formatBytes(bytes: Long): String = when {
    bytes >= 1024L * 1024 * 1024 -> String.format(Locale.US, "%.2f GB", bytes / 1024.0 / 1024 / 1024)
    bytes >= 1024L * 1024 -> String.format(Locale.US, "%.2f MB", bytes / 1024.0 / 1024)
    bytes >= 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
    else -> "$bytes B"
}
