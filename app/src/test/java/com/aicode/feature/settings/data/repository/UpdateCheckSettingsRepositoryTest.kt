package com.aicode.feature.settings.data.repository

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
class UpdateCheckSettingsRepositoryTest {
    private val appContext: Context = ApplicationProvider.getApplicationContext()

    private fun repositoryFor(packageName: String): UpdateCheckSettingsRepository {
        val context = object : ContextWrapper(appContext) {
            override fun getPackageName(): String = packageName
        }
        return UpdateCheckSettingsRepository(context)
    }

    @Test
    fun autoCheckEnabled_defaultsToTrueOnlyForOfficialRelease() {
        assertTrue(repositoryFor("app.aicode").autoCheckEnabled)
        assertFalse(repositoryFor("app.aicode.beta").autoCheckEnabled)
        assertFalse(repositoryFor("app.aicode.debug").autoCheckEnabled)
    }

    @Test
    fun autoCheckEnabled_explicitFalsePersistsInOfficialRelease() {
        repositoryFor("app.aicode").autoCheckEnabled = false
        assertFalse(repositoryFor("app.aicode").autoCheckEnabled)
    }

    @Test
    fun autoCheckEnabled_explicitTruePersistsInBeta() {
        repositoryFor("app.aicode.beta").autoCheckEnabled = true
        assertTrue(repositoryFor("app.aicode.beta").autoCheckEnabled)
    }
}
