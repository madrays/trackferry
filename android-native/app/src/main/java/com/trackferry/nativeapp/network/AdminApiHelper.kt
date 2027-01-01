package com.trackferry.nativeapp.network

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.trackferry.nativeapp.TrackFerryApp
import com.trackferry.nativeapp.model.RouteKind
import com.trackferry.nativeapp.model.ServerConfig
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.json.JSONArray
import org.json.JSONObject
import java.io.StringReader
import java.util.concurrent.TimeUnit

/**
 * 管理接口非 2xx 响应异常，保留 HTTP 状态码与服务端 `error` 字段，便于页面区分业务错误码（如 `tv_password_required`）。
 */
internal class AdminApiException(
    val statusCode: Int,
    val errorCode: String,
    message: String,
) : IllegalStateException(message)

internal fun parseAdminApiException(statusCode: Int, bodyText: String): AdminApiException {
    val errObj = runCatching { JSONObject(bodyText) }.getOrNull()
    AdminApiHelper.reportFailure(errObj)
    val errorCode = errObj?.optString("error").orEmpty().trim()
    val msg = errObj?.optString("message").orEmpty().ifBlank { errorCode }
    return AdminApiException(
        statusCode = statusCode,
        errorCode = errorCode,
        message = msg.ifBlank { "请求失败（HTTP $statusCode）" },
    )
}

/** 定时接口需要严格 JSON，尤其不能把代理返回的错误页认作旧服。 */
internal fun parseSpeakerTimerReply(status: Int, text: String, contentType: String?): JSONObject {
    val json = runCatching {
        check(contentType?.trimStart()?.startsWith("text/html", ignoreCase = true) != true)
        JsonReader(StringReader(text)).use { reader ->
            reader.strictness = Strictness.STRICT
            check(reader.peek() == JsonToken.BEGIN_OBJECT)
            reader.skipValue()
            check(reader.peek() == JsonToken.END_DOCUMENT)
        }
        JSONObject(text)
    }.getOrNull()
    if (status == 200) return checkNotNull(json) { "定时响应格式无效" }
    val code = (json?.opt("error") as? String).orEmpty()
    val message = (json?.opt("message") as? String).orEmpty()
    throw AdminApiException(status, code, message.ifBlank { "定时请求失败（HTTP $status）" })
}

internal fun RequestBody.oneShot(): RequestBody {
    val payload = this
    return object : RequestBody() {
        override fun isOneShot() = true
        override fun contentType() = payload.contentType()
        override fun contentLength() = payload.contentLength()
        override fun writeTo(sink: BufferedSink) = payload.writeTo(sink)
    }
}

/**
 * 统一管理页 HTTP 客户端：
 * - 优先使用 `RouteSelector` 选出的当前可用基地址（内外网自动切换，避免公网下死连内网）；
 * - 复用已授权的客户端设备 Bearer 令牌直连 NAS 管理接口；
 * - 读超时 30s，高于后端 AI 问答与流式探测接口的 22s/25s 超时；
 * - 沙盒模式或未配置服务器时返回 failure("sandbox")，由页面无缝回退至虚构演示数据。
 */
internal object AdminApiHelper {
    val failures = kotlinx.coroutines.flow.MutableSharedFlow<JSONObject>(extraBufferCapacity = 1)
    fun reportFailure(root: JSONObject?) { root?.optJSONObject("diagnosis")?.let { failures.tryEmit(it) } }

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    // 从应用的主客户端派生：共用连接池，也共用 ServerGate（明文限制、令牌归属、令牌失效回登录页）
    private var owner: TrackFerryApp? = null
    private lateinit var jsonClient: OkHttpClient
    private lateinit var streamClient: OkHttpClient

    @Synchronized
    private fun prepare(app: TrackFerryApp) {
        if (owner === app) return
        val base = app.apiService.okHttpClient()
        jsonClient = base.newBuilder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .build()
        // 流转和日志分别每 20、25 秒发心跳。连续错过两次后仍没收到字节就重新连接。
        streamClient = jsonClient.newBuilder().readTimeout(65, TimeUnit.SECONDS).build()
        owner = app
    }

    private fun client(app: TrackFerryApp): OkHttpClient {
        prepare(app)
        return jsonClient
    }

    private fun sseClient(app: TrackFerryApp): OkHttpClient {
        prepare(app)
        return streamClient
    }

