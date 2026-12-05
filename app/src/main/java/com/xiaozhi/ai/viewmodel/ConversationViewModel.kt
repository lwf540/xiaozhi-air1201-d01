package com.xiaozhi.ai.viewmodel

import android.annotation.SuppressLint
import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.xiaozhi.ai.audio.AlarmEvents
import com.xiaozhi.ai.audio.AlarmReceiver
import com.xiaozhi.ai.audio.AlarmService
import com.xiaozhi.ai.audio.AudioEvent
import com.xiaozhi.ai.audio.EnhancedAudioManager
import com.xiaozhi.ai.audio.VoiceCommandHandler
import com.xiaozhi.ai.data.ConfigManager
import com.xiaozhi.ai.data.DisplaySettings
import com.xiaozhi.ai.data.HanziStrokeRepository
import com.xiaozhi.ai.data.Message
import com.xiaozhi.ai.data.MessageRole
import com.xiaozhi.ai.data.XiaozhiConfig
import com.xiaozhi.ai.network.McpServer
import com.xiaozhi.ai.network.OtaService
import com.xiaozhi.ai.network.SntpClock
import com.xiaozhi.ai.network.WeatherService
import com.xiaozhi.ai.network.WebSocketEvent
import com.xiaozhi.ai.network.WebSocketManager
import com.xiaozhi.ai.network.WifiProvisioning
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** 对话状态。 */
enum class ConversationState {
    IDLE, CONNECTING, LISTENING, PROCESSING, SPEAKING
}

/**
 * 对话 ViewModel：按 ESP32 最后一版的行为统一驱动三栏仪表盘、翻页时钟、笔顺页与闹钟。
 *
 * 关键改动（相对上一版）：
 * - 笔顺改由 MCP 工具 self.hanzi.show(text) 传入目标字，**不再从 TTS 回答文本取前 6 个字**
 * - 对话保持窗口由 15 秒改为 30 秒，通知横幅额外保持 8 秒，笔顺页存在时禁止翻回时钟
 * - 点屏 = 通话键（idle/speaking 打断播报开始听、listening 停止听，笔顺页只收起笔顺页）
 * - 接入天气 / SNTP / WiFi 扫描 / 闹钟 MCP 工具 / 网络对时状态
 */
class ConversationViewModel(application: Application) : AndroidViewModel(application) {
    companion object {
        private const val TAG = "ConversationViewModel"
        private const val CLOCK_HOLD_MS = 30_000L
        private const val BANNER_HOLD_MS = 8_000L
        private const val HANZI_ECHO_GUARD_MS = 2_000L
        private const val CONVERSATION_BUSY_MS = 30_000L
    }

    private val gson = Gson()
    private val webSocketManager = WebSocketManager(application)
    private val audioManager = EnhancedAudioManager(application)
    private val hanziRepo = HanziStrokeRepository(application)
    private val otaService = OtaService()
    private val configManager = ConfigManager(application)
    private val displaySettings = DisplaySettings(application)
    private val alarmService = AlarmService(application)
    private val weatherService = WeatherService()
    private val wifiProvisioning = WifiProvisioning(application)
    private val voiceCommandHandler = VoiceCommandHandler(application) { mode ->
        audioManager.setMicMode(mode)
    }

    /** MCP 工具执行器：协议层只管 JSON-RPC，动作全部落在这里。 */
    private val mcpServer = McpServer { name, args -> executeMcpTool(name, args) }

    // ---- 基础状态 ----
    private val _state = MutableStateFlow(ConversationState.IDLE)
    val state: StateFlow<ConversationState> = _state.asStateFlow()

    private val _isConnected = MutableStateFlow(false)
    val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

    private val _messages = MutableStateFlow<List<Message>>(emptyList())
    val messages: StateFlow<List<Message>> = _messages.asStateFlow()

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    private val _showActivationDialog = MutableStateFlow(false)
    val showActivationDialog: StateFlow<Boolean> = _showActivationDialog.asStateFlow()

    private val _activationCode = MutableStateFlow<String?>(null)
    val activationCode: StateFlow<String?> = _activationCode.asStateFlow()

    private val _showSubtitles = MutableStateFlow(false)
    val showSubtitles: StateFlow<Boolean> = _showSubtitles.asStateFlow()

