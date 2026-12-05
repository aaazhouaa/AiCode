package com.aicode.core.task

import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/** 后台任务的来源：AI 的 Bash 工具，或 terminal 拉起的后台/插件命令标签。 */
enum class BackgroundTaskKind {
    BASH,
    TERMINAL
}

/** 一条正在运行的后台任务。 */
data class BackgroundTaskInfo(
    val id: String,
    val title: String,
    val command: String,
    val kind: BackgroundTaskKind,
    val startedAtMillis: Long,
    val sourceSessionId: String? = null
)

/**
 * 进程内正在运行的后台任务注册表。
 *
 * 只由 App 侧任务入口写入，供自定义面板脚本通过 `AICODE_BACKGROUND_TASKS` 环境变量消费。
 * 放在进程内存里而不是落盘：面板刷新时实时取快照，任务结束即消失，不会留下过期条目；
 * App 进程重启后清空，容器内仍在跑的进程由面板脚本的 ps 扫描兜底。
 */
@Singleton
class BackgroundTaskRegistry @Inject constructor() {

    companion object {
        /** 环境变量最多携带的任务条数，避免超出 shell 环境变量长度。 */
        const val MAX_TASKS = 50

        /** 单条命令最多保留的字符数；命令可能很长，面板只需要识别任务。 */
        const val MAX_COMMAND_CHARS = 300

        private const val FALLBACK_TITLE_MAX_CHARS = 60

        private val SLEEP_TASK = Regex("""^\s*sleep\b""")
        private val RELEASE_BUILD =
            Regex("""(assemble|bundle)[\w:]*release""", RegexOption.IGNORE_CASE)
        private val DEBUG_BUILD =
            Regex("""(assemble|bundle)[\w:]*debug""", RegexOption.IGNORE_CASE)
        private val TEST_TASK = Regex(
            """\b(pytest|jest|vitest|unittest|playwright)\b|(gradlew|gradle)\b[^\n]*\btest\w*\b|\bgo\s+test\b""",
            RegexOption.IGNORE_CASE
        )
        private val AAB_BUILD = Regex("""\bbundle[\w:]*\b""", RegexOption.IGNORE_CASE)
        private val COMPILE_TASK = Regex(
            """\b(compile\w*|cargo\s+build|rustc|cmake|ninja|make)\b""",
            RegexOption.IGNORE_CASE
        )
        private val INSTALL_TASK = Regex(
            """\b(pip3?|npm|pnpm|yarn|poetry|conda|uv)\s+(install|add|ci)\b""",
            RegexOption.IGNORE_CASE
        )
        private val FRONTEND_BUILD = Regex(
            """\b(vite|webpack|esbuild)\b[^\n]*\bbuild\b|\b(npm|pnpm|yarn)\s+run\s+build\b""",
            RegexOption.IGNORE_CASE
        )
        private val APK_BUILD = Regex("""\bassemble\w*|\bgradlew?\b""", RegexOption.IGNORE_CASE)

        /**
         * 按命令行识别人类可读的任务名。顺序敏感：`sleep` 开头的等待命令要先于构建规则，
         * 否则 `sleep 60; du -sh /root/.gradle` 会被路径里的 gradle 误判成构建；
         * 其余先判断 Release/Debug 这类具体构建，再判断测试与通用构建，
         * 否则 `assembleDebug` 会被 Gradle 兜底规则吞成「构建」。
         */
        fun describe(command: String): String {
            val cmd = command.trim()
            return when {
                SLEEP_TASK.containsMatchIn(cmd) -> "sleep"
                RELEASE_BUILD.containsMatchIn(cmd) -> "构建 Release"
                DEBUG_BUILD.containsMatchIn(cmd) -> "构建 Debug"
                TEST_TASK.containsMatchIn(cmd) -> "运行测试"
                AAB_BUILD.containsMatchIn(cmd) -> "构建 AAB"
                COMPILE_TASK.containsMatchIn(cmd) -> "编译"
                INSTALL_TASK.containsMatchIn(cmd) -> "安装依赖"
                FRONTEND_BUILD.containsMatchIn(cmd) -> "前端构建"
                APK_BUILD.containsMatchIn(cmd) -> "构建 APK"
                else -> cmd.substringBefore('\n').trim().take(FALLBACK_TITLE_MAX_CHARS)
                    .ifBlank { "后台任务" }
            }
        }
    }

    private val tasks = ConcurrentHashMap<String, BackgroundTaskInfo>()

    fun register(task: BackgroundTaskInfo) {
        tasks[task.id] = task
    }

    fun unregister(id: String) {
        tasks.remove(id)
    }

    fun snapshot(): List<BackgroundTaskInfo> =
        tasks.values.sortedBy { it.startedAtMillis }.take(MAX_TASKS)

    /**
     * 生成注入面板脚本的 JSON 快照。`elapsedSec` 在调用时实时计算，
     * 面板每次刷新都会拿到最新时长；命令按 [MAX_COMMAND_CHARS] 截断。
     */
    fun toJson(nowMillis: Long = System.currentTimeMillis()): String =
        buildJsonArray {
            snapshot().forEach { task ->
                add(
                    buildJsonObject {
                        put("id", task.id)
                        put("title", task.title)
                        put("command", task.command.take(MAX_COMMAND_CHARS))
                        put("kind", task.kind.name.lowercase())
                        put("sourceSessionId", task.sourceSessionId.orEmpty())
                        put(
                            "elapsedSec",
                            ((nowMillis - task.startedAtMillis).coerceAtLeast(0L)) / 1000L
                        )
                    }
                )
            }
        }.toString()
}