    /**
     * 消费标准 SSE 事件流（`/api/live`、`/api/logs/stream`）：
     * - 自动附带 Bearer Token，协程取消时立即 cancel 底层 OkHttp Call；
     * - 断线后指数退避（最多 8 秒）自动重连，直至调用方协程退出。
     */
    suspend fun streamSse(
        app: TrackFerryApp?,
        path: String,
        onEvent: suspend (event: String, data: String) -> Unit,
    ) = withContext(Dispatchers.IO) {
        var backoffMs = 1_500L
        val normalizedPath = if (path.startsWith("/")) path else "/$path"
        while (isActive) {
            val cfg = app?.serverConfig?.value
            val base = activeBaseUrl(app)
            if (cfg == null || cfg.isSandboxMode || base.isBlank() || cfg.deviceToken.isBlank()) return@withContext
            val req = Request.Builder()
                .url("$base$normalizedPath")
                .header("Accept", "text/event-stream")
                .header("Cache-Control", "no-cache")
                .header("X-Requested-With", "trackferry")
                .header("Authorization", "Bearer ${cfg.deviceToken}")
                .get()
                .build()
            val call = sseClient(app).newCall(req)
            // readUtf8Line 阻塞期间不会检查协程状态，离开页面时从另一个协程关闭连接。
            val cancelReader = launch(start = CoroutineStart.UNDISPATCHED) {
                try { awaitCancellation() } finally { call.cancel() }
            }
            try {
                call.execute().use { resp ->
                    if (!resp.isSuccessful) return@use
                    val source = resp.body?.source() ?: return@use
                    var curEvent = "message"
                    val dataBuf = StringBuilder()
                    while (isActive) {
                        val line = source.readUtf8Line() ?: break
                        when {
                            line.isEmpty() -> {
                                if (dataBuf.isNotEmpty()) {
                                    val payload = dataBuf.toString().trimEnd('\n')
                                    val evName = curEvent
                                    dataBuf.setLength(0)
                                    curEvent = "message"
                                    backoffMs = 1_500L
                                    onEvent(evName, payload)
                                } else {
                                    curEvent = "message"
                                }
                            }
                            line.startsWith(":") -> Unit
                            line.startsWith("event:") -> curEvent = line.substring(6).trim().ifBlank { "message" }
                            line.startsWith("data:") -> {
                                dataBuf.append(line.substring(5).trimStart()).append('\n')
                            }
                        }
                    }
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (_: Exception) {
                // 与正常读到流末尾共用退避，避免服务端反复返回空流时空转。
            } finally {
                cancelReader.cancel()
            }
            kotlinx.coroutines.delay(backoffMs)
            backoffMs = (backoffMs * 2L).coerceAtMost(8_000L)
        }
    }

    fun activeBaseUrl(app: TrackFerryApp?): String = app?.activeBaseUrl().orEmpty()

    // 页面用它区分真实账号和演示数据。离线时仍显示原账号，实际请求另取已确认的线路。
    private fun ServerConfig.hasAccount() = !isSandboxMode && deviceToken.isNotBlank() &&
        (lanUrl.isNotBlank() || wanUrl.isNotBlank())

    fun isLive(app: TrackFerryApp?): Boolean = app?.serverConfig?.value?.hasAccount() == true

    @Composable
    fun rememberIsLive(app: TrackFerryApp?): Boolean {
        if (app == null) return false
        val cfg by app.serverConfig.collectAsState()
        // 保留对线路的订阅，切网时页面里用当前地址生成的链接也要刷新。
        val route by app.routeStatus.collectAsState()
        return cfg.hasAccount() && route.kind != RouteKind.Sandbox
    }

    suspend fun requestJson(
        app: TrackFerryApp?,
        method: String,
        path: String,
        body: JSONObject? = null,
        experience: Boolean = false,
        session: com.trackferry.nativeapp.data.NetworkRepository.ListSession? = null,
    ): Result<JSONObject> = withContext(Dispatchers.IO) {
        val cfg = app?.serverConfig?.value
            ?: return@withContext Result.failure(IllegalStateException("sandbox"))
        if (cfg.isSandboxMode) return@withContext Result.failure(IllegalStateException("sandbox"))
        val base = activeBaseUrl(app)
        if (base.isBlank()) return@withContext Result.failure(IllegalStateException("no_server"))
        val normalizedPath = if (path.startsWith("/")) path else "/$path"
        runCatching {
            // 取到本次请求的地址和凭据后再核对，避免排队期间换了账号。
            session?.checkCurrent()
            val builder = Request.Builder()
                .url("$base$normalizedPath")
                .header("X-Requested-With", "trackferry")
                .apply {
                    if (experience) header("X-TrackFerry-Experience", "1")
                    if (cfg.deviceToken.isNotBlank()) {
                        header("Authorization", "Bearer ${cfg.deviceToken}")
                    }
                }
            val reqBody = body?.toString()?.toRequestBody(jsonMediaType)
            when (method.uppercase()) {
                "GET" -> builder.get()
                "POST" -> builder.post(reqBody ?: "{}".toRequestBody(jsonMediaType))
                "PUT" -> builder.put(reqBody ?: "{}".toRequestBody(jsonMediaType))
                "PATCH" -> builder.patch(reqBody ?: "{}".toRequestBody(jsonMediaType))
                "DELETE" -> if (reqBody != null) builder.delete(reqBody) else builder.delete()
                else -> error("不支持的 HTTP 方法：$method")
            }
            client(app).newCall(builder.build()).execute().use { resp ->
                val text = resp.body?.string().orEmpty().trim()
                if (!resp.isSuccessful) {
                    throw parseAdminApiException(resp.code, text)
                }
                when {
                    text.isBlank() -> JSONObject()
                    text.startsWith("[") -> JSONObject().put("items", JSONArray(text))
                    else -> JSONObject(text)
                }
            }
        }
    }

    /** 上传一张图片的原始内容；格式由服务端看内容判断。 */
    suspend fun putPicture(app: TrackFerryApp?, path: String, picture: ByteArray): Result<Unit> = withContext(Dispatchers.IO) {
        val cfg = app?.serverConfig?.value
        val base = activeBaseUrl(app)
        if (cfg == null || cfg.isSandboxMode || base.isBlank()) return@withContext Result.failure(IllegalStateException("no_server"))
        runCatching {
            val request = Request.Builder().url("$base$path")
                .header("X-Requested-With", "trackferry")
                .header("Authorization", "Bearer ${cfg.deviceToken}")
                .put(picture.toRequestBody("application/octet-stream".toMediaType()))
                .build()
            client(app).newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) throw parseAdminApiException(resp.code, resp.body?.string().orEmpty().trim())
            }
        }
    }

