package com.aicode.feature.git.domain

import com.aicode.core.util.FileLogger
import com.aicode.feature.execution.domain.CommandEngine
import com.aicode.feature.git.domain.model.GitBranch
import com.aicode.feature.git.domain.model.GitCommit
import com.aicode.feature.git.domain.model.GitFileChange
import com.aicode.feature.git.domain.model.GitGraph
import com.aicode.feature.git.domain.model.GitGraphRef
import com.aicode.feature.git.domain.model.GraphCommit
import com.aicode.feature.git.domain.model.GitStash
import com.aicode.feature.git.domain.model.GitStatus
import com.aicode.feature.git.domain.model.GitTag
import com.aicode.feature.execution.domain.ExecutionModeHolder
import com.aicode.feature.execution.domain.WorkspacePathMapper
import com.aicode.feature.workspace.domain.repository.WorkspaceRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "GitRepository"

/**
 * 在容器内执行 git 命令并解析输出。
 *
 * 直接复用 [LinuxContainerEngine.runCommandSync]（cwd = 当前工作区，绑定挂载到 ~/workspace），
 * 不经 agent 工具链 / 权限引擎——Git 页是用户主动操作。所有输出解析为纯领域模型。
 *
 * 命令经 [shellQuote] 逐参数转义后拼成单条 `git ...` 字符串交给 `/bin/sh -c`，故格式串里的
 * `|`、`%(...)`、含空格的路径都能安全传递。
 *
 * 所有命令带 `-c core.quotepath=false`：git 默认把路径里的非 ASCII 字节转成八进制转义
 * （`中文` → `\344\270\255\346\226\207`），关掉后直接输出 UTF-8 原文，中文目录/文件名不再乱码。
 */
