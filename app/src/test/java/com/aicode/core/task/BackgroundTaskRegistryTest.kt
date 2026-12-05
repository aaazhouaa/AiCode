package com.aicode.core.task

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BackgroundTaskRegistryTest {

    @Test
    fun testDescribeGradleBuilds() {
        assertEquals("构建 Release", BackgroundTaskRegistry.describe("./gradlew :app:assembleArmsoloRelease"))
        assertEquals("构建 Release", BackgroundTaskRegistry.describe("bundleRelease"))
        assertEquals("构建 Debug", BackgroundTaskRegistry.describe("./gradlew :app:assembleDebug"))
        assertEquals("构建 Debug", BackgroundTaskRegistry.describe("bundleArmsoloDebug"))
    }

    @Test
    fun testDescribeCommonTasks() {
        assertEquals("运行测试", BackgroundTaskRegistry.describe("./gradlew :app:testArmsoloDebugUnitTest"))
        assertEquals("运行测试", BackgroundTaskRegistry.describe("pytest -q"))
        assertEquals("编译", BackgroundTaskRegistry.describe("cmake --build build"))
        assertEquals("安装依赖", BackgroundTaskRegistry.describe("npm install"))
        assertEquals("前端构建", BackgroundTaskRegistry.describe("npm run build"))
    }

    @Test
    fun testDescribeSleepBeforeBuildKeywords() {
        assertEquals(
            "sleep",
            BackgroundTaskRegistry.describe(
                "sleep 240; du -sh /root/.gradle; ls /root/workspace/app/build 2>/dev/null | head -n 5; echo done"
            )
        )
        assertEquals("sleep", BackgroundTaskRegistry.describe("sleep 90"))
        assertEquals("构建 Release", BackgroundTaskRegistry.describe("./gradlew :app:assembleArmsoloRelease"))
    }

    @Test
    fun testSleepWithRealBuildShowsBuild() {
        // sleep 后面真跟构建：应显示构建，而不是 sleep
        assertEquals("构建 Release", BackgroundTaskRegistry.describe("sleep 60 && ./gradlew assembleRelease"))
        assertEquals("构建 Debug", BackgroundTaskRegistry.describe("sleep 30; gradlew assembleDebug"))
    }

    @Test
    fun testGradleOnlyAtCommandPosition() {
        // 路径里的 .gradle 不是 Gradle 调用，回退到兜底
        assertEquals("du -sh /root/.gradle", BackgroundTaskRegistry.describe("du -sh /root/.gradle"))
        // 裸写的 assembleRelease 仍按宽松关键词识别为构建
        assertEquals("构建 Release", BackgroundTaskRegistry.describe("assembleRelease"))
    }

    @Test
    fun testDescribeFallback() {
        assertEquals("ls -la", BackgroundTaskRegistry.describe("ls -la"))
        assertEquals("后台任务", BackgroundTaskRegistry.describe("   "))
    }

    @Test
    fun testRegisterUnregisterAndSnapshotOrder() {
        val registry = BackgroundTaskRegistry()
        registry.register(task("bash-1", "构建 Release", 2_000L))
        registry.register(task("term-2", "运行测试", 1_000L))

        assertEquals(listOf("term-2", "bash-1"), registry.snapshot().map { it.id })

        registry.unregister("term-2")
        assertEquals(listOf("bash-1"), registry.snapshot().map { it.id })
    }

    @Test
    fun testToJsonFieldsAndElapsed() {
        val registry = BackgroundTaskRegistry()
        registry.register(
            BackgroundTaskInfo(
                id = "bash-7",
                title = "构建 Debug",
                command = "./gradlew assembleDebug",
                kind = BackgroundTaskKind.BASH,
                startedAtMillis = 1_000L,
                sourceSessionId = "sess-1"
            )
        )

        val json = Json.parseToJsonElement(registry.toJson(nowMillis = 6_000L)).jsonArray
        assertEquals(1, json.size)
        val item = json[0].jsonObject
        assertEquals("bash-7", item["id"]!!.jsonPrimitive.content)
        assertEquals("构建 Debug", item["title"]!!.jsonPrimitive.content)
        assertEquals("./gradlew assembleDebug", item["command"]!!.jsonPrimitive.content)
        assertEquals("bash", item["kind"]!!.jsonPrimitive.content)
        assertEquals("sess-1", item["sourceSessionId"]!!.jsonPrimitive.content)
        assertEquals(5L, item["elapsedSec"]!!.jsonPrimitive.content.toLong())
    }

    @Test
    fun testToJsonTruncatesCommandAndTaskCount() {
        val registry = BackgroundTaskRegistry()
        repeat(BackgroundTaskRegistry.MAX_TASKS + 5) { index ->
            registry.register(
                BackgroundTaskInfo(
                    id = "bash-$index",
                    title = "任务 $index",
                    command = "x".repeat(BackgroundTaskRegistry.MAX_COMMAND_CHARS + 50),
                    kind = BackgroundTaskKind.BASH,
                    startedAtMillis = index.toLong()
                )
            )
        }

        val json = Json.parseToJsonElement(registry.toJson()).jsonArray
        assertEquals(BackgroundTaskRegistry.MAX_TASKS, json.size)
        assertTrue(
            json.all {
                it.jsonObject["command"]!!.jsonPrimitive.content.length ==
                    BackgroundTaskRegistry.MAX_COMMAND_CHARS
            }
        )
    }

    private fun task(id: String, title: String, startedAtMillis: Long) = BackgroundTaskInfo(
        id = id,
        title = title,
        command = "cmd",
        kind = BackgroundTaskKind.TERMINAL,
        startedAtMillis = startedAtMillis
    )
}