    /** 把一段录音传给服务器；[path] 带好查询参数。 */
    suspend fun sendVoice(app: TrackFerryApp?, path: String, wav: ByteArray): Result<JSONObject> = withContext(Dispatchers.IO) {
        val cfg = app?.serverConfig?.value
        val base = activeBaseUrl(app)
        if (cfg == null || cfg.isSandboxMode || base.isBlank()) return@withContext Result.failure(IllegalStateException("no_server"))
        runCatching {
            val request = Request.Builder().url("$base$path")
                .header("X-Requested-With", "trackferry")
                .header("Authorization", "Bearer ${cfg.deviceToken}")
                .post(wav.toRequestBody("audio/wav".toMediaType()))
                .build()
            client(app).newCall(request).execute().use { resp ->
                val text = resp.body?.string().orEmpty().trim()
                if (!resp.isSuccessful) {
                    throw parseAdminApiException(resp.code, text)
                }
                JSONObject(text)
            }
        }
    }

    suspend fun requestBytes(
        app: TrackFerryApp?,
        method: String,
        path: String,
        body: JSONObject? = null,
    ): Result<ByteArray> = withContext(Dispatchers.IO) {
        val cfg = app?.serverConfig?.value
            ?: return@withContext Result.failure(IllegalStateException("sandbox"))
        if (cfg.isSandboxMode) return@withContext Result.failure(IllegalStateException("sandbox"))
        val base = activeBaseUrl(app)
        if (base.isBlank()) return@withContext Result.failure(IllegalStateException("no_server"))
        val normalizedPath = if (path.startsWith("/")) path else "/$path"
        runCatching {
            val builder = Request.Builder()
                .url("$base$normalizedPath")
                .header("X-Requested-With", "trackferry")
                .apply {
                    if (cfg.deviceToken.isNotBlank()) {
                        header("Authorization", "Bearer ${cfg.deviceToken}")
                    }
                }
            val reqBody = body?.toString()?.toRequestBody(jsonMediaType)
            when (method.uppercase()) {
                "GET" -> builder.get()
                "POST" -> builder.post(reqBody ?: "{}".toRequestBody(jsonMediaType))
                "PUT" -> builder.put(reqBody ?: "{}".toRequestBody(jsonMediaType))
                else -> error("不支持的 HTTP 方法：$method")
            }
            client(app).newCall(builder.build()).execute().use { resp ->
                val bytes = resp.body?.bytes() ?: ByteArray(0)
                if (!resp.isSuccessful) {
                    throw parseAdminApiException(resp.code, bytes.decodeToString().trim())
                }
                bytes
            }
        }
    }
}