@Singleton
class GitRepository @Inject constructor(
    private val engine: CommandEngine,
    private val workspaceRepository: WorkspaceRepository,
    private val executionModeHolder: ExecutionModeHolder
) {
    /** 当前选中的 git 仓库路径；null 表示未指定（用工作区根）。 */
    @Volatile
    var currentRepoPath: String? = null
        private set

    private companion object {
        /** 提交拓扑图每页加载条数。首批与每次「加载更多」都取这么多条，超过的需滚到底再拉。 */
        const val GRAPH_PAGE_SIZE = 100

        /** diff 允许读取的单侧文件字节上限：超过则不拉内容，直接降级为「文件过大」。 */
        const val MAX_DIFF_FILE_BYTES = 2L * 1024 * 1024

        val COMMIT_HASH_REGEX = Regex("[0-9a-fA-F]{40,64}")

        /** 上游仓库（fork 来源原仓库）的固定远端名。 */
        const val UPSTREAM_REMOTE = "upstream"

        /** 本地配置里记录的上游分支（如 upstream/main）。 */
        private const val UPSTREAM_REF_CONFIG = "aicode.upstreamRef"
    }
    /**
     * 执行一条 `git` 子命令，返回合并后的 stdout+stderr 文本。仅用于只读命令（status/branches/log/remote 等）：
     * 这些靠输出解析、容错，git 非零退出码不会让 UI 误判（解析得空罢了）。凭据由 `credential.helper=store`
     * 经凭据文件自动注入（见 [com.aicode.feature.credentials.data.repository.FileCredentialRepository]），
     * 不在此按命令塞 `http.extraHeader`。
     * 每条参数经 [shellQuote] 单引号转义，含空格/特殊字符的值（提交消息、含空格路径等）安全传递。
     */
    private suspend fun git(
        vararg args: String
    ): String = gitRaw(args)

    /** 当前 git 命令的执行目录：选中了当前工作区内的子目录仓库才使用其路径，否则回到工作区根。 */
    private fun repoCwd(): String {
        val workspace = workspaceRepository.currentPath().trimEnd('/')
        val selected = currentRepoPath?.trimEnd('/')
        return selected?.takeIf { it == workspace || it.startsWith("$workspace/") } ?: workspace
    }

    /** 设置当前选中的 git 仓库路径（null 回到工作区根）。 */
    fun setRepoPath(path: String?) {
        currentRepoPath = path
    }

    /**
     * 发现工作区里的 git 仓库：工作区根 + 一层直接子目录。
     * 本地模式用 File 列子目录；远程模式下 File 操作无效（路径是远程的），runCatching 捕获后
     * 自动退化为只检查工作区根。返回按「根优先、子目录按名称排序」的路径列表。
     */
    suspend fun discoverRepos(): List<String> {
        val root = workspaceRepository.currentPath()
        val candidates = mutableListOf(root)
        // 容器内只绑定了工作区根（cwd 固定 /root/workspace），子目录只能按相对路径探测，
        // 宿主绝对路径在容器里不存在。回显仍用宿主路径，供上层与 UI 比对。
        val probePaths = mutableMapOf(root to ".")
        if (!executionModeHolder.capabilities().isRemoteEnvironment) {
            runCatching {
                // 隐藏目录（.git/.gradle/.github 等）不可能是一级仓库，扫进来只会白起进程。
                java.io.File(root).listFiles { f -> f.isDirectory && !f.name.startsWith(".") }
                    ?.sortedBy { it.name }
                    ?.forEach {
                        candidates.add(it.absolutePath)
                        probePaths[it.absolutePath] = "./${it.name}"
                    }
            }
        }
        if (candidates.size == 1) return candidates.filter { isGitRepo(it) }
        // 一条 shell 批量判断：每个目录各起一个 PRoot 进程是 Git 页首屏的主要开销（实测 ~153ms/次）。
        val script = candidates.joinToString("\n") { dir ->
            val probe = probePaths[dir] ?: "."
            "if git -C ${shellQuote(probe)} rev-parse --is-inside-work-tree >/dev/null 2>&1; then printf '%s\\n' ${shellQuote(dir)}; fi"
        }
        val output = runCatching { engine.runCommandSyncUnbounded(script, root).output }.getOrDefault("")
        val found = output.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toHashSet()
        return candidates.filter { it in found }
    }

    /** 指定路径是否处于 git 工作树内（用于仓库发现与手动指定校验）。 */
    suspend fun isGitRepo(path: String): Boolean {
        return runCatching {
            engine.runCommandSyncUnbounded("git rev-parse --is-inside-work-tree", path).output.trim() == "true"
        }.getOrElse { false }
    }

    /**
     * 列出工作区根的一层直接子目录（供仓库选择弹窗展示扫描范围）。
     * 本地模式用 File 列；远程模式下 File 操作无效（路径是远程的），runCatching 捕获后返回空。
     */
    fun listSubdirectories(): List<String> {
        if (executionModeHolder.capabilities().isRemoteEnvironment) return emptyList()
        val root = workspaceRepository.currentPath()
        return runCatching {
            java.io.File(root).listFiles { f -> f.isDirectory }
                ?.sortedBy { it.name }
                ?.map { it.absolutePath }
                .orEmpty()
        }.getOrDefault(emptyList())
    }

    /** 当前工作区根路径（git 命令的默认执行目录）。 */
    fun workspaceRoot(): String = workspaceRepository.currentPath()

    /**
     * 当前仓库根在容器视角的路径（`~/workspace` 或 `~/workspace/<相对路径>`）。
     * 供 FileAccessProvider 扫描仓库内的 release 构建产物目录。
     */
    fun repoContainerPath(): String {
        val workspace = workspaceRepository.currentPath().trimEnd('/')
        val repo = repoCwd().trimEnd('/')
        if (repo == workspace) return WorkspacePathMapper.CONTAINER_ROOT
        val relative = repo.removePrefix("$workspace/").trim('/')
        return if (relative.isEmpty()) {
            WorkspacePathMapper.CONTAINER_ROOT
        } else {
            "${WorkspacePathMapper.CONTAINER_ROOT}/$relative"
        }
    }

    /**
     * 当前仓库的项目键：工作区实例 + 仓库绝对路径，供本地持久化按项目区分。
     * 容器挂载路径 [repoContainerPath] 对所有工作区的根目录都是 `~/workspace`，跨工作区会撞键。
     */
    fun repoProjectKey(): String {
        val workspaceKey = workspaceRepository.activeWorkspace()?.ref?.stableKey
            ?: workspaceRepository.currentPath().trimEnd('/')
        return "$workspaceKey|${repoCwd().trimEnd('/')}"
    }

    /**
     * 执行一条 `git` **写**子命令，据退出码判成败：非零（真实失败）抛 [GitCommandFailureException]
     * 携带 git 输出文本，上层 [com.aicode.feature.git.presentation.GitViewModel.runAction] 据此如实显示
     * 「失败 + 原因」而非误报成功。代表场景：未配置署名提交、未授权推送、合并冲突。空退出码（超时/异常）
     * 同样按失败抛，避免静默成功。
     */
    private suspend fun gitChecked(
        vararg args: String
    ): String = gitCheckedWithTimeout(CommandEngine.DEFAULT_TIMEOUT_MS, *args)

    private suspend fun gitCheckedWithTimeout(
        timeoutMs: Long,
        vararg args: String
    ): String {
        // 用不限幅执行：diff 内容/文件内容可能远超 AI 工具链路的 4 万字符限幅，
        // 截断占位符会混入 diff 数据流被 UI 渲染成伪 diff 行。
        val result = engine.runCommandSyncUnbounded(buildGitCommand(args), repoCwd(), timeoutMs)
        if (result.outputTruncated) throw GitOutputTooLargeException()
        if (result.exitCode == 0) return result.output
        throw GitCommandFailureException(result.output.ifBlank { "git 退出码 ${result.exitCode}" })
    }

    /** 拼命令并跑（不判退出码），[git] 与 [gitChecked] 复用。 */
    private suspend fun gitRaw(args: Array<out String>): String {
        val result = engine.runCommandSyncUnbounded(buildGitCommand(args), repoCwd())
        if (result.outputTruncated) throw GitOutputTooLargeException()
        return result.output
    }

    /** 拼成交给 `/bin/sh -c` 的单条命令字符串，逐参数 [shellQuote] 转义。 */
    private fun buildGitCommand(args: Array<out String>): String = buildString {
        append("git -c core.quotepath=false")
        args.forEach { append(' '); append(shellQuote(it)) }
    }

    /** 当前工作区是否处于一个 git 工作树内。SSH 未连接等异常时返回 false 而非抛出，避免 UI 崩溃。 */
    suspend fun isRepo(): Boolean {
        return runCatching { git("rev-parse", "--is-inside-work-tree").trim() == "true" }
            .getOrElse { false }
    }

    /** 容器是否就绪可执行 git 命令；未就绪时返回引导文案（供 Git 页在刷新前提示用户去终端页初始化）。 */
    fun notReadyHint(): String? = engine.notReadyHint()

    /**
     * 在当前工作区初始化 git 仓库。
     *
     * 默认分支优先使用现代标准的 `main`（Git 2.28+ 支持 `git init -b main`），
     * 若环境 Git 版本较低不支持 `-b` 参数，降级为先 `git init` 再将未初始化的 HEAD 指向 `refs/heads/main`。
     */
    suspend fun initRepo(): String {
        return runCatching { gitChecked("init", "-b", "main") }
            .getOrElse {
                val out = gitChecked("init")
                runCatching { git("symbolic-ref", "HEAD", "refs/heads/main") }
                out
            }
    }

    /** 克隆远程仓库到当前工作区根目录（`git clone <url> .`）。据退出码判成败，失败抛 [GitCommandFailureException]。 */
    suspend fun cloneRepo(url: String): String =
        gitCheckedWithTimeout(600_000L, "clone", url.trim(), ".")

    /** 是否已配置至少一个远程仓库（`git remote` 输出非空）。拉取/推送前据此门控。 */
    suspend fun hasRemote(): Boolean = git("remote").trim().isNotEmpty()

    /** `git status` 聚合视图。 */
    suspend fun status(): GitStatus {
        // status / MERGE_HEAD / 暂存区与工作区 numstat 合并成一条 shell：避免为行数统计多起 PRoot 进程。
        // \u001e 作分隔标记，porcelain 输出不会出现该控制字符。
        val command = "git -c core.quotepath=false status --porcelain=v1 -b" +
            "; printf '\\036'" +
            "; if git -c core.quotepath=false rev-parse -q --verify MERGE_HEAD >/dev/null 2>&1; then printf '1'; fi" +
            "; printf '\\036'" +
            "; git -c core.quotepath=false diff --cached --numstat --no-renames" +
            "; printf '\\036'" +
            "; git -c core.quotepath=false diff --numstat --no-renames"
        val output = engine.runCommandSyncUnbounded(command, repoCwd()).output
        val sections = output.split('\u001e')
        val raw = sections.getOrElse(0) { "" }
        val mergeInProgress = sections.getOrNull(1)?.trim() == "1"
        val stagedStats = parseNumstat(sections.getOrNull(2).orEmpty())
        val unstagedStats = parseNumstat(sections.getOrNull(3).orEmpty())
        val lines = raw.split('\n').map { it.removeSuffix("\r") }

        var branch = "(unknown)"
        var upstream: String? = null
        var isDetached = false
        var ahead = 0
        var behind = 0
        val staged = mutableListOf<GitFileChange>()
        val unstaged = mutableListOf<GitFileChange>()
        val untracked = mutableListOf<String>()
        val conflicted = mutableListOf<GitFileChange>()

        for (line in lines) {
            if (line.isBlank()) continue
            if (line.startsWith("## ")) {
                val header = line.removePrefix("## ")
                isDetached = header.startsWith("HEAD (no branch)")
                val tracking = header.substringBefore(" [")
                if (isDetached) {
                    branch = "HEAD"
                } else {
                    branch = tracking.substringBefore("...").ifBlank { tracking }
                    upstream = tracking.substringAfter("...", "").ifBlank { null }
                }
                val bracket = header.substringAfter(" [", "")
                if (bracket.isNotBlank()) {
                    bracket.removeSuffix("]").split(",").forEach { tok ->
                        val t = tok.trim()
                        val n = t.filter { it.isDigit() }.toIntOrNull() ?: 0
                        if (t.startsWith("ahead")) ahead = n
                        else if (t.startsWith("behind")) behind = n
                    }
                }
                continue
            }
            if (line.length < 3) continue
            val x = line[0]
            val y = line[1]
            val rawPath = line.substring(3)
            // 重命名形如 "old -> new"，展示新路径。
            val path = unquoteGitPath(rawPath.substringAfter(" -> ").trim())

            if (x == '?' && y == '?') {
                untracked.add(path)
                continue
            }
            // 未合并冲突（Unmerged）：UU, AA, DD, AU, UD, UA, DU 等
            val isConflict = x == 'U' || y == 'U' || (x == 'A' && y == 'A') || (x == 'D' && y == 'D')
            if (isConflict) {
                val stat = unstagedStats[path] ?: stagedStats[path]
                conflicted.add(
                    GitFileChange(path, "$x$y", staged = false, additions = stat?.first, deletions = stat?.second)
                )
                continue
            }
            if (x != ' ' && x != '?') {
                val stat = stagedStats[path]
                staged.add(
                    GitFileChange(path, x.toString(), staged = true, additions = stat?.first, deletions = stat?.second)
                )
            }
            if (y != ' ' && y != '?') {
                val stat = unstagedStats[path]
                unstaged.add(
                    GitFileChange(path, y.toString(), staged = false, additions = stat?.first, deletions = stat?.second)
                )
            }
        }
        val isMerging = mergeInProgress || conflicted.isNotEmpty()
        return GitStatus(branch, ahead, behind, staged, unstaged, untracked, conflicted, isMerging, upstream, isDetached)
    }

    /** 本地 + 远程分支列表，当前分支高亮。 */
    suspend fun branches(): List<GitBranch> = loadAllRefs().branches

    /**
     * 仅拉本地分支的 refs-by-commit 映射（`for-each-ref refs/heads`，大仓库亚秒级），
     * 供首屏轻量快照的 graph 标注当前分支位置。远程分支与标签标注延迟到 BRANCHES tab 全量加载。
     */
    suspend fun localRefsOnly(): Map<String, List<GitGraphRef>> = withContext(Dispatchers.Default) {
        val raw = runCatching {
            git("for-each-ref", "--format=%(refname:short)\u001f%(objectname)\u001f%(HEAD)\u001f%(refname)", "refs/heads")
        }.getOrDefault("")
        if (raw.isBlank() || raw.startsWith("fatal:")) return@withContext emptyMap()
        val result = mutableMapOf<String, MutableList<GitGraphRef>>()
        for (line in raw.split('\n')) {
            val l = line.removeSuffix("\r").trim()
            if (l.isBlank()) continue
            val parts = l.split('\u001f')
            if (parts.size < 4) continue
            val isHead = parts[2].trim() == "*"
            result.getOrPut(parts[1]) { mutableListOf() }
                .add(GitGraphRef(parts[0], isBranch = true, isCurrent = isHead, isRemote = false))
        }
        result
    }

    /**
     * 当前历史中出现过的全部提交者，按最近提交顺序去重。
     * 只输出作者名，不读 diff，供提交者筛选弹层列出完整作者清单。
     */
    suspend fun authors(): List<String> {
        val raw = git("log", "--pretty=format:%an")
        if (raw.isBlank() || raw.startsWith("fatal:")) return emptyList()
        return raw.split('\n')
            .map { it.removeSuffix("\r") }
            .filter { it.isNotBlank() }
            .distinct()
    }

    /** 最近 [limit] 条提交。 */
    suspend fun log(limit: Int = 50): List<GitCommit> {
        val raw = git("log", "--pretty=format:%H%x1f%h%x1f%an%x1f%ar%x1f%s", "-n", limit.toString())
        return parseCommitLog(raw)
    }

    /** 解析 `%H%x1f%h%x1f%an%x1f%ar%x1f%s` 格式的 git log 输出。 */
    private fun parseCommitLog(raw: String): List<GitCommit> {
        if (raw.isBlank() || raw.startsWith("fatal:")) return emptyList()
        return raw.split('\n').mapNotNull { line ->
            val parts = line.removeSuffix("\r").split('\u001f')
            if (parts.size < 5) null
            else GitCommit(parts[0], parts[1], parts[2], parts[3], parts[4])
        }
    }

    /**
     * 拓扑图视图：提交（含父哈希）+ 引用（分支/标签）+ 泳道布局。
     *
     * `git log --pretty=format:...%P` 在常规字段后追加父哈希列表（空格分隔，多个即合并提交）；
     * `git for-each-ref` 一次拿全部分支/标签及其指向的提交哈希与是否 HEAD。提交与引用解析后，
     * 在 [Dispatchers.Default] 上跑纯 Kotlin 泳道分配算法（见 [GitGraphBuilder]），产出 [GitGraph]。
     * 失败（非仓库/无提交）返回 [GitGraph.EMPTY]，不抛——UI 据空图显示空态。
     *
     * 首批加载取 [GRAPH_PAGE_SIZE] 条；[hasMore] 按本批返回条数是否达到页大小判定，UI 滚到底据此
     * 触发 [graphAppend] 追加下一页。提交数不足页大小时 hasMore=false，UI 不再显示加载更多。
     *
     * [refs] 为外部传入的 refs-by-commit 映射（来自 [loadAllRefs]），避免 graph 内部重复拉全量 refs。
     * 为空时 graph 不标注任何 ref（首屏轻量快照场景：只拉本地分支，远程/标签标注延迟到 BRANCHES tab）。
     */
    suspend fun graph(
        limit: Int = GRAPH_PAGE_SIZE,
        refs: Map<String, List<GitGraphRef>> = emptyMap(),
        author: String? = null
    ): GitGraph =
        graphAppend(emptyList(), refs, limit, author)

    /**
     * 分页加载下一批提交并整体重算泳道布局。
     *
     * 从已加载数量处 `git log --skip=<existingCommits.size> -n <limit>` 取下一批提交，与 [existingCommits]
     * 合并为完整列表后整体调 [GitGraphBuilder] 重算布局——泳道分配依赖全局子父顺序，父提交可能跨批次
     * 指向已加载提交，单算新批次会让列号与旧布局冲突导致连线断裂，故必须整图重算。重算开销 O(已加载数)，
     * 移动端纯内存 Kotlin 计算毫秒级，可接受。
     *
     * 返回含全部已加载提交（旧+新）的完整 [GitGraph]，ViewModel 直接整体替换 state.graph；UI 的 LazyColumn
     * 因 `item(key=...)` 机制只增量重组新行不闪烁。[hasMore] = 新批次返回条数达到页大小（未到则历史末尾）。
     */
    suspend fun graphAppend(
        existingCommits: List<GraphCommit>,
        refs: Map<String, List<GitGraphRef>> = emptyMap(),
        limit: Int = GRAPH_PAGE_SIZE,
        author: String? = null
    ): GitGraph = withContext(Dispatchers.Default) {
        val skip = existingCommits.size
        val logArgs = buildList {
            add("log")
            add("--topo-order")
            add("--pretty=format:%H%x1f%h%x1f%an%x1f%ar%x1f%s%x1f%P%x1f%b")
            if (author != null) {
                // 锚定作者名开头 + 名字后的空格，避免 "Alice" 误匹配 "Bob Alice"；ERE 元字符需转义。
                add("-E")
                add("--author=^${escapeEre(author)} <")
            }
            add("--skip")
            add(skip.toString())
            add("-n")
            add(limit.toString())
        }
        val logRaw = runCatching { git(*logArgs.toTypedArray()) }
            .getOrDefault("")
        if (logRaw.isBlank() || logRaw.startsWith("fatal:")) {
            return@withContext if (existingCommits.isEmpty()) GitGraph.EMPTY
            else GitGraphBuilder.buildGraph(existingCommits, refs, hasMore = false)
        }

        val newCommits = GitGraphBuilder.parseGraphCommits(logRaw)
        if (newCommits.isEmpty() && existingCommits.isEmpty()) return@withContext GitGraph.EMPTY

        // 合并去重：新批次理论上不会与已加载重复（--skip 跳过已加载数量），但防御性按 hash 去重保顺序。
        val existingHashes = existingCommits.mapTo(HashSet()) { it.hash }
        val merged = existingCommits + newCommits.filter { it.hash !in existingHashes }
        GitGraphBuilder.buildGraph(merged, refs, hasMore = newCommits.size >= limit)
    }

    /**
     * 一次拉取全部分支/标签及其指向的提交哈希，解析为三份切面：[AllRefs.branches] 列表、[AllRefs.tags] 列表、
     * [AllRefs.refsByCommit] 映射。`branches()`、`listTags()`、graph 的 refs 标注共用此一次调用，
     * 消除原先三条独立 `for-each-ref`/`tag` 命令（大仓库各 8-20s）。
     *
     * `%(refname:short)` 短名、`%(objectname)` 指向的完整哈希、`%(HEAD)` 标记当前分支（输出 `*` 或空）。
     * 本地分支（refs/heads）isRemote=false，远程分支（refs/remotes）isRemote=true，标签（refs/tags）isBranch=false。
     * 标签按 refname 倒序（纯字符串比较，不读对象内容），避免 `--sort=-creatordate` 遍历所有 tag 对象的 8s 开销。
     */
    data class AllRefs(
        val branches: List<GitBranch>,
        val tags: List<GitTag>,
        val refsByCommit: Map<String, List<GitGraphRef>>
    )

    suspend fun loadAllRefs(): AllRefs = withContext(Dispatchers.Default) {
        val raw = runCatching {
            git(
                "for-each-ref",
                "--format=%(refname:short)\u001f%(objectname)\u001f%(HEAD)\u001f%(refname)\u001f%(upstream:short)\u001f%(upstream:track)",
                "refs/heads", "refs/remotes", "refs/tags"
            )
        }.getOrDefault("")
        if (raw.isBlank() || raw.startsWith("fatal:")) return@withContext AllRefs(emptyList(), emptyList(), emptyMap())
        val branches = mutableListOf<GitBranch>()
        val tags = mutableListOf<GitTag>()
        val refsByCommit = mutableMapOf<String, MutableList<GitGraphRef>>()
        for (line in raw.split('\n')) {
            val l = line.removeSuffix("\r").trim()
            if (l.isBlank()) continue
            val parts = l.split('\u001f')
            if (parts.size < 4) continue
            val name = parts[0]
            val hash = parts[1]
            val isHead = parts[2].trim() == "*"
            val refname = parts[3]
            val upstream = parts.getOrNull(4)?.ifBlank { null }
            val track = parts.getOrNull(5).orEmpty()
            val ahead = Regex("ahead (\\d+)").find(track)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val behind = Regex("behind (\\d+)").find(track)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val isRemote = refname.startsWith("refs/remotes")
            val isBranch = refname.startsWith("refs/heads") || isRemote
            refsByCommit.getOrPut(hash) { mutableListOf() }
                .add(GitGraphRef(name, isBranch, isHead && !isRemote, isRemote))
            if (isBranch) {
                branches.add(GitBranch(name, current = isHead && !isRemote, remote = isRemote, upstream = upstream, ahead = ahead, behind = behind))
            } else {
                // 标签：objectname 取短哈希（前 7 位）与原 listTags 行为一致。
                tags.add(GitTag(name, hash.take(7)))
            }
        }
        // for-each-ref 默认按 refname 排序（本地分支、远程分支、标签各自有序），标签再倒序与原行为对齐。
        tags.reverse()
        AllRefs(branches, tags, refsByCommit)
    }

    /**
     * 某次提交改动的文件清单。用 `diff-tree --root` 以兼容无父的根提交；`--no-renames` 让重命名
     * 退化为「删除旧 + 新增新」，状态码取首字符即可复用 [com.aicode.feature.git.domain.model.GitFileChange]。
     * 合并提交默认不输出 diff，加 `-m --first-parent` 取与第一父提交的差异（即本次合并带进来的改动）。
     * 返回空列表表示该提交无文件改动（如空提交）。
     */
    suspend fun commitFiles(hash: String): List<GitFileChange> {
        val (raw, numstatRaw) = coroutineScope {
            val statusDeferred = async {
                git("diff-tree", "--no-commit-id", "-r", "--root", "-m", "--first-parent", "--name-status", "--no-renames", hash)
            }
            val numstatDeferred = async {
                runCatching {
                    git("diff-tree", "--no-commit-id", "-r", "--root", "-m", "--first-parent", "--numstat", "--no-renames", hash)
                }.getOrDefault("")
            }
            statusDeferred.await() to numstatDeferred.await()
        }
        return withContext(Dispatchers.Default) {
            val stats = parseNumstat(numstatRaw)
            raw.lineSequence().mapNotNull { line ->
                val l = line.removeSuffix("\r").trim()
                val tab = l.indexOf('\t')
                if (l.isBlank() || tab < 0) null
                else {
                    val status = l.substring(0, tab).trim()
                    val path = unquoteGitPath(l.substring(tab + 1).trim())
                    val stat = stats[path]
                    GitFileChange(
                        path,
                        status,
                        staged = false,
                        additions = stat?.first,
                        deletions = stat?.second
                    )
                }
            }.toList()
        }
    }

    /** 解析 `diff-tree --numstat` 输出：路径 → (新增行数, 删除行数)。二进制文件的 `-` 解析为 null。 */
    private fun parseNumstat(raw: String): Map<String, Pair<Int?, Int?>> {
        val result = HashMap<String, Pair<Int?, Int?>>()
        for (line in raw.lineSequence()) {
            val l = line.removeSuffix("\r")
            val firstTab = l.indexOf('\t')
            if (firstTab < 0) continue
            val secondTab = l.indexOf('\t', firstTab + 1)
            if (secondTab < 0) continue
            val additions = l.substring(0, firstTab).trim().toIntOrNull()
            val deletions = l.substring(firstTab + 1, secondTab).trim().toIntOrNull()
            val path = unquoteGitPath(l.substring(secondTab + 1).trim())
            if (path.isNotEmpty()) result[path] = additions to deletions
        }
        return result
    }

    suspend fun stage(path: String) = gitChecked("add", "--", path)
    suspend fun unstage(path: String) = gitChecked("reset", "HEAD", "--", path)
    suspend fun stageAll() = gitChecked("add", "-A")
    suspend fun unstageAll() = gitChecked("reset")
    suspend fun commit(message: String, amend: Boolean = false) =
        if (amend) gitChecked("commit", "--amend", "-m", message)
        else gitChecked("commit", "-m", message)

    /**
     * 获取用于 AI 生成提交信息的差异文本。
     * 优先获取暂存区差异（`git diff --cached`）；如果暂存区为空，则获取工作区差异（`git diff`）。
     */
    suspend fun diffForCommitMessage(): String {
        val staged = gitRaw(arrayOf("diff", "--cached", "--no-color", "--no-ext-diff"))
        if (staged.isNotBlank() && !staged.startsWith("fatal:")) return staged
        val worktree = gitRaw(arrayOf("diff", "--no-color", "--no-ext-diff"))
        return if (!worktree.startsWith("fatal:")) worktree else ""
    }

    /**
     * 回退单个文件的未暂存改动：把工作区还原成暂存区内容（`git checkout -- <path>`），
     * 被删除的文件由此重新出现。用 `checkout` 而非 `restore`——后者需 git 2.23+，
     * 远程 SSH 模式下服务器 git 可能更老。
     */
    suspend fun revertWorktree(path: String): String = gitChecked("checkout", "--", path)

    /**
     * 回退单个文件的全部改动（已暂存 + 未暂存），还原到上次提交：先 `reset` 让索引回到 HEAD，
     * 再从索引还原工作区。文件在 HEAD 中不存在时（新增文件）reset 已让它退回未跟踪，
     * 此时跳过 checkout——否则 git 会以 `pathspec did not match` 失败。
     * 仓库尚无任何提交时无 HEAD 可比，只能 `rm --cached` 退回未跟踪。
     */
    suspend fun revertToHead(path: String): String {
        if (!hasHead()) return gitChecked("rm", "-q", "--cached", "--", path)
        gitChecked("reset", "-q", "HEAD", "--", path)
        return if (existsInHead(path)) gitChecked("checkout", "--", path) else ""
    }

    /**
     * 回退全部未暂存改动。pathspec `:/` 指仓库根，工作区是仓库子目录时也能覆盖全仓库改动
     * （`--  .` 只作用于当前目录）。已暂存的内容不受影响。
     */
    suspend fun revertAllWorktree(): String = gitChecked("checkout", "--", ":/")

    /**
     * 删除未跟踪的文件或目录（`git clean -f -d`）。`-d` 覆盖 status 折叠成一行的新目录；
     * 不带 `-x`，被 .gitignore 忽略的文件保持不动。这些文件从未进入版本库，删除后 git 无法恢复。
     */
    suspend fun deleteUntracked(path: String): String = gitChecked("clean", "-f", "-d", "--", path)

    /**
     * 某个未跟踪目录下的未跟踪文件清单。`git status` 默认把新目录折叠成 `dir/` 一行，
     * 里面的文件不单独列出；UI 展开该目录时按需调用此方法，避免 `-uall` 在大目录下一次列出上千条。
     */
    suspend fun untrackedFilesIn(dir: String): List<String> {
        val raw = git("ls-files", "--others", "--exclude-standard", "--", dir)
        if (raw.isBlank() || raw.startsWith("fatal:")) return emptyList()
        return raw.split('\n').mapNotNull { it.removeSuffix("\r").trim().ifBlank { null } }
            .map { unquoteGitPath(it) }
    }

    /** 仓库是否已有提交（HEAD 可解析）。空仓库里 `reset HEAD` / `ls-tree HEAD` 都会失败。 */
    private suspend fun hasHead(): Boolean =
        runCatching { git("rev-parse", "--verify", "HEAD").trim() }
            .getOrDefault("")
            .let { it.isNotBlank() && !it.startsWith("fatal") }

    /** 指定路径在 HEAD 提交中是否存在。 */
    private suspend fun existsInHead(path: String): Boolean =
        runCatching { git("ls-tree", "HEAD", "--", path).trim() }
            .getOrDefault("")
            .let { it.isNotBlank() && !it.startsWith("fatal") }

    /**
     * 拉取：当前分支没有上游时先补齐远端配置并尝试按同名远端分支自动绑定，再 `git pull`。
     * 显式 `--no-rebase --no-edit` 走合并（与桌面 git 客户端一致），避免 git 在分叉时因未配置
     * pull 策略直接报错、或尝试打开编辑器等待输入。
     * 凭据由容器 `credential.helper` 链自动注入——`store` 命中已有凭据秒过，未命中时自定义 helper
     * 经文件 IPC 触发 app 弹窗回填，git 自动续跑（见 [CredentialRequestBridge]）。
     * remote 不存在或真实失败由 [gitChecked] 据退出码抛 [GitCommandFailureException]，上层 toast。
     */
    suspend fun pull(): String {
        if (currentUpstream() == null) {
            var bound = repairUpstreamTracking()
            if (bound == null) {
                val remote = defaultRemote()
                    ?: throw GitCommandFailureException("no upstream branch: no remote configured")
                ensureFetchRefspec(remote)
                gitChecked("fetch", "--prune", remote)
                bound = repairUpstreamTracking(remote)
            }
            if (bound == null) {
                throw GitCommandFailureException("no same-name upstream branch for '${currentBranch().orEmpty()}'")
            }
        }
        return gitChecked("pull", "--no-rebase", "--no-edit")
    }

    /**
     * 推送：有上游则 `git push`；当前分支无上游时自动 `git push --set-upstream <remote> <branch>` 首推建关联，
     * 仿 Win/Mac git 客户端「首次推送自动建上游」体验，避免用户撞到 `fatal: has no upstream branch` 原始报错。
     * remote 优先 origin、其次首个已配置远端；分支取当前分支名。凭据仍由容器 credential.helper 链兜底注入。
     */
    suspend fun push(): String {
        if (currentUpstream() != null) return gitChecked("push")
        val remote = defaultRemote() ?: throw GitCommandFailureException("未配置远程仓库")
        val branch = currentBranch() ?: throw GitCommandFailureException("无法确定当前分支（处于 detached HEAD）")
        ensureFetchRefspec(remote)
        return gitChecked("push", "--set-upstream", remote, branch)
    }

    /**
     * 当前是否为 master 分支的首次推送（即当前分支为 master 且尚未建立 upstream 跟踪关系）。
     * 供 UI 弹窗询问用户是否重命名为现代通用的 main 分支。
     */
    suspend fun isFirstPushOfMaster(): Boolean {
        if (currentUpstream() != null) return false
        return currentBranch() == "master"
    }

    /** 将当前 master 分支重命名为 main 并执行首次推送。 */
    suspend fun renameMasterToMainAndPush(): String {
        renameBranch("master", "main")
        return push()
    }

    /** 本地标签列表，按创建时间倒序（最新在前）。 */
    suspend fun listTags(): List<GitTag> = loadAllRefs().tags

    /** 本地标签名列表（`git tag -l`）；失败返回空列表。 */
    suspend fun localTagNames(): List<String> {
        val raw = runCatching { git("tag", "-l") }.getOrDefault("")
        if (raw.isBlank() || raw.startsWith("fatal:")) return emptyList()
        return raw.lineSequence()
            .map { it.removeSuffix("\r").trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .toList()
    }

    /** 本地标签指向的提交哈希（注解标签解引用到提交）；本地不存在该标签时返回 null。 */
    suspend fun localTagCommitHash(name: String): String? {
        if (name.isBlank()) return null
        val raw = runCatching {
            git("rev-parse", "--verify", "--quiet", "refs/tags/$name^{commit}")
        }.getOrDefault("")
        val hash = raw.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: return null
        return hash.takeIf { COMMIT_HASH_REGEX.matches(it) }
    }

    /**
     * 创建新分支。name 为新分支名；startPoint 为基准分支名（null/空 → 从当前 HEAD）；
     * checkout=true 则创建并切换（`git checkout -b`），否则仅创建不切换（`git branch`）。
     * 起点不存在或分支名非法时由 [gitChecked] 据退出码抛 [GitCommandFailureException]，上层 toast。
     */
    suspend fun createBranch(name: String, startPoint: String?, checkout: Boolean): String {
        return if (checkout) {
            if (startPoint.isNullOrBlank()) gitChecked("checkout", "-b", name)
            else gitChecked("checkout", "-b", name, startPoint)
        } else {
            if (startPoint.isNullOrBlank()) gitChecked("branch", name)
            else gitChecked("branch", name, startPoint)
        }
    }

    /**
     * 安全删除本地分支（`git branch -d`）：仅删除已合并到上游的分支，未合并时 git 报错
     * 由 [gitChecked] 据退出码抛 [GitCommandFailureException]，上层 toast。当前分支不可删（git 自身拦截）。
     */
    suspend fun deleteBranch(name: String): String = gitChecked("branch", "-d", name)

    /**
     * 重命名本地分支（`git branch -m <old> <new>`）。当前分支也可重命名：传单参数 `git branch -m <new>`
     * 重命名当前分支；这里统一用双参数形式，由上层保证 oldName 非空。名字非法或已存在时由 [gitChecked]
     * 据退出码抛 [GitCommandFailureException]，上层 toast。
     */
    suspend fun renameBranch(oldName: String, newName: String): String =
        gitChecked("branch", "-m", oldName, newName)

    /**
     * 创建轻量标签（`git tag <name>`），指向当前 HEAD 或指定提交。
     */
    suspend fun createTag(name: String, commitHash: String? = null): String =
        if (commitHash.isNullOrBlank()) gitChecked("tag", name)
        else gitChecked("tag", name, commitHash)

    /**
     * 重置当前分支到指定提交。
     * [mode] 可以是 "soft" 或 "mixed"。
     */
    suspend fun resetToCommit(commitHash: String, mode: String = "mixed"): String =
        gitChecked("reset", "--$mode", commitHash)

    /**
     * 将忽略规则追加到工作区的 .gitignore 文件中。
     * 无论 .gitignore 是否已存在均可自动创建与追加；通过 engine 执行以同时兼容本地与远程模式。
     */
    suspend fun addToGitignore(pattern: String): String {
        val normalized = pattern.trim()
        if (normalized.isBlank()) return ""
        // 先检查 .gitignore 是否已有该规则
        val checkCmd = "grep -F -x -- ${shellQuote(normalized)} .gitignore"
        val checkResult = engine.runCommandSyncUnbounded(checkCmd, repoCwd())
        if (checkResult.exitCode == 0) return normalized // 已存在，无需重复追加

        // 不存在则通过 printf 安全追加（如果文件不存在则自动创建）
        val appendCmd = "printf '%s\\n' ${shellQuote(normalized)} >> .gitignore"
        val appendResult = engine.runCommandSyncUnbounded(appendCmd, repoCwd())
        if (appendResult.exitCode != 0) {
            throw GitCommandFailureException(appendResult.output.ifBlank { "写入 .gitignore 失败" })
        }
        return normalized
    }

    /**
     * 删除本地标签（`git tag -d <name>`）。不存在时由 [gitChecked] 据退出码抛 [GitCommandFailureException]，上层 toast。
     */
    suspend fun deleteTag(name: String): String = gitChecked("tag", "-d", name)

    /**
     * 删除远程分支（`git push <remote> --delete <branch>`）。ref 形如 `origin/feature`，拆出 remote 与分支名；
     * 无 remote 前缀时按 `origin` 兜底。会改远端，失败由 [gitChecked] 抛 [GitCommandFailureException]。
     */
    suspend fun deleteRemoteBranch(ref: String): String {
        val remote = ref.substringBefore('/', "origin")
        val branch = ref.substringAfter('/', ref)
        return gitChecked("push", remote, "--delete", branch)
    }

    /**
     * 切换到指定分支或标签。branch 可以是本地分支名、远程分支名或 tag 名。
     * 远程分支用 `git checkout -b <local> <remote>` 创建本地跟踪分支，去掉远程前缀（如 origin/）。
     */
    suspend fun checkout(branch: String, isRemote: Boolean): String {
        return if (isRemote) {
            val localName = branch.substringAfter('/', branch)
            gitChecked("checkout", "-b", localName, "--track", branch)
        } else {
            gitChecked("checkout", branch)
        }
    }

    /**
     * 合并指定分支到当前分支。
     * [branch] 为目标分支名。
     * [noFf] 为 true 时即使可快进也强制生成合并提交（`--no-ff`）。
     * 遇到冲突或脏工作区时由 [gitChecked] 抛 [GitCommandFailureException]。
     */
    suspend fun mergeBranch(branch: String, noFf: Boolean = false): String {
        return if (noFf) gitChecked("merge", "--no-ff", branch)
        else gitChecked("merge", branch)
    }

    /**
     * 中止当前进行中的合并（`git merge --abort`）。
     */
    suspend fun abortMerge(): String = gitChecked("merge", "--abort")

    /**
     * 列出所有储藏记录。
     */
    suspend fun stashList(): List<GitStash> = withContext(Dispatchers.Default) {
        val raw = runCatching { git("stash", "list", "--pretty=format:%gd%x1f%s%x1f%ar") }
            .getOrDefault("")
        if (raw.isBlank() || raw.startsWith("fatal:")) return@withContext emptyList()
        raw.split('\n').mapNotNull { line ->
            val l = line.removeSuffix("\r").trim()
            if (l.isBlank()) return@mapNotNull null
            val parts = l.split('\u001f')
            if (parts.size < 3) null
            else GitStash(index = parts[0], message = parts[1], date = parts[2])
        }
    }

    /**
     * 储藏工作区改动。
     * [message] 可选说明；[includeUntracked] 为 true 时包含未跟踪文件（`-u`）。
     */
    suspend fun stashSave(message: String? = null, includeUntracked: Boolean = false): String {
        val args = mutableListOf("stash", "push")
        if (includeUntracked) args.add("-u")
        if (!message.isNullOrBlank()) {
            args.add("-m")
            args.add(message.trim())
        }
        return gitChecked(*args.toTypedArray())
    }

    /**
     * 弹出指定储藏（应用并删除），默认为最近的一条 `stash@{0}`。
     */
    suspend fun stashPop(index: String = "stash@{0}"): String =
        gitChecked("stash", "pop", index)

    /**
     * 应用指定储藏（保留记录），默认为最近的一条 `stash@{0}`。
     */
    suspend fun stashApply(index: String = "stash@{0}"): String =
        gitChecked("stash", "apply", index)

    /**
     * 丢弃指定储藏，默认为 `stash@{0}`。
     */
    suspend fun stashDrop(index: String = "stash@{0}"): String =
        gitChecked("stash", "drop", index)

    /**
     * 清空所有储藏记录。
     */
    suspend fun stashClear(): String = gitChecked("stash", "clear")

    /**
     * 写入提交署名，**优先项目级**：当前工作区（~/workspace/.git/config）已有项目级署名时写 local，
     * 否则写 global（容器 `GIT_CONFIG_GLOBAL=/root/.aicode/.gitconfig`，持久挂载，跨 rootfs 升级不丢）作默认。
     * 这样 UI 与终端 `git config user.name` 读到的同一份——优先项目级、无则退全局，对齐 git 自身解析顺序。
     * 空值跳过对应项不动现有配置。由 UI 在用户保存身份时显式调用。
     */
    suspend fun setUserIdentity(name: String, email: String) {
        val scope = if (hasLocalConfig("user.name") || hasLocalConfig("user.email")) "--local" else "--global"
        if (name.isNotBlank()) gitChecked("config", scope, "user.name", name)
        if (email.isNotBlank()) gitChecked("config", scope, "user.email", email)
    }

    /** 当前工作区是否有项目级（`--local`）配置值。非 git 仓库或无值时返回 false。 */
    private suspend fun hasLocalConfig(key: String): Boolean =
        runCatching { git("config", "--local", "--get", key).trim() }.getOrDefault("").isNotBlank()

    /** 读取 git 当前实际生效的 user.name（按 git 解析顺序：local→global→system），UI 回显与提交按钮判空用。失败返回空串。 */
    suspend fun getUserName(): String =
        runCatching { git("config", "--get", "user.name").trim() }.getOrDefault("").removeSuffix("\r")

    /** 读取 git 当前实际生效的 user.email（local→global→system），UI 回显与编辑框初值。失败返回空串。 */
    suspend fun getUserEmail(): String =
        runCatching { git("config", "--get", "user.email").trim() }.getOrDefault("").removeSuffix("\r")

    /**
     * 写入仓库地址 remote.origin.url，**仅写项目级**：remote.origin.url 是单个仓库的远端地址，
     * 与 user.name/email 这种「身份默认值」不同——它绝不该写 global。一旦写进 global，后续 `git clone`
     * 任何新仓库时，git 会同时解析出全局与 clone 写入的 local 两个 origin.url，导致 fetch 走全局旧值、
     * push 出现多条指向不同仓库的条目（实测复现），clone 下来的仓库 fetch 到的是错误仓库。
     *
     * 故此处始终写 `--local`（当前工作区须是 git 仓库），非仓库时抛 [GitCommandFailureException] 提示用户，
     * 不再退到 global 兑底。同时顺手清掉全局可能残留的 remote.origin.url（历史版本误写下的），一次性消除污染。
     */
    suspend fun setRepoUrl(url: String) {
        if (url.isNotBlank()) {
            gitChecked("config", "--local", "remote.origin.url", url)
            // 只写 remote.origin.url 时 git 没有 fetch refspec：fetch 只写 FETCH_HEAD、状态永远
            // 「未设置上游」。补齐 refspec（等价于 git remote add 的那条）并按同名远端分支尝试绑定。
            runCatching { ensureFetchRefspec("origin") }
            runCatching { repairUpstreamTracking("origin") }
        } else {
            // 空值删除 local 的 remote.origin.url，git config --unset 对不存在的 key 返回非零但不影响其它配置
            runCatching { gitChecked("config", "--local", "--unset", "remote.origin.url") }
        }
        // 清除全局残留的 remote.origin.url（历史误写），避免污染后续 git clone 等命令。
        runCatching { git("config", "--global", "--unset", "remote.origin.url") }
    }

    /** 读取 git 当前实际生效的 remote.origin.url（local→global→system），UI 回显与编辑框初值。失败返回空串。 */
    suspend fun getRepoUrl(): String =
        runCatching { git("config", "--get", "remote.origin.url").trim() }.getOrDefault("").removeSuffix("\r")

    /** 上游仓库（fork 来源原仓库）地址，即 `remote.upstream.url`；未配置返回空串。 */
    suspend fun getUpstreamRepoUrl(): String =
        runCatching { git("config", "--local", "--get", "remote.$UPSTREAM_REMOTE.url").trim() }
            .getOrDefault("").removeSuffix("\r")

    /**
     * 写入或清除上游仓库地址（固定远端名 `upstream`，不影响你自己的 `origin` 仓库地址）。
     * 写入时确保 fetch refspec 存在；清空时移除 upstream 远端及其远程跟踪引用。
     */
    suspend fun setUpstreamRepoUrl(url: String) {
        val target = url.trim()
        if (target.isBlank()) {
            runCatching { gitChecked("remote", "remove", UPSTREAM_REMOTE) }
            runCatching { gitChecked("config", "--local", "--unset", UPSTREAM_REF_CONFIG) }
            return
        }
        if (UPSTREAM_REMOTE in remotes()) gitChecked("remote", "set-url", UPSTREAM_REMOTE, target)
        else gitChecked("remote", "add", UPSTREAM_REMOTE, target)
        runCatching { ensureFetchRefspec(UPSTREAM_REMOTE) }
    }

    /** 当前分支真实生效的上游短名（如 `origin/main`）；无上游或处于 detached HEAD 返回 null。 */
    suspend fun currentUpstream(): String? =
        parseUpstreamName(git("rev-parse", "--abbrev-ref", "--symbolic-full-name", "@{upstream}"))

    /** 当前分支名；detached HEAD 或读取失败返回 null。 */
    private suspend fun currentBranch(): String? {
        val raw = git("rev-parse", "--abbrev-ref", "HEAD")
        return raw.lineSequence().map { it.removeSuffix("\r").trim() }
            .firstOrNull { it.isNotEmpty() && !it.startsWith("fatal") && it != "HEAD" }
    }

    /** 当前分支名（供 data 层拼 GitHub compare 请求）；detached HEAD 或读取失败返回 null。 */
    suspend fun currentBranchName(): String? = currentBranch()

    /** 已配置的全部远端名（`git remote`）。 */
    suspend fun remotes(): List<String> {
        val raw = git("remote")
        if (raw.isBlank() || raw.startsWith("fatal:")) return emptyList()
        return raw.lineSequence().map { it.removeSuffix("\r").trim() }
            .filter { it.isNotEmpty() }.distinct().toList()
    }

    /** 默认远端：优先 origin，否则首个已配置远端；无远端返回 null。 */
    private suspend fun defaultRemote(): String? {
        val list = remotes()
        return list.firstOrNull { it == "origin" } ?: list.firstOrNull()
    }

    /** 远端分支短名列表（如 `origin/main`）；只列已配置远端的分支，跳过符号引用与已移除远端的残留引用。 */
    suspend fun remoteBranches(): List<String> {
        val configured = remotes()
        if (configured.isEmpty()) return emptyList()
        val raw = runCatching {
            git("for-each-ref", "--format=%(refname)\u001f%(symref)", "refs/remotes")
        }.getOrDefault("")
        if (raw.isBlank() || raw.startsWith("fatal:")) return emptyList()
        return raw.lineSequence().mapNotNull { line ->
            val parts = line.removeSuffix("\r").trim().split('\u001f')
            val refname = parts.getOrNull(0).orEmpty()
            val symref = parts.getOrNull(1).orEmpty()
            if (!refname.startsWith("refs/remotes/") || refname.endsWith("/HEAD") || symref.isNotEmpty()) {
                return@mapNotNull null
            }
            val short = refname.removePrefix("refs/remotes/")
            if (configured.none { short.startsWith("$it/") }) return@mapNotNull null
            short
        }.distinct().toList()
    }

    /** 远端缺少 fetch refspec 时补齐（等价于 `git remote add` 写入的那条），否则 fetch 只写 FETCH_HEAD。 */
    private suspend fun ensureFetchRefspec(remote: String) {
        val existing = runCatching { git("config", "--local", "--get-all", "remote.$remote.fetch") }
            .getOrDefault("").trim()
        if (existing.isNotEmpty()) return
        gitChecked("config", "--local", "remote.$remote.fetch", "+refs/heads/*:refs/remotes/$remote/*")
    }

    /**
     * 补齐远端 fetch refspec，并在当前分支无上游时按同名远端分支自动绑定。
     * 只看本地配置与已有 remote-tracking ref，不访问网络；整段合并为一条 shell 避免 Git 页每次
     * 刷新多起几个 PRoot 进程。返回修复后生效的上游短名（如 `origin/main`），无上游返回 null。
     */
    suspend fun repairUpstreamTracking(remote: String? = null): String? {
        val remoteArg = remote?.takeIf { it.isNotBlank() }
        val d = "$"
        val pickRemote = if (remoteArg != null) {
            "r=${shellQuote(remoteArg)}; git remote 2>/dev/null | grep -qx \"${d}r\" || exit 0"
        } else {
            "r=origin; git remote 2>/dev/null | grep -qx origin || r=${d}(git remote 2>/dev/null | head -n 1)"
        }
        val script = """
            $pickRemote
            [ -n "${d}r" ] || exit 0
            if [ -z "${d}(git config --local --get-all "remote.${d}r.fetch" 2>/dev/null)" ]; then
              git config --local "remote.${d}r.fetch" "+refs/heads/*:refs/remotes/${d}r/*" >/dev/null 2>&1 || exit 0
            fi
            if ! git rev-parse --abbrev-ref --symbolic-full-name '@{upstream}' >/dev/null 2>&1; then
              b=${d}(git rev-parse --abbrev-ref HEAD 2>/dev/null)
              if [ -n "${d}b" ] && [ "${d}b" != "HEAD" ] && git rev-parse --verify --quiet "refs/remotes/${d}r/${d}b" >/dev/null 2>&1; then
                git branch --set-upstream-to="${d}r/${d}b" "${d}b" >/dev/null 2>&1
              fi
            fi
            git rev-parse --abbrev-ref --symbolic-full-name '@{upstream}' 2>/dev/null
        """.trimIndent()
        val out = runCatching { engine.runCommandSyncUnbounded(script, repoCwd()).output }.getOrDefault("")
        return parseUpstreamName(out)
    }

    /** 解析 `git rev-parse --abbrev-ref --symbolic-full-name @{upstream}` 的输出为上游短名；无上游返回 null。 */
    private fun parseUpstreamName(raw: String): String? {
        val name = raw.lineSequence().map { it.removeSuffix("\r").trim() }
            .firstOrNull { it.isNotEmpty() && !it.startsWith("fatal") } ?: return null
        return name.takeIf { it != "HEAD" && !it.contains(' ') && !it.startsWith("usage:") }
    }

    /**
     * 上游仓库的可选分支（如 `upstream/main`）：用 `git ls-remote --heads upstream` 只取远端分支引用列表，
     * 不下载提交对象（比 fetch 快得多）。未配置 upstream 远端或执行失败返回空列表。
     */
    suspend fun upstreamBranches(): List<String> {
        if (UPSTREAM_REMOTE !in remotes()) return emptyList()
        val result = runCatching {
            engine.runCommandSyncUnbounded(
                buildGitCommand(arrayOf("ls-remote", "--heads", UPSTREAM_REMOTE)),
                repoCwd()
            )
        }.getOrNull() ?: return emptyList()
        if (result.exitCode != 0) return emptyList()
        return result.output.lineSequence().mapNotNull { line ->
            val ref = line.removeSuffix("\r").trim().substringAfter('\t', "")
            if (!ref.startsWith("refs/heads/")) return@mapNotNull null
            val branch = ref.removePrefix("refs/heads/")
            if (branch.isEmpty()) null else "$UPSTREAM_REMOTE/$branch"
        }.distinct().toList()
    }

    /**
     * 当前用于对比/合并的上游分支：优先用户选择并已保存的，否则默认 `upstream/main`。
     * 未配置上游仓库返回 null。
     */
    suspend fun upstreamRef(): String? {
        if (UPSTREAM_REMOTE !in remotes()) return null
        val configured = runCatching {
            git("config", "--local", "--get", UPSTREAM_REF_CONFIG).trim()
        }.getOrDefault("").removeSuffix("\r")
        if (configured.startsWith("$UPSTREAM_REMOTE/") && configured.length > "$UPSTREAM_REMOTE/".length) {
            return configured
        }
        return "$UPSTREAM_REMOTE/main"
    }

    /** 选择用于对比/合并的上游分支（如 `upstream/main`），记录到本地配置；不改分支跟踪关系。 */
    suspend fun setUpstreamRef(remoteBranch: String): String {
        if (!remoteBranch.startsWith("$UPSTREAM_REMOTE/") || remoteBranch.length <= "$UPSTREAM_REMOTE/".length) {
            throw GitCommandFailureException("remote branch is not available: $remoteBranch")
        }
        gitChecked("config", "--local", UPSTREAM_REF_CONFIG, remoteBranch)
        return remoteBranch
    }

    /**
     * 读取指定 ref（提交/分支/标签）下某文件的完整内容（`git show <ref>:<path>`）。
     * 用于提交文件 diff：取 `<hash>^:<path>`（改动前）与 `<hash>:<path>`（改动后）对比。
     * 文件在指定 ref 不存在时（如新增文件的首个提交）git 报错输出 `fatal:`，此处检测到即返回空串，
     * 上层据空串判定为「新增/删除」，整个文件按全增或全删呈现。
     */
    suspend fun showFileContent(ref: String, path: String): String {
        if (refBlobSize("$ref:$path") > MAX_DIFF_FILE_BYTES) throw GitOutputTooLargeException()
        val out = git("show", "$ref:$path")
        // git show 对不存在的路径输出 fatal 到 stderr，runCommandSync 合并了 stdout+stderr。
        // 检测到 fatal 前缀视为该版本无此文件，返回空串让 diff 按全增/全删处理。
        return if (out.startsWith("fatal:") || out.startsWith("error:")) "" else out
    }

    /** 指定 ref 下文件（`<ref>:<path>` / `:<path>`）的字节数；取不到（不存在/非法 ref）时返回 0。 */
    private suspend fun refBlobSize(spec: String): Long =
        runCatching { git("cat-file", "-s", spec).trim().toLong() }.getOrDefault(0L)

    /**
     * 读取工作区当前文件内容。用于工作区改动 diff：与 `HEAD:<path>` 对比看出未暂存的改动。
     * 文件不存在或读取失败返回空串。
     *
     * 本地模式工作区就在 app 私有目录，直接用 [java.io.File] 读最快；远程 SSH 模式下
     * [WorkspaceRepository.currentPath] 是远端绝对路径，本地 File 读不到（会静默变空串，
     * diff 显示成整文件删除），故退回在执行后端里 `cat` 取内容。
     */
    suspend fun worktreeFileContent(path: String): String {
        val local = withContext(Dispatchers.IO) {
            runCatching {
                java.io.File(repoCwd(), path)
                    .takeIf { it.isFile }
                    ?.also { if (it.length() > MAX_DIFF_FILE_BYTES) throw GitOutputTooLargeException() }
                    ?.readText()
            }.getOrElse { e ->
                if (e is GitOutputTooLargeException) throw e
                null
            }
        }
        if (local != null) return local
        val result = engine.runCommandSyncUnbounded(
            "cat -- ${shellQuote(path)}",
            repoCwd()
        )
        if (result.outputTruncated) throw GitOutputTooLargeException()
        return if (result.exitCode == 0) result.output else ""
    }

    /** 读取暂存区当前文件内容（index）。文件尚未暂存时返回空串。 */
    suspend fun indexFileContent(path: String): String {
        if (refBlobSize(":$path") > MAX_DIFF_FILE_BYTES) throw GitOutputTooLargeException()
        val out = git("show", ":$path")
        return if (out.startsWith("fatal:") || out.startsWith("error:")) "" else out
    }

    /** 转义 POSIX ERE 元字符，使作者名作为 `git log --author` 的匹配模式时只按字面含义参与匹配。 */
    private fun escapeEre(value: String): String = buildString(value.length) {
        for (ch in value) {
            if (ch in "\\.^$|?*+()[]{}") append('\\')
            append(ch)
        }
    }

    /**
     * 对单个 shell 参数做单引号转义。含「安全字符」之外的字符（空格、`|`、`$`、反引号、`*` 等）时
     * 整体包单引号，内嵌单引号用 `'\''` 关闭-转义-重开。格式串（带 `|`、`%(...)`）、含空格路径、
     * 提交消息均由此安全传递。注意 `|` 是 shell 管道符，**不可**列入安全集。
     */
    private fun shellQuote(arg: String): String {
        if (arg.isEmpty()) return "''"
        if (arg.all { it.isLetterOrDigit() || it in "_.@/:=+,%-" }) return arg
        return "'" + arg.replace("'", "'\\''") + "'"
    }
}

/**
 * porcelain v1 / ls-files / diff-tree 对含引号、反斜杠、空格或控制字符的路径会整体加引号并做
 * C 风格转义（如 `"a\"b.txt"`、`"a\tb.txt"`、八进制 `\NNN`），这里做反向解析还原真实路径。
 * 未加引号的普通路径原样返回。
 *
 * 八进制转义是**逐字节**的：一个汉字三个字节会转成三段 `\NNN`，逐段 `toChar()` 只能得到
 * 三个 Latin-1 字符（即乱码），故连续的 `\NNN` 先攒成字节序列再整体按 UTF-8 解码。
 */
internal fun unquoteGitPath(raw: String): String {
    if (!raw.startsWith("\"")) return raw
    val inner = raw.removeSurrounding("\"")
    val sb = StringBuilder(inner.length)
    var i = 0
    while (i < inner.length) {
        val c = inner[i]
        if (c != '\\' || i + 1 >= inner.length) {
            sb.append(c)
            i += 1
            continue
        }
        if (inner[i + 1] in '0'..'7') {
            val bytes = mutableListOf<Byte>()
            while (i + 1 < inner.length && inner[i] == '\\' && inner[i + 1] in '0'..'7') {
                val octal = inner.substring(i + 1, minOf(i + 4, inner.length)).takeWhile { it in '0'..'7' }
                if (octal.length != 3) break
                bytes.add(octal.toInt(8).toByte())
                i += 4
            }
            if (bytes.isEmpty()) {
                sb.append(c)
                i += 1
            } else {
                sb.append(String(bytes.toByteArray(), Charsets.UTF_8))
            }
            continue
        }
        val decoded = when (inner[i + 1]) {
            'a' -> '\u0007'
            'b' -> '\b'
            'f' -> '\u000C'
            'n' -> '\n'
            'r' -> '\r'
            't' -> '\t'
            'v' -> '\u000B'
            '"' -> '"'
            '\\' -> '\\'
            else -> null
        }
        if (decoded == null) {
            sb.append(c)
            i += 1
        } else {
            sb.append(decoded)
            i += 2
        }
    }
    return sb.toString()
}