    // ---- 第 7 项：天气 / SNTP / WiFi ----
    val weather: StateFlow<WeatherService.Info> = weatherService.info
    val wifiStatus: StateFlow<WifiProvisioning.Status> = wifiProvisioning.status
    private val _clockSynced = MutableStateFlow(SntpClock.isSynced())
    val clockSynced: StateFlow<Boolean> = _clockSynced.asStateFlow()
    private val _isDaytime = MutableStateFlow(displaySettings.isDaytimeNow())
    val isDaytime: StateFlow<Boolean> = _isDaytime.asStateFlow()

    // ---- 第 4 项：30 秒保持窗口 + 通知横幅 ----
    private val _showClock = MutableStateFlow(true)
    val showClock: StateFlow<Boolean> = _showClock.asStateFlow()
    private val _bannerText = MutableStateFlow<String?>(null)
    val bannerText: StateFlow<String?> = _bannerText.asStateFlow()
    @Volatile private var holdUntilMs = 0L
    @Volatile private var bannerUntilMs = 0L
    @Volatile private var lastConversationActivityMs = 0L

    // ---- 第 3 项：MCP 驱动的笔顺页 ----
    private val _hanziGlyphs =
        MutableStateFlow<List<Pair<Char, HanziStrokeRepository.Glyph>>>(emptyList())
    val hanziGlyphs: StateFlow<List<Pair<Char, HanziStrokeRepository.Glyph>>> =
        _hanziGlyphs.asStateFlow()
    private var lastSttText: String? = null
    private var lastSttAtMs = 0L

    private var config: XiaozhiConfig = configManager.loadConfig()
    private var isAutoMode = false
    private var isAudioInitialized = false

    init {
        startEventListening()
        startDashboardTicker()
        startAlarmBridge()
        weatherService.start(viewModelScope)
        wifiProvisioning.start(viewModelScope)
        try {
            alarmService.rescheduleAll()
        } catch (e: Exception) {
            Log.w(TAG, "恢复闹钟调度失败", e)
        }
    }

    @SuppressLint("MissingPermission")
    fun initializeAudio() {
        if (isAudioInitialized) return
        if (!audioManager.initialize()) {
            _errorMessage.value = "音频系统初始化失败"
        } else {
            isAudioInitialized = true
            _errorMessage.value = null
            Log.d(TAG, "音频系统初始化成功")
        }
    }

    private fun startEventListening() {
        viewModelScope.launch {
            Log.d(TAG, "开始监听WebSocket事件")
            webSocketManager.events.collect { event -> handleWebSocketEvent(event) }
        }
        viewModelScope.launch {
            audioManager.audioEvents.collect { event -> handleAudioEvent(event) }
        }
    }

    /** 1Hz 仪表 tick：昼夜主题、SNTP 状态、30 秒保持窗口、通知横幅过期、对话忙状态。 */
    private fun startDashboardTicker() {
        viewModelScope.launch {
            while (true) {
                val now = System.currentTimeMillis()
                _clockSynced.value = SntpClock.isSynced()
                _isDaytime.value = displaySettings.isDaytimeNow()
                if (bannerUntilMs > 0L && now >= bannerUntilMs) {
                    _bannerText.value = null
                    bannerUntilMs = 0L
                }
                // 对话忙：仅真实播报/思考或最近 30 秒有活动，避免 auto 常驻 LISTENING
                // 让闹钟每次都被推迟 30 秒。
                AlarmEvents.conversationBusy =
                    _state.value == ConversationState.SPEAKING ||
                        _state.value == ConversationState.PROCESSING ||
                        now - lastConversationActivityMs < CONVERSATION_BUSY_MS

                val noActivity = now > holdUntilMs
                val noOverlay = _bannerText.value == null && _hanziGlyphs.value.isEmpty()
                if (noActivity && noOverlay && !_showClock.value) {
                    _showClock.value = true
                    Log.d(TAG, "连续 30 秒无对话活动，翻回翻页时钟")
                }
                delay(1000L)
            }
        }
    }

