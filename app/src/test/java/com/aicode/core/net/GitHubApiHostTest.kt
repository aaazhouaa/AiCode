package com.aicode.core.net

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class GitHubApiHostTest {

    private val api = GitHubApi(object : GitHubTokenLookup {
        override suspend fun tokenFor(host: String): String? = null
    })

    @Test
    fun postJson_rejectsNonApiHost() = runTest {
        val error = runCatching { api.postJson("https://evil.example.com/repos", "{}") }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
    }

    @Test
    fun postJson_rejectsPlainHttp() = runTest {
        val error = runCatching { api.postJson("http://api.github.com/repos", "{}") }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
    }

    @Test
    fun getJsonDetailed_rejectsNonApiHost() = runTest {
        val error = runCatching { api.getJsonDetailed("https://uploads.github.com/x") }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
    }

    @Test
    fun postFile_rejectsNonUploadsHost() = runTest {
        val file = File.createTempFile("release", ".apk").apply { deleteOnExit() }
        val error = runCatching {
            api.postFile("https://api.github.com/repos/o/r/releases/1/assets", file, "application/octet-stream")
        }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
    }
}
