package com.aicode.feature.git.data.repository

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import com.aicode.core.net.GitHubApi
import com.aicode.core.net.GitHubApiException
import com.aicode.core.net.GitHubTokenLookup
import com.aicode.core.workspace.FileAccessProvider
import com.aicode.core.workspace.FileEntry
import com.aicode.feature.git.domain.GitHubRemoteParseResult
import com.aicode.feature.git.domain.GitHubRepoRef
import com.aicode.feature.git.domain.GitRepository
import com.aicode.feature.git.domain.model.ReleaseBuildFile
import com.aicode.feature.git.domain.model.ReleasePublishResult
import com.aicode.feature.git.domain.model.ReleasePublishSource
import com.aicode.feature.git.domain.model.ReleasePublishStage
import com.aicode.feature.git.domain.parseGitHubRemoteUrl
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl

/** 当前项目仓库解析结果。 */
sealed interface ReleaseRepoResolution {
    data class Ready(val repo: GitHubRepoRef) : ReleaseRepoResolution
    data object NoGitRepo : ReleaseRepoResolution
    data object NoRemote : ReleaseRepoResolution
    data object UnsupportedRemote : ReleaseRepoResolution
    data object InvalidRemote : ReleaseRepoResolution
}

/** 未配置 github.com 访问令牌。 */
class NoGitHubTokenException : IOException("GitHub token missing")

/** 从系统文件选择器导入并缓存到本地的自选文件。 */
data class PickedReleaseFile(
    val file: File,
    val name: String,
    val size: Long,
    val lastModified: Long
)

/**
 * GitHub Release 发布仓库：解析当前项目 GitHub 仓库、扫描 release 构建输出目录、
 * 拉取远端 Tag、导入自选文件，以及创建/覆盖 Release 并上传资产。
 *
 * 同一 Tag 已存在 Release 时：按填写情况更新标题/描述，分页列出全部旧资产并逐个删除，
 * 再上传本次所选文件；Release 记录本身保留。所有网络请求经 [GitHubApi] 直连
 * `api.github.com` / `uploads.github.com`，token 不会随镜像或其它主机发出。
 */
