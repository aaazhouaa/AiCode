package com.aicode.feature.git.data.repository

import com.aicode.core.net.GitHubApi
import com.aicode.feature.git.domain.GitCommandFailureException
import com.aicode.feature.git.domain.GitHubRemoteParseResult
import com.aicode.feature.git.domain.GitHubRepoRef
import com.aicode.feature.git.domain.GitRepository
import com.aicode.feature.git.domain.model.GitRemoteDivergence
import com.aicode.feature.git.domain.parseGitHubRemoteUrl
import com.google.gson.JsonParser
import java.io.IOException
import java.net.URLEncoder
import javax.inject.Inject
import javax.inject.Singleton

/** 无法发起上游对比（当前分支 detached，或仓库地址不是 github.com）。 */
class GitHubCompareUnavailableException(message: String) : IOException(message)

/**
 * 通过 GitHub compare API 获取「自己的仓库（origin）」相对上游仓库（upstream）的领先/落后提交数。
 *
 * 只发一个 `GET /repos/{upstream}/{repo}/compare/{basehead}` 请求（取响应的 `ahead_by` / `behind_by`），
 * 不下载 git 对象、不修改本地仓库；分支不存在或无权限由 [GitHubApi] 抛对应异常。
 */
@Singleton
class GitHubCompareRepository @Inject constructor(
    private val gitRepository: GitRepository,
    private val api: GitHubApi
) {
    /** 上游仓库未配置时抛 [GitCommandFailureException]，由上层映射成引导文案。 */
    suspend fun compareWithUpstream(): GitRemoteDivergence {
        val upstreamUrl = gitRepository.getUpstreamRepoUrl().trim()
        if (upstreamUrl.isEmpty()) throw GitCommandFailureException(UPSTREAM_NOT_CONFIGURED)
        val originRepo = parseRepo(gitRepository.getRepoUrl())
        val upstreamRepo = parseRepo(upstreamUrl)
        val branch = gitRepository.currentBranchName()
            ?: throw GitHubCompareUnavailableException("detached HEAD")
        val upstreamBranch = gitRepository.upstreamRef()?.substringAfter('/', "")?.takeIf { it.isNotBlank() }
            ?: branch
        val base = encode("${upstreamRepo.owner}:$upstreamBranch")
        val head = encode("${originRepo.owner}:$branch")
        val url = "$API_BASE/repos/${upstreamRepo.owner}/${upstreamRepo.repo}/compare/$base...$head"
        val body = api.getJsonDetailed(url)
        val obj = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
            ?: throw IOException("invalid compare response")
        val ahead = obj.get("ahead_by")?.asInt ?: 0
        val behind = obj.get("behind_by")?.asInt ?: 0
        return GitRemoteDivergence(ahead, behind)
    }

    private fun parseRepo(url: String): GitHubRepoRef = when (val parsed = parseGitHubRemoteUrl(url)) {
        is GitHubRemoteParseResult.GitHub -> parsed.repo
        else -> throw GitHubCompareUnavailableException("unsupported remote: $url")
    }

    private fun encode(value: String): String =
        URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    companion object {
        const val UPSTREAM_NOT_CONFIGURED = "upstream repository not configured"
        private const val API_BASE = "https://api.github.com"
    }
}
