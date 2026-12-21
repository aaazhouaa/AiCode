package com.aicode.feature.git.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GitHubRemoteUrlTest {

    @Test
    fun parsesHttpsUrlWithGitSuffix() {
        assertEquals(
            GitHubRemoteParseResult.GitHub(GitHubRepoRef("owner", "repo")),
            parseGitHubRemoteUrl("https://github.com/owner/repo.git")
        )
    }

    @Test
    fun parsesHttpsUrlWithoutSuffixAndTrailingSlash() {
        assertEquals(
            GitHubRemoteParseResult.GitHub(GitHubRepoRef("owner", "repo")),
            parseGitHubRemoteUrl("https://github.com/owner/repo/")
        )
    }

    @Test
    fun parsesHttpsUrlWithUserInfo() {
        assertEquals(
            GitHubRemoteParseResult.GitHub(GitHubRepoRef("owner", "repo")),
            parseGitHubRemoteUrl("https://user:secret-token@github.com/owner/repo.git")
        )
    }

    @Test
    fun parsesScpStyleUrl() {
        assertEquals(
            GitHubRemoteParseResult.GitHub(GitHubRepoRef("owner", "repo")),
            parseGitHubRemoteUrl("git@github.com:owner/repo.git")
        )
    }

    @Test
    fun parsesSshAndGitSchemeUrls() {
        assertEquals(
            GitHubRemoteParseResult.GitHub(GitHubRepoRef("owner", "repo")),
            parseGitHubRemoteUrl("ssh://git@github.com/owner/repo.git")
        )
        assertEquals(
            GitHubRemoteParseResult.GitHub(GitHubRepoRef("owner", "repo")),
            parseGitHubRemoteUrl("git://github.com/owner/repo.git")
        )
    }

    @Test
    fun nonGitHubHostsAreUnsupported() {
        assertEquals(GitHubRemoteParseResult.NotGitHub, parseGitHubRemoteUrl("https://gitee.com/owner/repo.git"))
        assertEquals(GitHubRemoteParseResult.NotGitHub, parseGitHubRemoteUrl("git@gitlab.com:owner/repo.git"))
        assertEquals(
            GitHubRemoteParseResult.NotGitHub,
            parseGitHubRemoteUrl("https://v6.gh-proxy.org/https://github.com/owner/repo.git")
        )
    }

    @Test
    fun emptyUrlReturnsEmpty() {
        assertEquals(GitHubRemoteParseResult.Empty, parseGitHubRemoteUrl(""))
        assertEquals(GitHubRemoteParseResult.Empty, parseGitHubRemoteUrl("   "))
    }

    @Test
    fun malformedUrlsReturnInvalid() {
        assertEquals(GitHubRemoteParseResult.Invalid, parseGitHubRemoteUrl("https://github.com/owner"))
        assertEquals(GitHubRemoteParseResult.Invalid, parseGitHubRemoteUrl("https://github.com/owner/repo/extra"))
        assertEquals(GitHubRemoteParseResult.Invalid, parseGitHubRemoteUrl("not-a-url"))
        assertEquals(GitHubRemoteParseResult.Invalid, parseGitHubRemoteUrl("git@github.com:owner"))
    }

    @Test
    fun parseResultNeverContainsCredentials() {
        val result = parseGitHubRemoteUrl("https://user:secret-token@github.com/owner/repo.git")
        assertTrue(result is GitHubRemoteParseResult.GitHub)
        assertEquals("owner/repo", (result as GitHubRemoteParseResult.GitHub).repo.fullName)
    }
}
