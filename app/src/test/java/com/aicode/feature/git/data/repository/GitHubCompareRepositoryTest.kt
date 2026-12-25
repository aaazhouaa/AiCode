package com.aicode.feature.git.data.repository

import com.aicode.core.net.GitHubApi
import com.aicode.core.net.GitHubApiException
import com.aicode.feature.git.domain.GitCommandFailureException
import com.aicode.feature.git.domain.GitRepository
import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [GitHubCompareRepository]：用 GitHub compare 接口的 ahead_by / behind_by 计算
 * 自己仓库相对上游仓库的领先/落后，不发起 git fetch。
 */
class GitHubCompareRepositoryTest {

    private fun createRepository(
        api: GitHubApi,
        repoUrl: String = "https://github.com/me/AiCode.git",
        upstreamUrl: String = "https://github.com/orig/AiCode.git",
        branch: String? = "main",
        upstreamRef: String? = null
    ): GitHubCompareRepository {
        val git = mockk<GitRepository>()
        coEvery { git.getUpstreamRepoUrl() } returns upstreamUrl
        coEvery { git.getRepoUrl() } returns repoUrl
        coEvery { git.currentBranchName() } returns branch
        coEvery { git.upstreamRef() } returns upstreamRef
        return GitHubCompareRepository(git, api)
    }

    @Test
    fun compareWithUpstream_requestsCompareAcrossForksAndParsesCounts() = runTest {
        val api = mockk<GitHubApi>()
        val url = slot<String>()
        coEvery { api.getJsonDetailed(capture(url)) } returns
            """{"status":"diverged","ahead_by":4,"behind_by":7}"""

        val result = createRepository(api).compareWithUpstream()

        assertEquals(
            "https://api.github.com/repos/orig/AiCode/compare/orig%3Amain...me%3Amain",
            url.captured
        )
        assertEquals(4, result.ahead)
        assertEquals(7, result.behind)
    }

    @Test
    fun compareWithUpstream_usesSelectedUpstreamBranch() = runTest {
        val api = mockk<GitHubApi>()
        val url = slot<String>()
        coEvery { api.getJsonDetailed(capture(url)) } returns """{"ahead_by":0,"behind_by":2}"""

        val result = createRepository(api, upstreamRef = "upstream/dev").compareWithUpstream()

        assertTrue(url.captured.contains("orig%3Adev...me%3Amain"))
        assertEquals(0, result.ahead)
        assertEquals(2, result.behind)
    }

    @Test
    fun compareWithUpstream_withoutUpstreamUrl_throwsGuidingError() = runTest {
        val api = mockk<GitHubApi>()
        val e = runCatching {
            createRepository(api, upstreamUrl = "").compareWithUpstream()
        }.exceptionOrNull()
        assertTrue(e is GitCommandFailureException)
        assertEquals("upstream repository not configured", (e as GitCommandFailureException).output)
    }

    @Test
    fun compareWithUpstream_nonGitHubRemote_throwsUnavailable() = runTest {
        val api = mockk<GitHubApi>()
        val e = runCatching {
            createRepository(api, upstreamUrl = "https://gitlab.com/orig/AiCode.git").compareWithUpstream()
        }.exceptionOrNull()
        assertTrue(e is GitHubCompareUnavailableException)
    }

    @Test
    fun compareWithUpstream_propagatesGitHubApiError() = runTest {
        val api = mockk<GitHubApi>()
        coEvery { api.getJsonDetailed(any()) } throws GitHubApiException(404, "Not Found")

        val e = runCatching { createRepository(api).compareWithUpstream() }.exceptionOrNull()
        assertTrue(e is GitHubApiException)
        assertEquals(404, (e as GitHubApiException).statusCode)
    }
}
