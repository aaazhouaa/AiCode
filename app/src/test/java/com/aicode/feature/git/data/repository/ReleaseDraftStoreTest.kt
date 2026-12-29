package com.aicode.feature.git.data.repository

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReleaseDraftStoreTest {

    @Test
    fun draftStaysInMemoryUntilClearedOrNewStoreInstance() {
        val store = ReleaseDraftStore()
        assertNull(store.load())

        val draft = ReleaseDraft(
            projectKey = "workspace-a|/root/workspace/app",
            tag = "v1.0.0",
            title = "Title",
            body = "Notes",
            files = listOf(
                ReleaseDraftFile(
                    id = "build:~/workspace/app/build/outputs/apk/armsolo/release/app.apk",
                    name = "app.apk",
                    uploadName = "renamed.apk",
                    size = 123,
                    lastModified = 1700000000000L,
                    sourceDir = "app/build/outputs/apk/armsolo/release",
                    picked = false,
                    containerPath = "~/workspace/app/build/outputs/apk/armsolo/release/app.apk",
                    localFilePath = null,
                    selected = true
                )
            )
        )
        store.save(draft)
        assertEquals(draft, store.load())

        // 新实例模拟应用重启（进程结束）：草稿不再存在。
        assertNull(ReleaseDraftStore().load())

        store.clear()
        assertNull(store.load())
    }
}
