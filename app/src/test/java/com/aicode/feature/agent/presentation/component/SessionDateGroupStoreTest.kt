package com.aicode.feature.agent.presentation.component

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.aicode.core.workspace.model.WorkspaceRef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
class SessionDateGroupStoreTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("session_date_group_expansion", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun setExpanded_persistsPerWorkspaceAndRestoresOnRecreate() {
        val ref = WorkspaceRef("instance-a", "ws-1")
        val other = WorkspaceRef("instance-a", "ws-2")
        val store = SessionDateGroupStore(context)

        store.setExpanded(ref, "2026-12-27", true)
        store.setExpanded(ref, "2026-12-28", false)

        assertEquals(
            mapOf("2026-12-27" to true, "2026-12-28" to false),
            store.overrides.value[ref.stableKey]
        )
        assertNull(store.overrides.value[other.stableKey])

        val recreated = SessionDateGroupStore(context)
        assertEquals(store.overrides.value, recreated.overrides.value)
    }

    @Test
    fun isDateGroupExpanded_defaultsToLatestOnly() {
        assertTrue(isDateGroupExpanded(null, "2026-12-28", isLatest = true))
        assertFalse(isDateGroupExpanded(null, "2026-12-27", isLatest = false))

        val overrides = mapOf("2026-12-27" to true, "2026-12-28" to false)
        assertTrue(isDateGroupExpanded(overrides, "2026-12-27", isLatest = false))
        assertFalse(isDateGroupExpanded(overrides, "2026-12-28", isLatest = true))
        assertFalse(isDateGroupExpanded(overrides, "2026-12-26", isLatest = false))
    }
}
