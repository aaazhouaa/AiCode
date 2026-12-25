package com.aicode.feature.git.domain.model

/**
 * Git 领域模型。所有字段均由 [com.aicode.feature.git.domain.GitRepository] 解析
 * `git status --porcelain` / `git log` / `git for-each-ref` 的输出得到，纯数据、无 Android 依赖。
 */

/** 单个文件的改动：路径 + git status 的 XY 两字符状态码 + 是否已暂存（由 X 列决定）。 */
data class GitFileChange(
    val path: String,
    /** 形如 "M"/"A"/"D"/"R"/"??"，来自 porcelain 输出。 */
    val statusCode: String,
    val staged: Boolean,
    /** 新增行数；null 表示未知或不适用（二进制文件、非提交详情的状态列表）。 */
    val additions: Int? = null,
    /** 删除行数；null 同 [additions]。 */
    val deletions: Int? = null
)

data class GitCommit(
    val hash: String,
    val shortHash: String,
    val author: String,
    val date: String,
    val message: String
)

data class GitBranch(
    val name: String,
    val current: Boolean,
    val remote: Boolean,
    val upstream: String? = null,
    val ahead: Int = 0,
    val behind: Int = 0
)

data class GitTag(
    val name: String,
    val shortHash: String
)

data class GitStash(
    val index: String,
    val message: String,
    val date: String
)

/** `git status` 的聚合视图：分支跟踪信息 + 分组后的文件改动。 */
data class GitStatus(
    val branch: String,
    val ahead: Int,
    val behind: Int,
    val staged: List<GitFileChange>,
    val unstaged: List<GitFileChange>,
    val untracked: List<String>,
    val conflicted: List<GitFileChange> = emptyList(),
    val isMerging: Boolean = false,
    val upstream: String? = null,
    val isDetached: Boolean = false
) {
    val hasChanges: Boolean
        get() = staged.isNotEmpty() || unstaged.isNotEmpty() || untracked.isNotEmpty() || conflicted.isNotEmpty()
}

/**
 * origin 远端分支相对上游仓库（fork 来源原仓库）分支的领先/落后提交数。
 * 用于分支页「远程」分组在 origin 后展示。
 */
data class GitRemoteDivergence(
    val ahead: Int,
    val behind: Int
)

enum class GitTab { STATUS, BRANCHES, LOG }