@Singleton
class GitHubReleaseRepository @Inject constructor(
    private val gitRepository: GitRepository,
    private val fileAccess: FileAccessProvider,
    private val api: GitHubApi,
    private val tokenLookup: GitHubTokenLookup,
    @param:ApplicationContext private val context: Context
) {
    /**
     * 按 Git 页相同的仓库解析规则确定当前仓库（当前选中仓库不在发现列表时回退工作区根优先），
     * 再解析 `remote.origin.url`。
     */
    suspend fun resolveCurrentRepo(): ReleaseRepoResolution {
        val repos = runCatching { gitRepository.discoverRepos() }.getOrDefault(emptyList())
        if (repos.isEmpty()) return ReleaseRepoResolution.NoGitRepo
        val effective = gitRepository.currentRepoPath?.takeIf { it in repos } ?: repos.firstOrNull()
            ?: return ReleaseRepoResolution.NoGitRepo
        gitRepository.setRepoPath(effective)
        val url = runCatching { gitRepository.getRepoUrl() }.getOrDefault("")
        return when (val parsed = parseGitHubRemoteUrl(url)) {
            is GitHubRemoteParseResult.GitHub -> ReleaseRepoResolution.Ready(parsed.repo)
            GitHubRemoteParseResult.Empty -> ReleaseRepoResolution.NoRemote
            GitHubRemoteParseResult.NotGitHub -> ReleaseRepoResolution.UnsupportedRemote
            GitHubRemoteParseResult.Invalid -> ReleaseRepoResolution.InvalidRemote
        }
    }

    /** 当前仓库根的容器路径（`~/workspace` 或 `~/workspace/<相对路径>`）。 */
    fun repoRootContainerPath(): String = gitRepository.repoContainerPath()

    /** 当前仓库的项目键（工作区实例 + 仓库路径），供按项目持久化发布页数据。 */
    fun repoProjectKey(): String = gitRepository.repoProjectKey()

    suspend fun hasGitHubToken(): Boolean =
        tokenLookup.tokenFor(GITHUB_TOKEN_HOST)?.isNotBlank() == true

    /** 远端 Tag 列表（最近 100 个）；失败由调用方展示原因。 */
    suspend fun loadTags(repo: GitHubRepoRef): List<String> {
        val body = api.getJsonDetailed(apiUrl("repos", repo.owner, repo.repo, "tags", query = mapOf("per_page" to "100")))
        val array = JsonParser.parseString(body).asJsonArray
        return array.mapNotNull { element ->
            runCatching { element.asJsonObject.get("name")?.asString }.getOrNull()
        }.filter { it.isNotBlank() }
    }

    /** 本地 Tag 名列表（与云端 Tag 一起供发布页下拉选择）；本地读取失败返回空列表。 */
    suspend fun loadLocalTags(): List<String> =
        runCatching { gitRepository.localTagNames() }.getOrDefault(emptyList())

    /**
     * 扫描当前项目的构建输出目录（名为 `output` / `outputs` 的目录），列出其中所有安装包：
     * 包含 debug / release 等所有构建类型，支持 Android（`.apk` / `.aab`）、iOS（`.ipa`）、
     * Windows（`.exe` / `.msi` / `.msix` / `.appx`）、macOS（`.dmg` / `.pkg`）与
     * Linux（`.deb` / `.rpm` / `.AppImage` / `.snap`）等安装包格式。
     * 搜索从仓库根向下最多 [MAX_OUTPUT_SEARCH_DEPTH] 层，跳过隐藏目录与常见无关目录。
     */
    suspend fun listReleaseBuildFiles(repoRoot: String): List<ReleaseBuildFile> = withContext(Dispatchers.IO) {
        val root = repoRoot.trimEnd('/')
        val files = mutableListOf<ReleaseBuildFile>()
        for (outputDir in findOutputDirs(root)) {
            collectInstallerFiles(root, outputDir, files)
        }
        files.sortedWith(compareBy({ it.sourceDir }, { it.name }))
    }

    /** 把系统文件选择器返回的 Uri 复制到应用 cache，返回缓存文件、显示名与大小；读取失败返回 null。 */
    suspend fun importPickedUri(uri: Uri): PickedReleaseFile? = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        var displayName: String? = null
        var lastModified = 0L
        runCatching {
            resolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, DocumentsContract.Document.COLUMN_LAST_MODIFIED),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIndex >= 0) displayName = cursor.getString(nameIndex)
                    val modifiedIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                    if (modifiedIndex >= 0 && !cursor.isNull(modifiedIndex)) {
                        lastModified = cursor.getLong(modifiedIndex)
                    }
                }
            }
        }
        val resolvedName = displayName?.trim()?.takeIf { it.isNotEmpty() }
            ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            ?: DEFAULT_PICKED_NAME
        val dir = pickedCacheDir().apply { if (!exists()) mkdirs() }
        val cacheFile = File(dir, UUID.randomUUID().toString())
        val copied = runCatching {
            resolver.openInputStream(uri)?.use { input ->
                cacheFile.outputStream().use { output -> input.copyTo(output) }
                true
            } ?: false
        }.getOrDefault(false)
        if (!copied) {
            runCatching { cacheFile.delete() }
            null
        } else {
            if (lastModified > 0) runCatching { cacheFile.setLastModified(lastModified) }
            PickedReleaseFile(
                file = cacheFile,
                name = resolvedName,
                size = cacheFile.length(),
                lastModified = lastModified.takeIf { it > 0 } ?: cacheFile.lastModified()
            )
        }
    }

    /** 清理自选文件的缓存目录。 */
    suspend fun cleanupPickedFiles() = withContext(Dispatchers.IO) {
        runCatching { pickedCacheDir().deleteRecursively() }
        Unit
    }

    /**
     * 删除构建产物文件：直接删除磁盘上的文件（本地模式删宿主文件，远程模式删服务器文件），
     * 不是仅从列表隐藏。删除后文件仍存在则视为失败并抛出异常。
     */
    suspend fun deleteBuildFile(containerPath: String) = withContext(Dispatchers.IO) {
        fileAccess.delete(containerPath)
        if (fileAccess.exists(containerPath)) throw IOException("delete failed: $containerPath")
    }

    /**
     * 发布 Release 并上传文件。
     *
     * 1. 先把构建产物取到本地（远程工作区经 SFTP 下载），避免远端改动后才发现文件不可读；
     * 2. 查找同 Tag 的已有 Release：存在则按填写情况更新标题/描述、分页列出全部资产并逐个删除；
     *    不存在则创建 Release（tag 不存在时由 GitHub 基于远程默认分支自动创建）；
     * 3. 逐个上传所选文件。
     *
     * [onReleaseReady] 在 Release 已创建或已定位后回调（上传中途失败时调用方仍可展示链接）；
     * [onStage] 回调各阶段进度。
     */
    suspend fun publish(
        repo: GitHubRepoRef,
        tag: String,
        title: String,
        body: String,
        sources: List<ReleasePublishSource>,
        onReleaseReady: (releaseId: Long, htmlUrl: String) -> Unit,
        onStage: (ReleasePublishStage) -> Unit
    ): ReleasePublishResult = withContext(Dispatchers.IO) {
        if (tokenLookup.tokenFor(GITHUB_TOKEN_HOST).isNullOrBlank()) throw NoGitHubTokenException()
        val prepared = sources.mapIndexed { index, source ->
            onStage(ReleasePublishStage.PreparingFiles(index + 1, sources.size, source.uploadName))
            val file = when (source) {
                is ReleasePublishSource.BuildOutput -> fileAccess.copyToLocal(source.containerPath)
                is ReleasePublishSource.Picked -> source.file
            }
            PreparedUpload(file, source.uploadName)
        }

        onStage(ReleasePublishStage.CheckingRelease)
        val existing = findReleaseByTag(repo, tag)
        val releaseId: Long
        val htmlUrl: String
        if (existing != null) {
            releaseId = existing.id
            htmlUrl = existing.htmlUrl
            val patch = JsonObject()
            if (title.isNotBlank()) patch.addProperty("name", title.trim())
            if (body.isNotBlank()) patch.addProperty("body", body)
            if (patch.size() > 0) {
                onStage(ReleasePublishStage.UpdatingRelease(releaseId))
                api.patchJson(apiUrl("repos", repo.owner, repo.repo, "releases", releaseId.toString()), patch.toString())
            }
            onReleaseReady(releaseId, htmlUrl)
            val assets = listReleaseAssets(repo, releaseId)
            assets.forEachIndexed { index, asset ->
                onStage(ReleasePublishStage.DeletingAssets(index + 1, assets.size, asset.name))
                api.delete(apiUrl("repos", repo.owner, repo.repo, "releases", "assets", asset.id.toString()))
            }
        } else {
            ensureRemoteTagFromLocal(repo, tag, onStage)
            val payload = JsonObject().apply {
                addProperty("tag_name", tag)
                addProperty("name", title.trim().ifBlank { tag })
                addProperty("body", body)
            }
            val created = api.postJson(apiUrl("repos", repo.owner, repo.repo, "releases"), payload.toString())
            val obj = JsonParser.parseString(created).asJsonObject
            releaseId = obj.get("id").asLong
            htmlUrl = obj.get("html_url")?.asString.orEmpty()
            onReleaseReady(releaseId, htmlUrl)
        }

        prepared.forEachIndexed { index, upload ->
            val totalBytes = upload.file.length()
            onStage(ReleasePublishStage.Uploading(index + 1, prepared.size, upload.uploadName, 0L, totalBytes))
            val url = uploadsUrl(repo, releaseId, upload.uploadName)
            api.postFile(url, upload.file, contentTypeFor(upload.uploadName)) { sent ->
                onStage(ReleasePublishStage.Uploading(index + 1, prepared.size, upload.uploadName, sent, totalBytes))
            }
        }
        ReleasePublishResult(releaseId = releaseId, htmlUrl = htmlUrl, uploadedCount = prepared.size)
    }

    private data class PreparedUpload(val file: File, val uploadName: String)

    private data class ExistingRelease(val id: Long, val htmlUrl: String)

    private data class ExistingAsset(val id: Long, val name: String)

    /**
     * 本地存在该 Tag 且云端还没有时，按本地 Tag 指向的提交在云端创建同名 Tag，
     * 避免 GitHub 创建 Release 时把不存在的 Tag 建到远程默认分支的最新提交上。
     * 本地不存在或云端已有该 Tag 时保持原行为。
     */
    private suspend fun ensureRemoteTagFromLocal(
        repo: GitHubRepoRef,
        tag: String,
        onStage: (ReleasePublishStage) -> Unit
    ) {
        val sha = gitRepository.localTagCommitHash(tag) ?: return
        if (remoteTagExists(repo, tag)) return
        onStage(ReleasePublishStage.CreatingTag(tag))
        val payload = JsonObject().apply {
            addProperty("ref", "refs/tags/$tag")
            addProperty("sha", sha)
        }
        try {
            api.postJson(apiUrl("repos", repo.owner, repo.repo, "git", "refs"), payload.toString())
        } catch (e: GitHubApiException) {
            // 并发发布或页面加载后云端被他人创建同名 Tag 时视为已存在。
            if (e.statusCode == 422 && e.message?.contains("already exists", ignoreCase = true) == true) return
            throw e
        }
    }

    private suspend fun remoteTagExists(repo: GitHubRepoRef, tag: String): Boolean {
        val segments = buildList {
            addAll(listOf("repos", repo.owner, repo.repo, "git", "ref", "tags"))
            addAll(tag.split('/'))
        }
        return try {
            api.getJsonDetailed(apiUrl(*segments.toTypedArray()))
            true
        } catch (e: GitHubApiException) {
            if (e.statusCode == 404) false else throw e
        }
    }

    private suspend fun findReleaseByTag(repo: GitHubRepoRef, tag: String): ExistingRelease? {
        val url = apiUrl("repos", repo.owner, repo.repo, "releases", "tags", tag)
        return try {
            val obj = JsonParser.parseString(api.getJsonDetailed(url)).asJsonObject
            ExistingRelease(obj.get("id").asLong, obj.get("html_url")?.asString.orEmpty())
        } catch (e: GitHubApiException) {
            if (e.statusCode == 404) null else throw e
        }
    }

    private suspend fun listReleaseAssets(repo: GitHubRepoRef, releaseId: Long): List<ExistingAsset> {
        val assets = mutableListOf<ExistingAsset>()
        var page = 1
        while (true) {
            val url = apiUrl(
                "repos", repo.owner, repo.repo, "releases", releaseId.toString(), "assets",
                query = mapOf("per_page" to ASSET_PAGE_SIZE.toString(), "page" to page.toString())
            )
            val array = JsonParser.parseString(api.getJsonDetailed(url)).asJsonArray
            array.forEach { element ->
                val obj = element.asJsonObject
                assets += ExistingAsset(obj.get("id").asLong, obj.get("name")?.asString.orEmpty())
            }
            if (array.size() < ASSET_PAGE_SIZE) break
            page++
        }
        return assets
    }

    /** 从仓库根逐层查找名为 `output` / `outputs` 的构建输出目录，最多 [MAX_OUTPUT_SEARCH_DEPTH] 层。 */
    private fun findOutputDirs(root: String): List<String> {
        val result = mutableListOf<String>()
        val visited = HashSet<String>()
        val queue = ArrayDeque<Pair<String, Int>>()
        queue += root to 0
        while (queue.isNotEmpty()) {
            val (dir, depth) = queue.removeFirst()
            if (!visited.add(dir)) continue
            if (depth >= MAX_OUTPUT_SEARCH_DEPTH) continue
            for (entry in listDir(dir)) {
                if (!entry.isDirectory) continue
                val name = entry.name
                if (name.startsWith(".") || name in SEARCH_IGNORED_DIRS) continue
                val child = "$dir/$name"
                if (name.equals("output", true) || name.equals("outputs", true)) {
                    result += child
                } else {
                    queue += child to depth + 1
                }
            }
        }
        return result
    }

    /** 列出 [outputDir] 下所有安装包文件（含各级子目录）。 */
    private fun collectInstallerFiles(root: String, outputDir: String, files: MutableList<ReleaseBuildFile>) {
        val visited = HashSet<String>()
        val queue = ArrayDeque<String>()
        queue += outputDir
        while (queue.isNotEmpty()) {
            val dir = queue.removeFirst()
            if (!visited.add(dir)) continue
            for (entry in listDir(dir)) {
                if (entry.isDirectory) {
                    if (!entry.name.startsWith(".")) queue += "$dir/${entry.name}"
                    continue
                }
                if (!isInstallerFile(entry.name)) continue
                files += ReleaseBuildFile(
                    containerPath = "$dir/${entry.name}",
                    name = entry.name,
                    size = entry.size,
                    lastModified = entry.lastModified,
                    sourceDir = dir.removePrefix("$root/").ifEmpty { dir }
                )
            }
        }
    }

    private fun isInstallerFile(name: String): Boolean =
        name.substringAfterLast('.', "").lowercase() in INSTALLER_EXTENSIONS

    private fun listDir(path: String): List<FileEntry> =
        runCatching { fileAccess.listFiles(path) }.getOrDefault(emptyList())

    private fun pickedCacheDir(): File = File(context.cacheDir, PICKED_CACHE_DIR)

    private fun apiUrl(vararg segments: String, query: Map<String, String> = emptyMap()): String {
        val builder = API_BASE.toHttpUrl().newBuilder()
        segments.forEach { builder.addPathSegment(it) }
        query.forEach { (key, value) -> builder.addQueryParameter(key, value) }
        return builder.build().toString()
    }

    private fun uploadsUrl(repo: GitHubRepoRef, releaseId: Long, uploadName: String): String =
        UPLOADS_BASE.toHttpUrl().newBuilder()
            .addPathSegment("repos")
            .addPathSegment(repo.owner)
            .addPathSegment(repo.repo)
            .addPathSegment("releases")
            .addPathSegment(releaseId.toString())
            .addPathSegment("assets")
            .addQueryParameter("name", uploadName)
            .build()
            .toString()

    private fun contentTypeFor(name: String): String =
        when (name.substringAfterLast('.', "").lowercase()) {
            "apk" -> "application/vnd.android.package-archive"
            "zip" -> "application/zip"
            "txt", "md" -> "text/plain"
            "json" -> "application/json"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            else -> "application/octet-stream"
        }

    private companion object {
        const val GITHUB_TOKEN_HOST = "github.com"
        const val API_BASE = "https://api.github.com"
        const val UPLOADS_BASE = "https://uploads.github.com"
        const val PICKED_CACHE_DIR = "release_picked"
        const val DEFAULT_PICKED_NAME = "file"
        const val ASSET_PAGE_SIZE = 100
        const val MAX_OUTPUT_SEARCH_DEPTH = 10
        val SEARCH_IGNORED_DIRS = setOf(
            "node_modules", "src", "docs", "doc", "website", "public", "assets",
            "intermediates", "generated", "kspCaches", "kotlin", "tmp", "reports", "test-results",
            "samples", "test", "tests"
        )
        val INSTALLER_EXTENSIONS = setOf(
            "apk", "aab", "apks", "xapk", "apkm", "ipa",
            "exe", "msi", "msix", "msixbundle", "appx",
            "dmg", "pkg", "deb", "rpm", "appimage", "snap"
        )
    }
}
