package com.aicode.core.net

import com.aicode.core.util.FileLogger
import com.google.gson.JsonParser
import java.io.File
import java.io.IOException
import java.net.URI
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** GitHub 访问令牌来源；由 credentials 实现并绑定（取该主机的 git 凭据 token）。 */
interface GitHubTokenLookup {
    suspend fun tokenFor(host: String): String?
}

/** GitHub API 已限流；[resetAtEpochSeconds] 是额度恢复的 Unix 秒。 */
class GitHubRateLimitException(val resetAtEpochSeconds: Long) :
    IOException("GitHub API rate limited until $resetAtEpochSeconds")

/** GitHub API 返回非 2xx 时的结构化错误；[message] 优先取响应 JSON 的 message 字段。 */
class GitHubApiException(
    val statusCode: Int,
    message: String
) : IOException(message)

/** 只有 403/429 且剩余额度为 0 才算限流；普通 403（无权限等）不算。 */
fun isGitHubRateLimited(statusCode: Int, remainingHeader: String?): Boolean =
    (statusCode == 403 || statusCode == 429) && remainingHeader?.trim() == "0"

/**
 * 宿主内置的 GitHub REST API 统一入口：固定请求头、可选 token、限流感知。
 * 只访问 `api.github.com` 与 `uploads.github.com`——token 仅在 HTTPS 直连这两个主机时附带，
 * 永不经镜像或流向其他主机；镜像改写（[applyGitHubMirror]）也不覆盖这两个主机。
 */
