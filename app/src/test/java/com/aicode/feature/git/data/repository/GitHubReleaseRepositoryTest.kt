package com.aicode.feature.git.data.repository

import android.content.Context
import com.aicode.core.net.GitHubApi
import com.aicode.core.net.GitHubApiException
import com.aicode.core.net.GitHubTokenLookup
import com.aicode.core.workspace.FileAccessProvider
import com.aicode.core.workspace.FileEntry
import com.aicode.feature.git.domain.GitHubRepoRef
import com.aicode.feature.git.domain.GitRepository
import com.aicode.feature.git.domain.model.ReleasePublishSource
import com.aicode.feature.git.domain.model.ReleasePublishStage
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GitHubReleaseRepositoryTest {

    private val repo = GitHubRepoRef("owner", "repo")

    private fun dir(name: String) = FileEntry(name, isDirectory = true, size = 0, lastModified = 0)

    private fun file(name: String, size: Long, lastModified: Long = 0) =
        FileEntry(name, isDirectory = false, size = size, lastModified = lastModified)

    private fun mockGit(): GitRepository = mockk<GitRepository>().apply {
        coEvery { localTagCommitHash(any()) } returns null
    }

    private fun createRepository(
        git: GitRepository = mockGit(),
        fileAccess: FileAccessProvider = mockk(),
        api: GitHubApi = mockk(),
        tokenLookup: GitHubTokenLookup = mockk()
    ) = GitHubReleaseRepository(git, fileAccess, api, tokenLookup, mockk<Context>())

    @Test
    fun listReleaseBuildFiles_listsAllInstallersUnderOutputDirs() = runTest {
        val tree = mapOf(
            "~/workspace" to listOf(
                dir("app"), dir("android"), dir("docs-site"), dir("desktop"), dir(".git"), dir("build")
            ),
            "~/workspace/app" to listOf(dir("build"), dir("src")),
            "~/workspace/app/build" to listOf(dir("outputs"), dir("intermediates")),
            "~/workspace/app/build/intermediates" to listOf(dir("outputs")),
            "~/workspace/app/build/intermediates/outputs" to listOf(file("ignored.apk", 1)),
            "~/workspace/app/build/outputs" to listOf(dir("apk"), dir("bundle")),
            "~/workspace/app/build/outputs/apk" to listOf(dir("armsolo")),
            "~/workspace/app/build/outputs/apk/armsolo" to listOf(dir("release"), dir("debug")),
            "~/workspace/app/build/outputs/apk/armsolo/release" to listOf(
                file("output-metadata.json", 45),
                file("app-armsolo-release.apk", 123, lastModified = 1700000000000L),
                dir("baselineProfiles")
            ),
            "~/workspace/app/build/outputs/apk/armsolo/debug" to listOf(
                file("app-armsolo-debug.apk", 100)
            ),
            "~/workspace/app/build/outputs/bundle" to listOf(dir("armsoloRelease")),
            "~/workspace/app/build/outputs/bundle/armsoloRelease" to listOf(
                file("app-armsolo-release.aab", 456)
            ),
            "~/workspace/desktop" to listOf(dir("build")),
            "~/workspace/desktop/build" to listOf(dir("outputs")),
            "~/workspace/desktop/build/outputs" to listOf(dir("win"), dir("mac"), dir("linux")),
            "~/workspace/desktop/build/outputs/win" to listOf(
                file("Setup.exe", 10), file("app.msi", 11)
            ),
            "~/workspace/desktop/build/outputs/mac" to listOf(
                file("App.dmg", 12), file("App.pkg", 13)
            ),
            "~/workspace/desktop/build/outputs/linux" to listOf(
                file("App.AppImage", 16), file("app.deb", 14), file("app.rpm", 15)
            )
        )
        val fileAccess = mockk<FileAccessProvider>()
        every { fileAccess.listFiles(any()) } answers {
            val path = firstArg<String>()
            tree[path] ?: throw FileNotFoundException(path)
        }
        val files = createRepository(fileAccess = fileAccess).listReleaseBuildFiles("~/workspace")

        assertEquals(
            listOf(
                "app/build/outputs/apk/armsolo/debug" to "app-armsolo-debug.apk",
                "app/build/outputs/apk/armsolo/release" to "app-armsolo-release.apk",
                "app/build/outputs/bundle/armsoloRelease" to "app-armsolo-release.aab",
                "desktop/build/outputs/linux" to "App.AppImage",
                "desktop/build/outputs/linux" to "app.deb",
                "desktop/build/outputs/linux" to "app.rpm",
                "desktop/build/outputs/mac" to "App.dmg",
                "desktop/build/outputs/mac" to "App.pkg",
                "desktop/build/outputs/win" to "Setup.exe",
                "desktop/build/outputs/win" to "app.msi"
            ),
            files.map { it.sourceDir to it.name }
        )
        assertEquals(
            "~/workspace/app/build/outputs/apk/armsolo/release/app-armsolo-release.apk",
            files.first { it.name == "app-armsolo-release.apk" }.containerPath
        )
        assertEquals(123L, files.first { it.name == "app-armsolo-release.apk" }.size)
        assertEquals(1700000000000L, files.first { it.name == "app-armsolo-release.apk" }.lastModified)
    }

    @Test
    fun listReleaseBuildFiles_scansNestedAppModule() = runTest {
        val tree = mapOf(
            "~/workspace" to listOf(dir("android"), dir("docs")),
            "~/workspace/android" to listOf(dir("app"), dir("gradle")),
            "~/workspace/android/app" to listOf(dir("build"), dir("src")),
            "~/workspace/android/app/build" to listOf(dir("outputs")),
            "~/workspace/android/app/build/outputs" to listOf(dir("apk")),
            "~/workspace/android/app/build/outputs/apk" to listOf(dir("release"), dir("debug")),
            "~/workspace/android/app/build/outputs/apk/release" to listOf(
                file("nxnative-release.apk", 99, lastModified = 1700000000000L),
                file("output-metadata.json", 45)
            ),
            "~/workspace/android/app/build/outputs/apk/debug" to listOf(
                file("nxnative-debug.apk", 50)
            )
        )
        val fileAccess = mockk<FileAccessProvider>()
        every { fileAccess.listFiles(any()) } answers {
            val path = firstArg<String>()
            tree[path] ?: throw FileNotFoundException(path)
        }
        val files = createRepository(fileAccess = fileAccess).listReleaseBuildFiles("~/workspace")

        assertEquals(
            listOf(
                "android/app/build/outputs/apk/debug" to "nxnative-debug.apk",
                "android/app/build/outputs/apk/release" to "nxnative-release.apk"
            ),
            files.map { it.sourceDir to it.name }
        )
        assertEquals(
            "~/workspace/android/app/build/outputs/apk/release/nxnative-release.apk",
            files.first { it.name == "nxnative-release.apk" }.containerPath
        )
        assertEquals(1700000000000L, files.first { it.name == "nxnative-release.apk" }.lastModified)
    }

    @Test
    fun listReleaseBuildFiles_ignoresOutputBeyondTenLevels() = runTest {
        val tree = mutableMapOf<String, List<FileEntry>>()
        var dir = "~/workspace"
        for (level in 1..10) {
            val child = "$dir/d$level"
            tree[dir] = listOf(dir("d$level"))
            dir = child
        }
        tree[dir] = listOf(dir("outputs"))
        tree["$dir/outputs"] = listOf(file("too-deep.apk", 1))
        val fileAccess = mockk<FileAccessProvider>()
        every { fileAccess.listFiles(any()) } answers {
            val path = firstArg<String>()
            tree[path] ?: throw FileNotFoundException(path)
        }

        val files = createRepository(fileAccess = fileAccess).listReleaseBuildFiles("~/workspace")

        assertTrue(files.isEmpty())
    }

    @Test
    fun listReleaseBuildFiles_missingDirectoriesAreSkipped() = runTest {
        val fileAccess = mockk<FileAccessProvider>()
        every { fileAccess.listFiles(any()) } throws FileNotFoundException("missing")
        every { fileAccess.isDirectory(any()) } returns false
        val files = createRepository(fileAccess = fileAccess).listReleaseBuildFiles("~/workspace")
        assertTrue(files.isEmpty())
    }

    @Test
    fun resolveCurrentRepo_parsesGitHubRemoteAndSelectsEffectiveRepo() = runTest {
        val git = mockk<GitRepository>()
        coEvery { git.discoverRepos() } returns listOf("/root/workspace")
        every { git.currentRepoPath } returns null
        every { git.setRepoPath("/root/workspace") } just Runs
        coEvery { git.getRepoUrl() } returns "git@github.com:owner/repo.git"

        val resolution = createRepository(git = git).resolveCurrentRepo()

        assertEquals(ReleaseRepoResolution.Ready(repo), resolution)
        verify(exactly = 1) { git.setRepoPath("/root/workspace") }
    }

    @Test
    fun resolveCurrentRepo_reportsUnsupportedAndMissingRemote() = runTest {
        val git = mockk<GitRepository>()
        coEvery { git.discoverRepos() } returns listOf("/root/workspace")
        every { git.currentRepoPath } returns "/root/workspace"
        every { git.setRepoPath(any()) } just Runs
        coEvery { git.getRepoUrl() } returns "https://gitee.com/owner/repo.git"
        assertEquals(ReleaseRepoResolution.UnsupportedRemote, createRepository(git = git).resolveCurrentRepo())

        coEvery { git.getRepoUrl() } returns ""
        assertEquals(ReleaseRepoResolution.NoRemote, createRepository(git = git).resolveCurrentRepo())

        coEvery { git.discoverRepos() } returns emptyList()
        assertEquals(ReleaseRepoResolution.NoGitRepo, createRepository(git = git).resolveCurrentRepo())
    }

    @Test
    fun loadTags_parsesNamesAndRequestsPerPage100() = runTest {
        val api = mockk<GitHubApi>()
        coEvery { api.getJsonDetailed("https://api.github.com/repos/owner/repo/tags?per_page=100") } returns
            """[{"name":"v1.0.0"},{"name":"v1.1.0"},{"other":1}]"""
        val repository = createRepository(api = api)

        assertEquals(listOf("v1.0.0", "v1.1.0"), repository.loadTags(repo))
    }

    @Test
    fun publish_localTagMissingOnRemote_createsRemoteTagBeforeRelease() = runTest {
        val api = mockk<GitHubApi>()
        val tokenLookup = mockk<GitHubTokenLookup>()
        coEvery { tokenLookup.tokenFor("github.com") } returns "token"
        coEvery {
            api.getJsonDetailed("https://api.github.com/repos/owner/repo/releases/tags/v1.2.0")
        } throws GitHubApiException(404, "Not Found")
        coEvery {
            api.getJsonDetailed("https://api.github.com/repos/owner/repo/git/ref/tags/v1.2.0")
        } throws GitHubApiException(404, "Not Found")
        val refBody = slot<String>()
        coEvery {
            api.postJson("https://api.github.com/repos/owner/repo/git/refs", capture(refBody))
        } returns """{"ref":"refs/tags/v1.2.0"}"""
        val releaseBody = slot<String>()
        coEvery {
            api.postJson("https://api.github.com/repos/owner/repo/releases", capture(releaseBody))
        } returns """{"id":42,"html_url":"https://github.com/owner/repo/releases/tag/v1.2.0"}"""
        coEvery { api.postFile(any(), any(), any(), any()) } returns "{}"
        val sha = "0123456789abcdef0123456789abcdef01234567"
        val git = mockk<GitRepository>()
        coEvery { git.localTagCommitHash("v1.2.0") } returns sha
        val temp = Files.createTempFile("release", ".apk").toFile().apply { writeBytes(ByteArray(8)) }
        val repository = createRepository(git = git, api = api, tokenLookup = tokenLookup)
        val stages = mutableListOf<ReleasePublishStage>()

        repository.publish(
            repo = repo,
            tag = "v1.2.0",
            title = "",
            body = "",
            sources = listOf(ReleasePublishSource.Picked(temp, "new.apk")),
            onReleaseReady = { _, _ -> },
            onStage = { stages += it }
        )

        assertTrue(refBody.captured.contains("\"ref\":\"refs/tags/v1.2.0\""))
        assertTrue(refBody.captured.contains("\"sha\":\"$sha\""))
        assertTrue(releaseBody.captured.contains("\"tag_name\":\"v1.2.0\""))
        assertTrue(stages.any { it == ReleasePublishStage.CreatingTag("v1.2.0") })
        temp.delete()
    }

    @Test
    fun publish_localTagAlreadyOnRemote_doesNotCreateRemoteTag() = runTest {
        val api = mockk<GitHubApi>()
        val tokenLookup = mockk<GitHubTokenLookup>()
        coEvery { tokenLookup.tokenFor("github.com") } returns "token"
        coEvery {
            api.getJsonDetailed("https://api.github.com/repos/owner/repo/releases/tags/v1.2.0")
        } throws GitHubApiException(404, "Not Found")
        coEvery {
            api.getJsonDetailed("https://api.github.com/repos/owner/repo/git/ref/tags/v1.2.0")
        } returns """{"ref":"refs/tags/v1.2.0"}"""
        coEvery {
            api.postJson("https://api.github.com/repos/owner/repo/releases", any())
        } returns """{"id":42,"html_url":"https://github.com/owner/repo/releases/tag/v1.2.0"}"""
        coEvery { api.postFile(any(), any(), any(), any()) } returns "{}"
        val git = mockk<GitRepository>()
        coEvery { git.localTagCommitHash("v1.2.0") } returns "0123456789abcdef0123456789abcdef01234567"
        val temp = Files.createTempFile("release", ".apk").toFile().apply { writeBytes(ByteArray(8)) }
        val repository = createRepository(git = git, api = api, tokenLookup = tokenLookup)

        repository.publish(
            repo = repo,
            tag = "v1.2.0",
            title = "",
            body = "",
            sources = listOf(ReleasePublishSource.Picked(temp, "new.apk")),
            onReleaseReady = { _, _ -> },
            onStage = {}
        )

        coVerify(exactly = 0) {
            api.postJson("https://api.github.com/repos/owner/repo/git/refs", any())
        }
        temp.delete()
    }

    @Test
    fun publish_newTagWithoutLocalTag_skipsRemoteTagCheck() = runTest {
        val api = mockk<GitHubApi>()
        val tokenLookup = mockk<GitHubTokenLookup>()
        coEvery { tokenLookup.tokenFor("github.com") } returns "token"
        coEvery {
            api.getJsonDetailed("https://api.github.com/repos/owner/repo/releases/tags/v9.9.9")
        } throws GitHubApiException(404, "Not Found")
        coEvery {
            api.postJson("https://api.github.com/repos/owner/repo/releases", any())
        } returns """{"id":42,"html_url":"https://github.com/owner/repo/releases/tag/v9.9.9"}"""
        coEvery { api.postFile(any(), any(), any(), any()) } returns "{}"
        val temp = Files.createTempFile("release", ".apk").toFile().apply { writeBytes(ByteArray(8)) }
        val repository = createRepository(api = api, tokenLookup = tokenLookup)

        repository.publish(
            repo = repo,
            tag = "v9.9.9",
            title = "",
            body = "",
            sources = listOf(ReleasePublishSource.Picked(temp, "new.apk")),
            onReleaseReady = { _, _ -> },
            onStage = {}
        )

        coVerify(exactly = 0) {
            api.getJsonDetailed("https://api.github.com/repos/owner/repo/git/ref/tags/v9.9.9")
        }
        coVerify(exactly = 0) {
            api.postJson("https://api.github.com/repos/owner/repo/git/refs", any())
        }
        temp.delete()
    }

    @Test
    fun publish_withoutExistingRelease_createsReleaseAndUploads() = runTest {
        val api = mockk<GitHubApi>()
        val tokenLookup = mockk<GitHubTokenLookup>()
        coEvery { tokenLookup.tokenFor("github.com") } returns "token"
        coEvery {
            api.getJsonDetailed("https://api.github.com/repos/owner/repo/releases/tags/v1.0.0")
        } throws GitHubApiException(404, "Not Found")
        val postBody = slot<String>()
        coEvery {
            api.postJson("https://api.github.com/repos/owner/repo/releases", capture(postBody))
        } returns """{"id":42,"html_url":"https://github.com/owner/repo/releases/tag/v1.0.0"}"""
        val uploadUrl = slot<String>()
        coEvery {
            api.postFile(capture(uploadUrl), any(), "application/vnd.android.package-archive", any())
        } returns """{"id":100}"""
        val fileAccess = mockk<FileAccessProvider>()
        val temp = Files.createTempFile("release", ".apk").toFile().apply { writeBytes(ByteArray(1024)) }
        val containerPath = "~/workspace/app/build/outputs/apk/armsolo/release/app-armsolo-release.apk"
        every { fileAccess.copyToLocal(containerPath) } returns temp
        val repository = createRepository(fileAccess = fileAccess, api = api, tokenLookup = tokenLookup)
        val stages = mutableListOf<ReleasePublishStage>()
        var readyId = -1L
        var readyUrl = ""

        val result = repository.publish(
            repo = repo,
            tag = "v1.0.0",
            title = "",
            body = "release notes",
            sources = listOf(ReleasePublishSource.BuildOutput(containerPath, "app-armsolo-release.apk")),
            onReleaseReady = { id, url ->
                readyId = id
                readyUrl = url
            },
            onStage = { stages += it }
        )

        assertEquals(42L, result.releaseId)
        assertEquals("https://github.com/owner/repo/releases/tag/v1.0.0", result.htmlUrl)
        assertEquals(1, result.uploadedCount)
        assertEquals(42L, readyId)
        assertEquals(result.htmlUrl, readyUrl)
        assertTrue(postBody.captured.contains("\"tag_name\":\"v1.0.0\""))
        assertTrue(postBody.captured.contains("\"name\":\"v1.0.0\""))
        assertTrue(postBody.captured.contains("\"body\":\"release notes\""))
        assertEquals(
            "https://uploads.github.com/repos/owner/repo/releases/42/assets?name=app-armsolo-release.apk",
            uploadUrl.captured
        )
        assertTrue(stages.any { it is ReleasePublishStage.PreparingFiles })
        assertTrue(stages.any { it is ReleasePublishStage.CheckingRelease })
        assertTrue(stages.any { it is ReleasePublishStage.Uploading })
        coVerify(exactly = 0) { api.patchJson(any(), any()) }
        coVerify(exactly = 0) { api.delete(any()) }
        temp.delete()
    }

    @Test
    fun publish_withExistingRelease_updatesMetadataDeletesAssetsAndUploads() = runTest {
        val api = mockk<GitHubApi>()
        val tokenLookup = mockk<GitHubTokenLookup>()
        coEvery { tokenLookup.tokenFor("github.com") } returns "token"
        coEvery {
            api.getJsonDetailed("https://api.github.com/repos/owner/repo/releases/tags/v1.0.0")
        } returns """{"id":7,"html_url":"https://github.com/owner/repo/releases/tag/v1.0.0"}"""
        val patchBody = slot<String>()
        coEvery {
            api.patchJson("https://api.github.com/repos/owner/repo/releases/7", capture(patchBody))
        } returns "{}"
        coEvery {
            api.getJsonDetailed("https://api.github.com/repos/owner/repo/releases/7/assets?per_page=100&page=1")
        } returns """[{"id":11,"name":"old.apk"},{"id":12,"name":"old.aab"}]"""
        coEvery { api.delete(any()) } returns ""
        val uploadUrl = slot<String>()
        coEvery { api.postFile(capture(uploadUrl), any(), any(), any()) } returns "{}"
        val temp = Files.createTempFile("release", ".apk").toFile().apply { writeBytes(ByteArray(16)) }
        val repository = createRepository(api = api, tokenLookup = tokenLookup)

        val result = repository.publish(
            repo = repo,
            tag = "v1.0.0",
            title = "Release title",
            body = "Release body",
            sources = listOf(ReleasePublishSource.Picked(temp, "new.apk")),
            onReleaseReady = { _, _ -> },
            onStage = {}
        )

        assertEquals(7L, result.releaseId)
        assertTrue(patchBody.captured.contains("\"name\":\"Release title\""))
        assertTrue(patchBody.captured.contains("\"body\":\"Release body\""))
        coVerify(exactly = 1) { api.delete("https://api.github.com/repos/owner/repo/releases/assets/11") }
        coVerify(exactly = 1) { api.delete("https://api.github.com/repos/owner/repo/releases/assets/12") }
        coVerify(exactly = 0) { api.postJson(any(), any()) }
        assertEquals(
            "https://uploads.github.com/repos/owner/repo/releases/7/assets?name=new.apk",
            uploadUrl.captured
        )
        temp.delete()
    }

    @Test
    fun publish_withExistingRelease_keepsMetadataWhenBlank() = runTest {
        val api = mockk<GitHubApi>()
        val tokenLookup = mockk<GitHubTokenLookup>()
        coEvery { tokenLookup.tokenFor("github.com") } returns "token"
        coEvery {
            api.getJsonDetailed("https://api.github.com/repos/owner/repo/releases/tags/v1.0.0")
        } returns """{"id":7,"html_url":"https://github.com/owner/repo/releases/tag/v1.0.0"}"""
        coEvery {
            api.getJsonDetailed("https://api.github.com/repos/owner/repo/releases/7/assets?per_page=100&page=1")
        } returns "[]"
        coEvery { api.postFile(any(), any(), any(), any()) } returns "{}"
        val temp = Files.createTempFile("release", ".apk").toFile().apply { writeBytes(ByteArray(8)) }
        val repository = createRepository(api = api, tokenLookup = tokenLookup)

        repository.publish(
            repo = repo,
            tag = "v1.0.0",
            title = "  ",
            body = "",
            sources = listOf(ReleasePublishSource.Picked(temp, "new.apk")),
            onReleaseReady = { _, _ -> },
            onStage = {}
        )

        coVerify(exactly = 0) { api.patchJson(any(), any()) }
        coVerify(exactly = 0) { api.delete(any()) }
        temp.delete()
    }

    @Test
    fun publish_withExistingRelease_deletesAllAssetPages() = runTest {
        val api = mockk<GitHubApi>()
        val tokenLookup = mockk<GitHubTokenLookup>()
        coEvery { tokenLookup.tokenFor("github.com") } returns "token"
        coEvery {
            api.getJsonDetailed("https://api.github.com/repos/owner/repo/releases/tags/v1.0.0")
        } returns """{"id":7,"html_url":"https://github.com/owner/repo/releases/tag/v1.0.0"}"""
        val page1 = (1..100).joinToString(",", "[", "]") { """{"id":$it,"name":"a$it"}""" }
        val page2 = """[{"id":101,"name":"a101"}]"""
        coEvery {
            api.getJsonDetailed("https://api.github.com/repos/owner/repo/releases/7/assets?per_page=100&page=1")
        } returns page1
        coEvery {
            api.getJsonDetailed("https://api.github.com/repos/owner/repo/releases/7/assets?per_page=100&page=2")
        } returns page2
        coEvery { api.delete(any()) } returns ""
        coEvery { api.postFile(any(), any(), any(), any()) } returns "{}"
        val temp = Files.createTempFile("release", ".apk").toFile().apply { writeBytes(ByteArray(8)) }
        val repository = createRepository(api = api, tokenLookup = tokenLookup)

        repository.publish(
            repo = repo,
            tag = "v1.0.0",
            title = "",
            body = "",
            sources = listOf(ReleasePublishSource.Picked(temp, "new.apk")),
            onReleaseReady = { _, _ -> },
            onStage = {}
        )

        coVerify(exactly = 101) { api.delete(any()) }
        coVerify(exactly = 1) { api.delete("https://api.github.com/repos/owner/repo/releases/assets/101") }
        temp.delete()
    }

    @Test
    fun deleteBuildFile_deletesRealFileAndFailsWhenFileRemains() = runTest {
        val fileAccess = mockk<FileAccessProvider>(relaxed = true)
        val repository = createRepository(fileAccess = fileAccess)
        val path = "~/workspace/app/build/outputs/apk/armsolo/release/app.apk"
        every { fileAccess.exists(path) } returns false

        repository.deleteBuildFile(path)

        verify(exactly = 1) { fileAccess.delete(path) }

        val stuck = "~/workspace/app/build/outputs/apk/armsolo/release/stuck.apk"
        every { fileAccess.exists(stuck) } returns true
        val error = runCatching { repository.deleteBuildFile(stuck) }.exceptionOrNull()
        assertTrue(error is IOException)
    }

    @Test
    fun publish_withoutToken_throwsAndDoesNotCallApi() = runTest {
        val api = mockk<GitHubApi>()
        val tokenLookup = mockk<GitHubTokenLookup>()
        coEvery { tokenLookup.tokenFor("github.com") } returns null
        val temp = Files.createTempFile("release", ".apk").toFile().apply { writeBytes(ByteArray(8)) }
        val repository = createRepository(api = api, tokenLookup = tokenLookup)

        val error = runCatching {
            repository.publish(
                repo = repo,
                tag = "v1.0.0",
                title = "",
                body = "",
                sources = listOf(ReleasePublishSource.Picked(temp, "new.apk")),
                onReleaseReady = { _, _ -> },
                onStage = {}
            )
        }.exceptionOrNull()

        assertTrue(error is NoGitHubTokenException)
        coVerify(exactly = 0) { api.postJson(any(), any()) }
        temp.delete()
    }
}
