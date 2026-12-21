package com.aicode.feature.git.domain

import java.net.URI

/** GitHub 仓库标识。 */
data class GitHubRepoRef(
    val owner: String,
    val repo: String
) {
    val fullName: String get() = "$owner/$repo"
}

/** 解析 remote 地址的结果；不携带原始 URL，避免含 token 的地址进入 UI 或日志。 */
sealed interface GitHubRemoteParseResult {
    data class GitHub(val repo: GitHubRepoRef) : GitHubRemoteParseResult
    data object Empty : GitHubRemoteParseResult
    data object NotGitHub : GitHubRemoteParseResult
    data object Invalid : GitHubRemoteParseResult
}

/**
 * 把 `remote.origin.url` 解析为 GitHub 仓库。
 *
 * 支持 `https://github.com/owner/repo(.git)`（含 userinfo 形式）、`ssh://git@github.com/owner/repo.git`、
 * `git://github.com/owner/repo.git` 与 scp 风格 `git@github.com:owner/repo.git`。
 * 非 github.com 主机返回 [GitHubRemoteParseResult.NotGitHub]，格式不合法返回 [GitHubRemoteParseResult.Invalid]。
 */
fun parseGitHubRemoteUrl(raw: String): GitHubRemoteParseResult {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return GitHubRemoteParseResult.Empty
    if (!trimmed.contains("://")) {
        // scp 风格：[user@]host:path
        val colon = trimmed.indexOf(':')
        if (colon <= 0 || colon == trimmed.lastIndex) return GitHubRemoteParseResult.Invalid
        val host = trimmed.substring(0, colon).substringAfterLast('@').trim().lowercase()
        if (host != GITHUB_HOST) return GitHubRemoteParseResult.NotGitHub
        val repo = parseOwnerRepo(trimmed.substring(colon + 1))
        return if (repo != null) GitHubRemoteParseResult.GitHub(repo) else GitHubRemoteParseResult.Invalid
    }
    val uri = runCatching { URI(trimmed) }.getOrNull() ?: return GitHubRemoteParseResult.Invalid
    val host = uri.host?.lowercase() ?: return GitHubRemoteParseResult.Invalid
    if (host != GITHUB_HOST) return GitHubRemoteParseResult.NotGitHub
    val repo = parseOwnerRepo(uri.path.orEmpty())
    return if (repo != null) GitHubRemoteParseResult.GitHub(repo) else GitHubRemoteParseResult.Invalid
}

private const val GITHUB_HOST = "github.com"

private fun parseOwnerRepo(rawPath: String): GitHubRepoRef? {
    val trimmed = rawPath.trim().trim('/')
    if (trimmed.isEmpty()) return null
    val withoutGit = trimmed.removeSuffix(".git").trim('/')
    val parts = withoutGit.split('/')
    if (parts.size != 2) return null
    val owner = parts[0].trim()
    val repo = parts[1].trim()
    if (owner.isEmpty() || repo.isEmpty()) return null
    if (owner == "." || owner == ".." || repo == "." || repo == "..") return null
    return GitHubRepoRef(owner, repo)
}