@Singleton
class GitHubApi @Inject constructor(
    private val tokenLookup: GitHubTokenLookup
) {
    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .proxyAuthenticator(AppProxy.okHttpAuthenticator)
            .build()
    }

    /** 资产上传专用：大文件写入不设总超时，且连接失败不自动重试以免重复上传。 */
    private val uploadClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(0, TimeUnit.MILLISECONDS)
            .proxyAuthenticator(AppProxy.okHttpAuthenticator)
            .retryOnConnectionFailure(false)
            .build()
    }

    @Volatile
    private var rateLimitedUntilMs: Long = 0L

    /** GET 并返回响应体文本；非 2xx 抛 [IOException]，限流抛 [GitHubRateLimitException]。 */
    suspend fun getJson(url: String): String = withContext(Dispatchers.IO) {
        val host = runCatching { URI(url).host?.lowercase() }.getOrNull()
        require(host == GITHUB_API_HOST) { "GitHubApi only accepts $GITHUB_API_HOST URLs" }
        val now = System.currentTimeMillis()
        if (now < rateLimitedUntilMs) throw GitHubRateLimitException(rateLimitedUntilMs / 1000)

        val builder = Request.Builder()
            .url(url)
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("User-Agent", "aicode-android")
            .get()
        tokenLookup.tokenFor(GITHUB_TOKEN_HOST)?.takeIf { it.isNotBlank() }?.let {
            builder.header("Authorization", "Bearer $it")
        }

        client.newCall(builder.build()).execute().use { response ->
            if (isGitHubRateLimited(response.code, response.header("X-RateLimit-Remaining"))) {
                val resetSec = response.header("X-RateLimit-Reset")?.toLongOrNull()
                    ?: (now / 1000 + DEFAULT_RATE_LIMIT_RETRY_SECONDS)
                rateLimitedUntilMs = resetSec * 1000
                FileLogger.w(TAG, "GitHub API 限流，额度恢复 epoch=$resetSec")
                throw GitHubRateLimitException(resetSec)
            }
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            response.body?.string() ?: throw IOException("Empty body")
        }
    }

    /** GET 并返回响应体文本；非 2xx 抛带 GitHub 错误信息的 [GitHubApiException]。 */
    suspend fun getJsonDetailed(url: String): String = withContext(Dispatchers.IO) {
        executeApi(apiRequestBuilder(url).get().build())
    }

    /** POST JSON 并返回响应体文本；非 2xx 抛 [GitHubApiException]。 */
    suspend fun postJson(url: String, jsonBody: String): String = withContext(Dispatchers.IO) {
        executeApi(apiRequestBuilder(url).post(jsonBody.toRequestBody(JSON_MEDIA_TYPE)).build())
    }

    /** PATCH JSON 并返回响应体文本；非 2xx 抛 [GitHubApiException]。 */
    suspend fun patchJson(url: String, jsonBody: String): String = withContext(Dispatchers.IO) {
        executeApi(apiRequestBuilder(url).patch(jsonBody.toRequestBody(JSON_MEDIA_TYPE)).build())
    }

    /** DELETE；204 无响应体时返回空串，非 2xx 抛 [GitHubApiException]。 */
    suspend fun delete(url: String): String = withContext(Dispatchers.IO) {
        executeApi(apiRequestBuilder(url).delete().build())
    }

    /**
     * 上传 Release 资产到 `uploads.github.com`：流式读取 [file] 并回调已发送字节数，
     * 协程取消时取消底层请求。非 2xx 抛 [GitHubApiException]。
     */
    suspend fun postFile(
        url: String,
        file: File,
        contentType: String,
        onProgress: ((Long) -> Unit)? = null
    ): String {
        requireGitHubUrl(url, GITHUB_UPLOADS_HOST)
        val token = tokenLookup.tokenFor(GITHUB_TOKEN_HOST)?.takeIf { it.isNotBlank() }
        val builder = Request.Builder()
            .url(url)
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("User-Agent", "aicode-android")
            .post(ProgressRequestBody(file, contentType.toMediaTypeOrNull() ?: OCTET_STREAM_MEDIA_TYPE, onProgress))
        token?.let { builder.header("Authorization", "Bearer $it") }
        return suspendCancellableCoroutine { cont ->
            val call = uploadClient.newCall(builder.build())
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = runCatching {
                        response.use { resp ->
                            val body = resp.body?.string().orEmpty()
                            if (!resp.isSuccessful) {
                                throw GitHubApiException(resp.code, parseErrorMessage(body, resp.code))
                            }
                            body
                        }
                    }
                    result.fold(
                        onSuccess = { if (cont.isActive) cont.resume(it) },
                        onFailure = { if (cont.isActive) cont.resumeWithException(it) }
                    )
                }
            })
        }
    }

    private suspend fun apiRequestBuilder(url: String): Request.Builder {
        requireGitHubUrl(url, GITHUB_API_HOST)
        val now = System.currentTimeMillis()
        if (now < rateLimitedUntilMs) throw GitHubRateLimitException(rateLimitedUntilMs / 1000)
        val builder = Request.Builder()
            .url(url)
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("User-Agent", "aicode-android")
        tokenLookup.tokenFor(GITHUB_TOKEN_HOST)?.takeIf { it.isNotBlank() }?.let {
            builder.header("Authorization", "Bearer $it")
        }
        return builder
    }

    private fun executeApi(request: Request): String {
        client.newCall(request).execute().use { response ->
            if (isGitHubRateLimited(response.code, response.header("X-RateLimit-Remaining"))) {
                val now = System.currentTimeMillis()
                val resetSec = response.header("X-RateLimit-Reset")?.toLongOrNull()
                    ?: (now / 1000 + DEFAULT_RATE_LIMIT_RETRY_SECONDS)
                rateLimitedUntilMs = resetSec * 1000
                FileLogger.w(TAG, "GitHub API 限流，额度恢复 epoch=$resetSec")
                throw GitHubRateLimitException(resetSec)
            }
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw GitHubApiException(response.code, parseErrorMessage(body, response.code))
            }
            return body
        }
    }

    private fun requireGitHubUrl(url: String, expectedHost: String) {
        val parsed = url.toHttpUrlOrNull()
        require(parsed != null && parsed.scheme == "https" && parsed.host == expectedHost) {
            "GitHubApi only accepts https://$expectedHost URLs"
        }
    }

    private fun parseErrorMessage(body: String, statusCode: Int): String {
        val message = runCatching {
            JsonParser.parseString(body).asJsonObject.get("message")?.asString
        }.getOrNull()
        return message?.takeIf { it.isNotBlank() } ?: "HTTP $statusCode"
    }

    private companion object {
        const val TAG = "GitHubApi"
        const val GITHUB_API_HOST = "api.github.com"
        const val GITHUB_UPLOADS_HOST = "uploads.github.com"
        const val GITHUB_TOKEN_HOST = "github.com"
        const val DEFAULT_RATE_LIMIT_RETRY_SECONDS = 60L
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        val OCTET_STREAM_MEDIA_TYPE = "application/octet-stream".toMediaType()
    }
}

/** 流式上传请求体：分块写入并在每块后回调已发送字节数，避免整文件读入内存。 */
private class ProgressRequestBody(
    private val file: File,
    private val mediaType: MediaType,
    private val onProgress: ((Long) -> Unit)?
) : RequestBody() {
    override fun contentType(): MediaType = mediaType

    override fun contentLength(): Long = file.length()

    override fun writeTo(sink: BufferedSink) {
        val buffer = ByteArray(64 * 1024)
        var written = 0L
        file.inputStream().use { input ->
            while (true) {
                val n = input.read(buffer)
                if (n == -1) break
                sink.write(buffer, 0, n)
                written += n
                onProgress?.invoke(written)
            }
        }
    }
}
