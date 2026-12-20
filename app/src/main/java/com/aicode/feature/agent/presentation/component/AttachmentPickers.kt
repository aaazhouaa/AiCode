package com.aicode.feature.agent.presentation.component

import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aicode.R
import com.aicode.feature.agent.presentation.AIAgentViewModel
import java.io.File

/** 附件选择、拍照与上传进度；由聊天页入口组合一次，输入框与上传横幅共用。 */
internal class AttachmentUploadState(
    val uploadingCount: State<Int>,
    val pickFiles: () -> Unit,
    val pickImages: () -> Unit,
    val takePhoto: () -> Unit,
    val removePendingAttachment: (Int) -> Unit,
    val handlePickedAttachments: (List<Uri>, Boolean) -> Unit,
)

/**
 * 附件入口：系统文件选择器、相册多选与拍照。
 * 选中后的拷贝/上传由 ViewModel 作用域执行（见 AttachmentImportCoordinator），不随本组合销毁而取消。
 */
@Composable
internal fun rememberAttachmentUploadState(
    viewModel: AIAgentViewModel,
    projectRoot: String
): AttachmentUploadState {
    val context = LocalContext.current
    val uploadingCount = viewModel.uploadingAttachmentCount.collectAsStateWithLifecycle()
    var cameraPhotoUri by remember { mutableStateOf<Uri?>(null) }

    fun handlePickedAttachments(uris: List<Uri>, images: Boolean) {
        viewModel.importPickedAttachments(uris, images, projectRoot)
    }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        handlePickedAttachments(uris, images = false)
    }
    val imagePicker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { uris ->
        handlePickedAttachments(uris, images = true)
    }

    // 拍照：输出到 cache 临时文件（FileProvider 授权 uri），拍完按图片附件处理。
    val takePictureLauncher = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { success ->
        val uri = cameraPhotoUri
        cameraPhotoUri = null
        if (success && uri != null) {
            handlePickedAttachments(listOf(uri), images = true)
        }
    }

    fun takePhoto() {
        val photoFile = File(context.cacheDir, "camera_${System.currentTimeMillis()}.jpg")
        val uri = runCatching {
            androidx.core.content.FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                photoFile
            )
        }.getOrNull()
        if (uri == null) {
            Toast.makeText(context, context.getString(R.string.chat_camera_file_failed), Toast.LENGTH_SHORT).show()
            return
        }
        cameraPhotoUri = uri
        takePictureLauncher.launch(uri)
    }

    return AttachmentUploadState(
        uploadingCount = uploadingCount,
        pickFiles = { filePicker.launch(arrayOf("*/*")) },
        pickImages = {
            imagePicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        },
        takePhoto = ::takePhoto,
        removePendingAttachment = { index -> viewModel.removeAttachmentDraft(index) },
        handlePickedAttachments = ::handlePickedAttachments
    )
}