    /** 闹钟到点：横幅提示 8 秒并唤醒对话界面。 */
    private fun startAlarmBridge() {
        viewModelScope.launch {
            AlarmEvents.banner.collect { text ->
                if (text != null) {
                    _bannerText.value = text
                    bannerUntilMs = System.currentTimeMillis() + BANNER_HOLD_MS
                    // 同时在对话区留一条提示（ESP32 在 chat pane 追加通知）
                    addMessage(Message(role = MessageRole.SYSTEM, content = text))
                    keepConversationUi()
                    Log.d(TAG, "闹钟横幅: $text")
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // OTA / 连接 / 配置（沿用原逻辑）
    // ------------------------------------------------------------------

    private fun performOtaCheck() {
        _state.value = ConversationState.CONNECTING
        viewModelScope.launch {
            try {
                if (config.otaUrl.isBlank()) {
                    connectToServer()
                    return@launch
                }
                val result = otaService.reportDeviceAndGetOta(
                    clientId = config.uuid,
                    deviceId = config.macAddress,
                    otaUrl = config.otaUrl
                )
                result.onSuccess { otaResponse ->
                    updateWebSocketUrl(otaResponse.websocket.url)
                    otaResponse.activation?.let { activation ->
                        _activationCode.value = activation.code
                        _showActivationDialog.value = true
                        _state.value = ConversationState.IDLE
                        return@onSuccess
                    }
                    connectToServer()
                }.onFailure {
                    Log.e(TAG, "OTA检查失败，尝试直接连接", it)
                    _errorMessage.value = "OTA检查失败: ${it.message}"
                    connectToServer()
                }
            } catch (e: Exception) {
                Log.e(TAG, "OTA检查异常，尝试直接连接", e)
                _errorMessage.value = "OTA检查异常: ${e.message}"
                connectToServer()
            }
        }
    }

    fun onActivationConfirmed() {
        _showActivationDialog.value = false
        _activationCode.value = null
        connectToServer()
    }

    fun dismissActivationDialog() {
        _showActivationDialog.value = false
        _activationCode.value = null
    }

    private fun updateWebSocketUrl(newUrl: String) {
        if (newUrl.isNotEmpty() && newUrl != config.websocketUrl) {
            updateConfig(config.copy(websocketUrl = newUrl))
        }
    }

    fun connect() {
        performOtaCheck()
    }

    private fun connectToServer() {
        _state.value = ConversationState.CONNECTING
        keepConversationUi()
        if (config.websocketUrl.isBlank()) {
            performOtaCheckForWebSocketUrl()
        } else {
            webSocketManager.connect(
                url = config.websocketUrl,
                deviceId = config.macAddress,
                token = config.token
            )
        }
    }

    private fun performOtaCheckForWebSocketUrl() {
        viewModelScope.launch {
            try {
                if (config.otaUrl.isBlank()) {
                    _errorMessage.value = "OTA URL未配置，无法连接服务器"
                    _state.value = ConversationState.IDLE
                    return@launch
                }
                val result = otaService.reportDeviceAndGetOta(
                    clientId = config.uuid,
                    deviceId = config.macAddress,
                    otaUrl = config.otaUrl
                )
                result.onSuccess { otaResponse ->
                    updateWebSocketUrl(otaResponse.websocket.url)
                    otaResponse.activation?.let { activation ->
                        _activationCode.value = activation.code
                        _showActivationDialog.value = true
                        return@onSuccess
                    }
                    webSocketManager.connect(
                        url = otaResponse.websocket.url,
                        deviceId = config.macAddress,
                        token = config.token
                    )
                }.onFailure {
                    _errorMessage.value = "获取WebSocket URL失败: ${it.message}"
                    _state.value = ConversationState.IDLE
                }
            } catch (e: Exception) {
                _errorMessage.value = "获取WebSocket URL异常: ${e.message}"
                _state.value = ConversationState.IDLE
            }
        }
    }

    fun updateConfig(newConfig: XiaozhiConfig) {
        val oldConfig = config
        config = newConfig
        configManager.saveConfig(newConfig)
        if (oldConfig.websocketUrl != newConfig.websocketUrl ||
            oldConfig.macAddress != newConfig.macAddress ||
            oldConfig.token != newConfig.token
        ) {
            disconnect()
        }
    }

    // ------------------------------------------------------------------
    // WebSocket / 协议消息
    // ------------------------------------------------------------------

    private fun handleWebSocketEvent(event: WebSocketEvent) {
        when (event) {
            is WebSocketEvent.HelloReceived -> Log.d(TAG, "握手完成")
            is WebSocketEvent.Connected -> {
                Log.d(TAG, "WebSocket连接成功，MCP 能力已在 hello.features 声明")
                _isConnected.value = true
                _state.value = ConversationState.IDLE
                _errorMessage.value = null
                keepConversationUi()
                // AIR1201-D01 无离线唤醒：连接后直接进 auto，服务端 VAD 断句
                startAutoConversation()
            }
            is WebSocketEvent.Disconnected -> {
                _isConnected.value = false
                _state.value = ConversationState.IDLE
                audioManager.stopRecording()
                audioManager.stopPlaying()
                scheduleShowClock()
            }
            is WebSocketEvent.TextMessage -> handleTextMessage(event.message)
            is WebSocketEvent.BinaryMessage -> handleBinaryMessage(event.data)
            is WebSocketEvent.MCPMessage -> handleMCPMessage(event.message)
            is WebSocketEvent.Error -> {
                Log.e(TAG, "WebSocket错误: ${event.error}")
                _errorMessage.value = event.error
                _state.value = ConversationState.IDLE
                audioManager.stopRecording()
                audioManager.stopPlaying()
            }
        }
    }

    private fun handleTextMessage(message: String) {
        try {
            val json = gson.fromJson(message, JsonObject::class.java)
            val type = json.get("type")?.asString
            when (type) {
                "stt" -> handleStt(json.get("text")?.asString)
                "llm" -> {
                    val text = json.get("text")?.asString
                    if (!text.isNullOrEmpty()) updateAssistantMessage(text)
                    keepConversationUi()
                }
                "tts" -> handleTts(json)
            }
        } catch (e: Exception) {
            Log.e(TAG, "解析文本消息失败", e)
        }
    }

    private fun handleStt(text: String?) {
        if (text.isNullOrEmpty() || text.contains("请登录控制面板")) return
        val now = System.currentTimeMillis()
        // 2 秒回声保护：同一句话重复到达不算「真实新用户消息」，不收起笔顺页
        val isEcho = text == lastSttText && now - lastSttAtMs < HANZI_ECHO_GUARD_MS
        lastSttText = text
        lastSttAtMs = now
        addMessage(Message(role = MessageRole.USER, content = text))

        if (!isEcho) {
            dismissHanziAnimation()
            // 下一轮真实新对话自动停铃（覆盖「让小智停下来」）
            if (alarmService.stopRingingOnNewTurn()) {
                _bannerText.value = null
                bannerUntilMs = 0L
            }
        }
        audioManager.stopRecording()
        _state.value = ConversationState.PROCESSING
        lastConversationActivityMs = now
        try {
            voiceCommandHandler.handle(text)
        } catch (e: Exception) {
            Log.w(TAG, "本地语音指令处理失败", e)
        }
        keepConversationUi()
    }

    private fun handleTts(json: JsonObject) {
        when (json.get("state")?.asString) {
            "sentence_start" -> {
                val text = json.get("text")?.asString
                if (!text.isNullOrEmpty()) {
                    updateAssistantMessage(text)
                    // 注意：不再把 TTS 文本当作笔顺取字来源
                }
            }
            "sentence_end" -> {
                val text = json.get("text")?.asString
                if (!text.isNullOrEmpty()) syncAssistantMessage(text)
            }
            "start" -> {
                _state.value = ConversationState.SPEAKING
                Log.d(TAG, "开始TTS播放")
            }
            "stop" -> {
                audioManager.stopPlaying()
                Log.d(TAG, "TTS播放结束（笔顺由 MCP 工具驱动，不从 TTS 文本取字）")
                if (isAutoMode) {
                    keepConversationUi()
                    startNextRound()
                } else {
                    _state.value = ConversationState.IDLE
                }
            }
        }
        lastConversationActivityMs = System.currentTimeMillis()
        keepConversationUi()
    }

    private fun handleBinaryMessage(data: ByteArray) {
        audioManager.playAudio(data)
    }

    private fun handleAudioEvent(event: AudioEvent) {
        when (event) {
            is AudioEvent.AudioData -> {
                if (_state.value == ConversationState.LISTENING) {
                    webSocketManager.sendBinaryMessage(event.data)
                }
            }
            is AudioEvent.Error -> {
                Log.e(TAG, "音频错误: ${event.message}")
                _errorMessage.value = event.message
                stopListening()
            }
        }
    }

    // ------------------------------------------------------------------
    // 第 4 项：点屏 / 保持窗口 / 横幅
    // ------------------------------------------------------------------

    /** 有对话活动：显示对话界面并把 30 秒保持窗口顺延。 */
    private fun keepConversationUi() {
        holdUntilMs = System.currentTimeMillis() + CLOCK_HOLD_MS
        _showClock.value = false
    }

    /** 兼容性保留：保持窗口由 1Hz ticker 统一判定，不再起独立延迟任务。 */
    private fun scheduleShowClock() {
        // no-op：断连后仍按最后一次活动算 30 秒
    }

    /**
     * 点屏 = 通话键（ESP32 ScreenPower / tri_pane 的点击策略）。
     * 笔顺页开着时只收起笔顺页；响铃时先停铃；
     * idle/speaking 打断播报开始听，listening 停止听。
     */
    fun onScreenTap() {
        displaySettings.markInteraction()
        if (_hanziGlyphs.value.isNotEmpty()) {
            dismissHanziAnimation()
            keepConversationUi()
            return
        }
        if (AlarmReceiver.isRinging()) {
            alarmService.stopRingingOnNewTurn()
            _bannerText.value = null
            bannerUntilMs = 0L
            keepConversationUi()
            return
        }
        when (_state.value) {
            ConversationState.LISTENING -> stopListening()
            ConversationState.SPEAKING, ConversationState.PROCESSING -> interrupt()
            ConversationState.IDLE -> {
                if (!_isConnected.value) connect() else startAutoConversation()
            }
            ConversationState.CONNECTING -> Unit
        }
        keepConversationUi()
    }

    fun onBannerTapped() {
        alarmService.stopRingingOnNewTurn()
        _bannerText.value = null
        bannerUntilMs = 0L
        keepConversationUi()
    }

    fun dismissHanziAnimation() {
        _hanziGlyphs.value = emptyList()
    }

    // ------------------------------------------------------------------
    // 第 3/6 项：MCP 工具执行
    // ------------------------------------------------------------------

    private fun handleMCPMessage(payload: String) {
        Log.d(TAG, "收到MCP消息: $payload")
        val reply = mcpServer.handle(payload)
        if (reply != null) {
            webSocketManager.sendMcpMessage(reply)
            Log.d(TAG, "MCP回复: $reply")
        }
    }

    private fun executeMcpTool(name: String, args: JsonObject): String {
        Log.d(TAG, "执行MCP工具: $name args=$args")
        keepConversationUi()
        return when (name) {
            "self.hanzi.show" -> showHanzi(argString(args, "text"))
            "self.alarm.set" -> alarmService.add(
                timeText = argString(args, "time"),
                label = argString(args, "label"),
                repeatText = argString(args, "repeat").ifBlank { "once" },
                minutes = argInt(args, "minutes")
            )
            "self.alarm.list" -> alarmService.list()
            "self.alarm.cancel" -> alarmService.cancel(argInt(args, "id"))
            "self.alarm.stop" -> alarmService.stop()
            "self.alarm.now" -> alarmService.now()
            else -> "未知工具：$name"
        }
    }

    /** MCP self.hanzi.show：由模型显式传入「用户问的那个字」。 */
    private fun showHanzi(text: String): String {
        if (text.isBlank()) return "请告诉我具体要演示哪个字。"
        val selection = hanziRepo.select(text, 9)
        if (selection.glyphs.isEmpty()) {
            return "字库里没有找到要演示的字${if (selection.skipped.isNotEmpty()) "：${selection.skipped}" else ""}"
        }
        _hanziGlyphs.value = selection.glyphs
        keepConversationUi()
        val chars = selection.glyphs.joinToString("") { it.first.toString() }
        Log.d(TAG, "笔顺动画(MCP): ${selection.glyphs.size} 字 ($chars) skipped=${selection.skipped}")

        val first = selection.glyphs.first()
        var message = "已在屏幕中间演示「${first.first}」，共 ${first.second.strokes.size} 笔，" +
            "写完后会一直留在屏幕上，点一下屏幕即可收起"
        if (selection.glyphs.size > 1) {
            message += "，另外 ${selection.glyphs.size - 1} 个字一起显示在同一页"
        }
        if (selection.skipped.isNotEmpty()) {
            message += "。字库里暂时没有：${selection.skipped}"
        }
        return message
    }

    private fun argString(args: JsonObject, key: String): String {
        val e: JsonElement = args.get(key) ?: return ""
        return if (e.isJsonPrimitive) e.asString else ""
    }

    private fun argInt(args: JsonObject, key: String): Int {
        val e: JsonElement = args.get(key) ?: return 0
        return if (e.isJsonPrimitive) {
            try { e.asInt } catch (_: Exception) { 0 }
        } else 0
    }

    // ------------------------------------------------------------------
    // 对话控制（沿用原逻辑）
    // ------------------------------------------------------------------

    fun startListening() {
        if (_state.value != ConversationState.IDLE || !_isConnected.value) return
        isAutoMode = false
        keepConversationUi()
        _state.value = ConversationState.LISTENING
        audioManager.startRecording()
        webSocketManager.sendStartListening("manual")
        Log.d(TAG, "开始手动聆听")
    }

    fun onHoldToTalkPressed() {
        if (_state.value == ConversationState.SPEAKING || _state.value == ConversationState.PROCESSING) {
            interrupt()
        }
    }

    fun onHoldToTalkReleased() { /* no-op：auto 模式由服务端 VAD 断句 */ }

    fun startAutoConversation() {
        if (_state.value != ConversationState.IDLE || !_isConnected.value) return
        isAutoMode = true
        keepConversationUi()
        _state.value = ConversationState.LISTENING
        audioManager.startRecording()
        webSocketManager.sendStartListening("auto")
        Log.d(TAG, "开始自动对话模式")
    }

    fun stopListening() {
        if (_state.value != ConversationState.LISTENING) return
        audioManager.stopRecording()
        _state.value = ConversationState.PROCESSING
        webSocketManager.sendStopListening()
        keepConversationUi()
        Log.d(TAG, "停止聆听")
    }

    fun cancelListeningWithAbort(reason: String = "user_interrupt") {
        if (_state.value == ConversationState.LISTENING) _state.value = ConversationState.IDLE
        audioManager.stopRecording()
        webSocketManager.sendAbort(reason)
        keepConversationUi()
    }

    private fun startNextRound() {
        if (!isAutoMode || !_isConnected.value) {
            _state.value = ConversationState.IDLE
            return
        }
        keepConversationUi()
        _state.value = ConversationState.LISTENING
        audioManager.startRecording()
        webSocketManager.sendStartListening("auto")
    }

    fun sendTextMessage(text: String) {
        if (!_isConnected.value || text.isBlank()) return
        webSocketManager.sendTextRequest(text)
        _state.value = ConversationState.PROCESSING
        keepConversationUi()
    }

    fun interrupt() {
        audioManager.stopPlaying()
        audioManager.stopRecording()
        webSocketManager.sendAbort("user_interrupt")
        _state.value = ConversationState.IDLE
        if (_isConnected.value) startAutoConversation()
        keepConversationUi()
        Log.d(TAG, "用户打断对话，已恢复自动监听")
    }

    fun disconnect() {
        audioManager.stopRecording()
        audioManager.stopPlaying()
        webSocketManager.disconnect()
        _isConnected.value = false
        _state.value = ConversationState.IDLE
        isAutoMode = false
    }

    fun reconnect() {
        webSocketManager.disconnect()
        connectToServer()
    }

    // ------------------------------------------------------------------
    // 消息辅助
    // ------------------------------------------------------------------

    private fun updateAssistantMessage(text: String) {
        val current = _messages.value.toMutableList()
        if (current.isNotEmpty() && current.last().role == MessageRole.ASSISTANT) {
            val last = current.last()
            current[current.size - 1] = last.copy(content = last.content + text)
            _messages.value = current
        } else {
            addMessage(Message(role = MessageRole.ASSISTANT, content = text))
        }
    }

    private fun syncAssistantMessage(text: String) {
        val current = _messages.value.toMutableList()
        if (current.isNotEmpty() && current.last().role == MessageRole.ASSISTANT) {
            val last = current.last()
            if (last.content.length < text.length) {
                current[current.size - 1] = last.copy(content = text)
                _messages.value = current
            }
        } else {
            addMessage(Message(role = MessageRole.ASSISTANT, content = text))
        }
    }

    fun stopAutoConversation() {
        isAutoMode = false
        audioManager.stopRecording()
        audioManager.stopPlaying()
        webSocketManager.sendAbort("stop_auto_mode")
        _state.value = ConversationState.IDLE
        keepConversationUi()
    }

    private fun addMessage(message: Message) {
        // 三栏右栏历史永不清除（不在这里做容量裁剪）
        _messages.value = _messages.value + message
    }

    fun clearError() {
        _errorMessage.value = null
    }

    fun clearMessages() {
        _messages.value = emptyList()
    }

    fun testAudioPlayback() {
        audioManager.testAudioPlayback()
    }

    fun toggleSubtitles() {
        _showSubtitles.value = !_showSubtitles.value
    }

    override fun onCleared() {
        super.onCleared()
        wifiProvisioning.stop()
        audioManager.cleanup()
        webSocketManager.cleanup()
    }
}
