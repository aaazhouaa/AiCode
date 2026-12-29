package com.aicode.feature.git.data.repository

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 发布页 Tag 历史按项目持久化，各项目互不影响。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
class ReleaseTagHistoryRepositoryTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun `tag is persisted per project`() = runTest {
        val repo = ReleaseTagHistoryRepository(context)
        val projectA = "workspace-a|/root/workspace/app"
        val projectB = "workspace-b|/root/workspace/app"

        assertNull(repo.load(projectA))

        repo.save(projectA, "v1.2.0")
        repo.save(projectB, "v2.0.0")
        assertEquals("v1.2.0", repo.load(projectA))
        assertEquals("v2.0.0", repo.load(projectB))

        repo.save(projectA, "v1.3.0")
        assertEquals("v1.3.0", repo.load(projectA))
        assertEquals("v2.0.0", repo.load(projectB))

        // 空白 Tag 不覆盖已保存的记录。
        repo.save(projectA, "  ")
        assertEquals("v1.3.0", repo.load(projectA))
    }
}
