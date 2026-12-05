package com.xiaozhi.ai.network

import android.content.Context
import android.util.Log
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import okhttp3.*
import okio.ByteString
import java.util.concurrent.TimeUnit

/**
 * WebSocket事件类型
 */
sealed class WebSocketEvent {
    object Connected : WebSocketEvent()
    object Disconnected : WebSocketEvent()
    data class TextMessage(val message: String) : WebSocketEvent()
    data class BinaryMessage(val data: ByteArray) : WebSocketEvent()
    data class Error(val error: String) : WebSocketEvent()
    object HelloReceived : WebSocketEvent()
    data class MCPMessage(val message: String) : WebSocketEvent()
}

/**
 * WebSocket管理器
 */
class WebSocketManager(private val context: Context) {

    companion object {
        private const val TAG = "WebSocketManager"
        private const val RECONNECT_DELAY = 2000L // 增加重连延迟
        private const val HELLO_TIMEOUT = 15000L // 延长握手超时到15秒
        private const val CONNECT_TIMEOUT = 15L // 连接超时15秒
        private const val WRITE_TIMEOUT = 15L // 写入超时15秒
    }

    private val gson = Gson()
    private var webSocket: WebSocket? = null
    private var isConnected = false
    private var isHandshakeComplete = false
    private var shouldReconnect = true

