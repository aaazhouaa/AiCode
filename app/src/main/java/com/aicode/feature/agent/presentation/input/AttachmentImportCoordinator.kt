package com.aicode.feature.agent.presentation.input

import android.content.Context
import android.net.Uri
import android.widget.Toast
import com.aicode.core.share.SharedFileReceiver
import com.aicode.core.share.SharedFileRequest
import com.aicode.core.util.FileLogger
import com.aicode.core.workspace.FileAccessProvider
import com.aicode.feature.agent.presentation.component.MAX_PENDING_ATTACHMENTS
import com.aicode.feature.agent.presentation.component.copyUriToDraftAttachment
import com.aicode.feature.agent.presentation.component.copyUriToWorkspace
import com.aicode.feature.agent.presentation.component.emptyWorkspaceMessage
import com.aicode.feature.agent.presentation.component.hasAttachmentSlots
import com.aicode.feature.agent.presentation.component.maxAttachmentMessage
import com.aicode.feature.agent.presentation.component.partialUploadMessage
import com.aicode.feature.agent.presentation.component.selectedAttachments
import com.aicode.feature.agent.presentation.component.toPendingAttachment
import com.aicode.feature.agent.presentation.component.uploadFallbackError
import com.aicode.feature.agent.presentation.component.uploadSuccessMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

private const val ATTACHMENT_LOG_TAG = "AIChatPanelAttachment"

/**
 * 附件导入：把外部 URI（选择器 / 分享）拷贝进工作区或草稿缓存并加入当前会话待发送附件。
 *
 * 拷贝跑在 ViewModel 作用域而非组合作用域：分享接收等场景下聊天页可能因导航、配置变化重建，
 * 组合销毁不应中断正在拷贝的文件，取消也不是上传失败。
 */
internal class AttachmentImportCoordinator(
    private val context: Context,
    private val fileAccess: FileAccessProvider,
    private val drafts: ChatDraftStore,
    private val sharedFileReceiver: SharedFileReceiver,
    private val currentSessionId: StateFlow<String?>,
    private val usesPluginAttachmentWorkflow: () -> Boolean,
    private val scope: CoroutineScope
) {
    private val _uploadingCount = MutableStateFlow(0)
    val uploadingCount: StateFlow<Int> = _uploadingCount.asStateFlow()

    private var sharedImportJob: Job? = null

    fun importPicked(uris: List<Uri>, images: Boolean, projectRoot: String) {
        if (uris.isEmpty()) return
        val queue = ArrayDeque(uris)
        scope.launch { importBatch(queue, images, projectRoot) }
    }

    /** 取走待处理的分享请求并导入；运行中再次触发不重复处理，期间新到的分享在本轮结束后接着处理。 */
    fun importPendingShared(projectRoot: String) {
        if (sharedImportJob?.isActive == true) return
        sharedImportJob = scope.launch {
            while (true) {
                val request = sharedFileReceiver.take() ?: break
                val remainingImages = ArrayDeque(request.images)
                val remainingFiles = ArrayDeque(request.files)
                var textApplied = request.text.isBlank()
                try {
                    if (!textApplied) {
                        currentSessionId.value?.let { drafts.appendText(it, request.text) }
                        textApplied = true
                    }
                    if (remainingImages.isNotEmpty()) importBatch(remainingImages, true, projectRoot)
                    if (remainingFiles.isNotEmpty()) importBatch(remainingFiles, false, projectRoot)
                } catch (e: CancellationException) {
                    // 作用域被取消（如 Activity 销毁）：未处理完的部分放回缓冲区，下次进入聊天页再导入
                    val leftover = SharedFileRequest(
                        images = remainingImages.toList(),
                        files = remainingFiles.toList(),
                        text = if (textApplied) "" else request.text
                    )
                    sharedFileReceiver.submit(leftover)
                    throw e
                }
            }
        }
    }

    /**
     * 逐项导入 [queue]：成功或失败后从队列移除，取消时保留当前项供重新提交；
     * 正常结束后清空队列（超出附件上限被跳过的部分按原行为丢弃）。
     */
    private suspend fun importBatch(queue: ArrayDeque<Uri>, images: Boolean, projectRoot: String) {
        if (queue.isEmpty()) return
        val useDraftCache = usesPluginAttachmentWorkflow()
        if (projectRoot.isBlank() && !useDraftCache) {
            Toast.makeText(context, emptyWorkspaceMessage(context), Toast.LENGTH_SHORT).show()
            queue.clear()
            return
        }
        val sessionId = currentSessionId.value
        val pendingCount = sessionId?.let { drafts.attachmentDrafts.value[it]?.size } ?: 0
        if (!hasAttachmentSlots(pendingCount)) {
            Toast.makeText(context, maxAttachmentMessage(context, MAX_PENDING_ATTACHMENTS), Toast.LENGTH_SHORT).show()
            queue.clear()
            return
        }
        val selected = selectedAttachments(queue.toList(), pendingCount)
        val skipped = queue.size - selected.size
        var successCount = 0
        val failures = mutableListOf<String>()
        _uploadingCount.value += selected.size
        try {
            for (uri in selected) {
                try {
                    val uploaded = if (useDraftCache) {
                        copyUriToDraftAttachment(context, uri, includeImageData = images)
                    } else {
                        copyUriToWorkspace(context, uri, fileAccess, includeImageData = images)
                            .toPendingAttachment()
                    }
                    sessionId?.let { drafts.addAttachment(it, uploaded) }
                    successCount += 1
                } catch (e: CancellationException) {
                    throw e
                } catch (error: Throwable) {
                    FileLogger.w(
                        ATTACHMENT_LOG_TAG,
                        "读取选中文件失败 uri=$uri scheme=${uri.scheme} " +
                            "authority=${uri.authority} mime=${runCatching { context.contentResolver.getType(uri) }.getOrNull()}",
                        error
                    )
                    failures += (error.message ?: uploadFallbackError(context))
                }
                queue.removeFirst()
            }
        } finally {
            _uploadingCount.value = (_uploadingCount.value - selected.size).coerceAtLeast(0)
        }
        queue.clear()
        when {
            successCount == 0 && failures.isNotEmpty() ->
                Toast.makeText(context, failures.first(), Toast.LENGTH_LONG).show()
            skipped > 0 || failures.isNotEmpty() ->
                Toast.makeText(context, partialUploadMessage(context, successCount), Toast.LENGTH_LONG).show()
            else ->
                Toast.makeText(context, uploadSuccessMessage(context, successCount), Toast.LENGTH_SHORT).show()
        }
    }
}