    // 兜底：协程内任何未捕获异常只记日志，不再走默认 UncaughtExceptionHandler 杀掉整个进程
    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Log.e(TAG, "协程未捕获异常（已拦截，避免崩溃）", throwable)
    }
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob() + exceptionHandler)

    // 单一重连任务 + 连接代次：避免 onClosing/onClosed/onFailure 重复触发多个重连，
    // 也让旧 WebSocket 的回调无法覆盖新连接状态
    private var reconnectJob: Job? = null
    private var connectionEpoch = 0

    // 会话管理
    private var sessionId: String? = null
    private var helloTimeoutJob: Job? = null

    // 连接参数，用于自动重连
    private var lastUrl: String? = null
    private var lastDeviceId: String? = null
    private var lastToken: String? = null

    // 缓冲队列：连续 emit（TextMessage + MCPMessage、音频帧）时不会因为
    // replay=1 且无缓冲而互相覆盖，避免丢掉 MCP 工具调用或状态事件。
    private val _events = MutableSharedFlow<WebSocketEvent>(
        replay = 1,
        extraBufferCapacity = 64
    )
    val events: SharedFlow<WebSocketEvent> = _events

    private val client = OkHttpClient.Builder()
        .connectTimeout(CONNECT_TIMEOUT, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.SECONDS) // 保持无限读取超时
        .writeTimeout(WRITE_TIMEOUT, TimeUnit.SECONDS)
        .build()

    /**
     * 连接WebSocket
     */
    fun connect(url: String, deviceId: String, token: String) {
        Log.d(TAG, "正在连接WebSocket: $url")

        // 开启自动重连
        shouldReconnect = true

        // 保存连接参数用于自动重连
        lastUrl = url
        lastDeviceId = deviceId
        lastToken = token

        // 取消在途重连，递增代次使旧连接的回调全部失效
        reconnectJob?.cancel()
        reconnectJob = null
        val epoch = ++connectionEpoch

        // 重置状态（新 socket 尚未 onOpen，先标记未连接）
        isConnected = false
        isHandshakeComplete = false
        sessionId = null

        val request = Request.Builder()
            .url(url)
            .addHeader("Device-Id", deviceId)
            .addHeader("Client-Id", deviceId)
            .addHeader("Protocol-Version", "1")
            .addHeader("Authorization", "Bearer $token")
            .build()

        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (epoch != connectionEpoch) return
                Log.d(TAG, "WebSocket连接成功，开始握手")
                isConnected = true
                scope.launch {
                    // 发送Hello消息
                    sendHelloMessage()
                    // 启动超时检查
                    startHelloTimeout()
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (epoch != connectionEpoch) return
                Log.d(TAG, "收到文本消息: $text")
                scope.launch {
                    handleTextMessage(text)
                    _events.emit(WebSocketEvent.TextMessage(text))
                    // MCP：服务端发来 {"type":"mcp","payload":{jsonrpc...}}，
                    // 把 payload 单独投递给 ViewModel 的 McpServer 处理。
                    try {
                        val obj = gson.fromJson(text, JsonObject::class.java)
                        if (obj.get("type")?.asString == "mcp") {
                            val payload = obj.getAsJsonObject("payload")
                            if (payload != null) {
                                _events.emit(WebSocketEvent.MCPMessage(payload.toString()))
                            }
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "MCP 消息提取失败", e)
                    }
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (epoch != connectionEpoch) return
                Log.d(TAG, "收到二进制消息，长度: ${bytes.size}")
                scope.launch {
                    _events.emit(WebSocketEvent.BinaryMessage(bytes.toByteArray()))
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                Log.d(TAG, "WebSocket正在关闭: $code - $reason")
                // OkHttp 保证后续会回调 onClosed/onFailure，重连统一在那里处理，避免重复触发。
                // 主动回一个 close 帧，确保对方一定会完成关闭握手。
                try {
                    webSocket.close(1000, "ack")
                } catch (e: Exception) {
                    Log.w(TAG, "回应关闭帧失败", e)
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                Log.d(TAG, "WebSocket已关闭: $code - $reason")
                reconnectAfterDisconnect(epoch)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (epoch != connectionEpoch) return
                Log.e(TAG, "WebSocket连接失败", t)
                scope.launch {
                    _events.emit(WebSocketEvent.Error("连接失败"))
                }
                reconnectAfterDisconnect(epoch)
            }
        })
    }

    private fun reconnectAfterDisconnect(epoch: Int) {
        // 旧连接 / 手动断开之后才到达的回调，一律忽略
        if (epoch != connectionEpoch) {
            Log.d(TAG, "忽略旧连接($epoch)的断开回调")
            return
        }

        isConnected = false
        isHandshakeComplete = false
        sessionId = null
        helloTimeoutJob?.cancel()

        // 通知 UI 停止录音/播放，避免连接已断还在空转上行音频
        scope.launch { _events.emit(WebSocketEvent.Disconnected) }

        if (!shouldReconnect) {
            Log.d(TAG, "已禁用自动重连或手动关闭，跳过重连逻辑")
            return
        }

        // 关键修复：必须在 delay 之前把参数快照成局部不可空值。
        // 原来在 delay 后直接用 lastUrl!! / lastDeviceId!! / lastToken!!，
        // 若这 2 秒内调用 disconnect() 把它们清空，就会 NPE 并杀掉整个进程。
        val url = lastUrl
        val deviceId = lastDeviceId
        val token = lastToken
        if (url == null || deviceId == null || token == null) {
            Log.d(TAG, "重连参数已清空，跳过重连")
            return
        }

        Log.d(TAG, "连接异常断开，准备自动重连...")
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            try {
                delay(RECONNECT_DELAY)
                // delay 期间可能已手动断开、已经连上、或已发起新连接
                if (!shouldReconnect || isConnected || epoch != connectionEpoch) {
                    Log.d(TAG, "重连已取消（手动断开/已连接/连接代次变化）")
                    return@launch
                }
                // 用进入重连前快照的不可空参数，绝不在 delay 之后再用 !!
                Log.d(TAG, "执行自动重连")
                reconnectJob = null
                connect(url, deviceId, token)
            } catch (e: Exception) {
                Log.e(TAG, "自动重连失败（已拦截，不会崩溃）", e)
            }
        }
    }

    /**
     * 处理文本消息
     */
    private fun handleTextMessage(text: String) {
        try {
            val json = gson.fromJson(text, JsonObject::class.java)
            val type = json.get("type")?.asString

            when (type) {
                "hello" -> {
                    handleHelloResponse(json)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "解析文本消息失败", e)
        }
    }

    /**
     * 处理Hello响应
     */
    private fun handleHelloResponse(json: JsonObject) {
        val transport = json.get("transport")?.asString
        if (transport == "websocket") {
            // 提取session_id
            sessionId = json.get("session_id")?.asString
            isHandshakeComplete = true
            helloTimeoutJob?.cancel()

            Log.d(TAG, "握手完成1，session_id: $sessionId")
            scope.launch {
                Log.d(TAG, "握手完成2，session_id: $sessionId")
                Log.d(TAG, "发送HelloReceived事件")
                _events.emit(WebSocketEvent.HelloReceived)
                Log.d(TAG, "发送Connected事件")
                _events.emit(WebSocketEvent.Connected)
                Log.d(TAG, "事件发送完成")
            }
        } else {
            Log.e(TAG, "服务器返回的transport不匹配: $transport")
            scope.launch {
                _events.emit(WebSocketEvent.Error("握手失败：transport不匹配"))
            }
        }
    }

    /**
     * 启动Hello超时检查
     */
    private fun startHelloTimeout() {
        val epoch = connectionEpoch
        helloTimeoutJob = scope.launch {
            delay(HELLO_TIMEOUT)
            if (!isHandshakeComplete && epoch == connectionEpoch) {
                Log.e(TAG, "Hello握手超时，取消当前连接并触发重连")
                _events.emit(WebSocketEvent.Error("握手超时"))
                isConnected = false
                // 不要用 disconnect()：它会清空连接参数并禁用自动重连，
                // 导致一次握手超时后永远不再恢复。cancel() 会回调 onFailure 走自动重连。
                try {
                    webSocket?.cancel()
                } catch (e: Exception) {
                    Log.w(TAG, "取消超时的WebSocket失败", e)
                }
            }
        }
    }

    /**
     * 发送Hello消息
     */
    private fun sendHelloMessage() {
        val hello = JsonObject().apply {
            addProperty("type", "hello")
            addProperty("version", 1)
            addProperty("transport", "websocket")
            // 声明 MCP 能力：服务端只有在 features.mcp=true 时才会下发
            // tools/list 与 tools/call（self.hanzi.show / self.alarm.*）。
            add("features", JsonObject().apply {
                addProperty("mcp", true)
            })
            add("audio_params", JsonObject().apply {
                addProperty("format", "opus")
                addProperty("sample_rate", 16000)
                addProperty("channels", 1)
                addProperty("frame_duration", 60)
            })
        }
        sendTextMessage(gson.toJson(hello))
    }

    /**
     * 发送开始监听消息
     */
    fun sendStartListening(mode: String = "auto") {
        val message = JsonObject().apply {
            sessionId?.let { addProperty("session_id", it) }
            addProperty("type", "listen")
            addProperty("state", "start")
            addProperty("mode", mode)
        }
        sendTextMessage(gson.toJson(message))
    }

    /**
     * 发送停止监听消息
     */
    fun sendStopListening() {
        val message = JsonObject().apply {
            sessionId?.let { addProperty("session_id", it) }
            addProperty("type", "listen")
            addProperty("state", "stop")
        }
        sendTextMessage(gson.toJson(message))
    }

    /**
     * 发送唤醒词检测消息
     */
    fun sendWakeWordDetected(text: String) {
        val message = JsonObject().apply {
            sessionId?.let { addProperty("session_id", it) }
            addProperty("type", "listen")
            addProperty("state", "detect")
            addProperty("text", text)
            addProperty("source", "text")
        }
        sendTextMessage(gson.toJson(message))
    }

    /**
     * 发送中断消息
     */
    fun sendAbort(reason: String = "user_interrupt") {
        val message = JsonObject().apply {
            sessionId?.let { addProperty("session_id", it) }
            addProperty("type", "abort")
            addProperty("reason", reason)
        }
        sendTextMessage(gson.toJson(message))
    }

    /**
     * 发送文本消息
     */
    fun sendTextMessage(message: String) {
        if (isConnected && webSocket != null) {
            try {
                val success = webSocket!!.send(message)
                if (success) {
                    Log.d(TAG, "发送文本消息: $message")
                } else {
                    Log.w(TAG, "发送文本消息失败，WebSocket可能已关闭")
                }
            } catch (e: Exception) {
                Log.e(TAG, "发送文本消息异常", e)
            }
        } else {
            Log.w(TAG, "WebSocket未连接，无法发送消息")
        }
    }

    /**
     * 发送 MCP 回复：{"session_id":...,"type":"mcp","payload":{...}}
     * payload 必须是 JSON 对象字符串（由 McpServer.handle 生成）。
     */
    fun sendMcpMessage(payloadJson: String) {
        val message = JsonObject().apply {
            sessionId?.let { addProperty("session_id", it) }
            addProperty("type", "mcp")
            try {
                add("payload", JsonParser.parseString(payloadJson))
            } catch (e: Exception) {
                Log.e(TAG, "MCP payload 不是合法 JSON: $payloadJson")
                return
            }
        }
        sendTextMessage(gson.toJson(message))
    }

    /**
     * 发送二进制消息
     */
    fun sendBinaryMessage(data: ByteArray) {
        if (isConnected && isHandshakeComplete && webSocket != null) {
            try {
                val success = webSocket!!.send(ByteString.of(*data))
                if (success) {
                    Log.d(TAG, "发送二进制消息，长度: ${data.size}")
                } else {
                    Log.w(TAG, "发送二进制消息失败，WebSocket可能已关闭")
                }
            } catch (e: Exception) {
                Log.e(TAG, "发送二进制消息异常", e)
            }
        } else {
            Log.w(TAG, "WebSocket未就绪，无法发送二进制消息")
        }
    }

    /**
     * 发送文本请求（兼容旧接口）
     */
    fun sendTextRequest(text: String) {
        sendWakeWordDetected(text)
    }

    /**
     * 断开连接
     */
    fun disconnect() {
        shouldReconnect = false
        // 递增代次：让在途的重连协程与即将到达的 onClosed/onFailure 回调全部失效
        connectionEpoch++
        reconnectJob?.cancel()
        reconnectJob = null
        helloTimeoutJob?.cancel()
        webSocket?.close(1000, "正常关闭")
        webSocket = null
        isConnected = false
        isHandshakeComplete = false
        sessionId = null
        // 清理连接参数
        lastUrl = null
        lastDeviceId = null
        lastToken = null
    }

    /**
     * 检查连接状态
     */
    fun isConnected(): Boolean = isConnected && isHandshakeComplete

    /**
     * 获取会话ID
     */
    fun getSessionId(): String? = sessionId

    /**
     * 重新启用自动重连
     */
    fun enableReconnect() {
        shouldReconnect = true
    }

    /**
     * 禁用自动重连
     */
    fun disableReconnect() {
        shouldReconnect = false
    }

    /**
     * 清理资源
     */
    fun cleanup() {
        disconnect()
        scope.cancel()
    }
}