package com.xiaozhi.ai.audio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.*
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.util.Log
import androidx.annotation.RequiresPermission
import androidx.core.content.ContextCompat
import com.xiaozhi.ai.audio.utils.OpusDecoder
import com.xiaozhi.ai.audio.utils.OpusEncoder
import com.xiaozhi.ai.audio.utils.OpusStreamPlayer
import com.xiaozhi.ai.audio.utils.StereoArrayProcessor
import com.xiaozhi.ai.data.AudioSettings
import com.xiaozhi.ai.data.MicMode
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.flow

/**
 * 音频事件
 */
sealed class AudioEvent {
    data class AudioData(val data: ByteArray) : AudioEvent()
    data class Error(val message: String) : AudioEvent()
}

/**
 * 增强版音频管理器
 * 使用真正的Opus编解码器和流式播放
 */
class EnhancedAudioManager(private val context: Context) {
    companion object {
        private const val TAG = "EnhancedAudioManager"
        private const val RECORD_SAMPLE_RATE = 16000
        private const val PLAY_SAMPLE_RATE = 24000
        private const val CHANNELS = AudioFormat.CHANNEL_IN_MONO
        private const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT
        private const val FRAME_DURATION_MS = 60
        private const val FRAME_SIZE = RECORD_SAMPLE_RATE * FRAME_DURATION_MS / 1000 * 2 // 16bit = 2 bytes

        // 自动切换判据：两路都有明显信号且相关性足够高才启用阵列
        private const val AUTO_MIN_PEAK = 120        // 单路峰值门限，滤掉静音/底噪
        private const val AUTO_CORR_THRESHOLD = 0.25f // 相关越高越可能是同一声源，阵列增益越有效
        private const val AUTO_SWITCH_FRAMES = 12    // 连续 12 帧(约 0.72s)同向才切换，防止来回抖动
        // 本机已验证：MIC 音源读到全零，只有 VOICE_COMMUNICATION 是真麦克风
        private val PREFERRED_SOURCE = MediaRecorder.AudioSource.VOICE_COMMUNICATION
        private const val MIN_VALID_PEAK = 60      // 音源探测有效信号门限
        private const val MIN_STEREO_PEAK = 120    // 立体声探测有效信号门限
        // 录音自愈策略（保守）：安静环境 PCM 全零是正常现象，绝不触发重建。
        // 只有连续多帧 read()<0（明确的设备错误）才允许重建，且有次数/冷却限制。
        private const val MAX_READ_ERRORS = 15        // 连续 15 帧 read 错误才认定设备异常
        private const val MAX_REBUILDS_PER_SESSION = 2 // 每次录音最多重建 2 次，杜绝死循环
        private const val REBUILD_COOLDOWN_MS = 3000L   // 两次重建最小间隔
    }

    @Volatile
    private var audioRecord: AudioRecord? = null
    @Volatile
    private var isRecording = false
    // 重建节流：防止正常静音/瞬时错误导致反复重建 AudioRecord 耗尽 native 句柄
    private var rebuildCountThisSession = 0
    private var lastRebuildAtMs = 0L
    private var isPlayingState = false
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    
    private val _audioEvents = MutableSharedFlow<AudioEvent>()
    val audioEvents: SharedFlow<AudioEvent> = _audioEvents

    // AEC/NS/AGC 处理器
    private var acousticEchoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var automaticGainControl: AutomaticGainControl? = null

    // 双麦克风阵列
    // AIR1201-D01 硬件为双麦（NVRAM dualMicFlag=1, numMicString=2）。
    // 优先尝试立体声采集 + 应用层波束成形；不成功则回退单声道 VOICE_COMMUNICATION。
    private val audioSettings = AudioSettings(context)
    private var stereoArrayProcessor: StereoArrayProcessor? = null
    private var stereoAvailable = false          // 硬件是否支持有效立体声采集
    private var useStereoArray = false           // 当前这一轮实际是否走阵列合并
    private var micMode: MicMode = audioSettings.micMode
    private var autoUseArray = true              // 自动模式的当前决策
    private var switchVotes = 0                  // 连续同向投票数，用于滞回防抖
    private var activeChannelConfig = CHANNELS
    private var activeFrameSize = FRAME_SIZE
    val isDualMicEnabled: Boolean get() = useStereoArray
    val currentMicMode: MicMode get() = micMode

    // Opus编解码器
    private var opusEncoder: OpusEncoder? = null
    private var opusDecoder: OpusDecoder? = null
    private var streamPlayer: OpusStreamPlayer? = null
    
    // 音频播放流
    private val _audioPlaybackFlow = MutableSharedFlow<ByteArray>()
    private var playbackJob: Job? = null
    private var isPlaybackSetup = false

    /**
     * 初始化音频系统
     */
    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    fun initialize(): Boolean {
        return try {
            // 初始化Opus编解码器
            opusEncoder = OpusEncoder(RECORD_SAMPLE_RATE, 1, FRAME_DURATION_MS)
            opusDecoder = OpusDecoder(PLAY_SAMPLE_RATE, 1, FRAME_DURATION_MS)
            streamPlayer = OpusStreamPlayer(PLAY_SAMPLE_RATE, 1, FRAME_DURATION_MS, context)
            
            setupAudioRecord()
            // 不在初始化时启动播放流，而是在需要时启动
            Log.d(TAG, "增强版音频系统初始化成功")
            true
        } catch (e: Exception) {
            Log.e(TAG, "增强版音频系统初始化失败", e)
            false
        }
    }

    /**
     * 设置录音器
     */
    /**
     * 设置录音器。
     * forceSafe=true 时跳过一切探测，直接用「单声道 + VOICE_COMMUNICATION」安全路径，
     * 用于运行时检测到静音 / audio server 崩溃后的自动恢复。
     */
    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    private fun setupAudioRecord(forceSafe: Boolean = false) {
        if (!checkPermissions()) {
            throw SecurityException("缺少录音权限")
        }

        val bufferSize = AudioRecord.getMinBufferSize(RECORD_SAMPLE_RATE, CHANNELS, AUDIO_FORMAT)
        if (bufferSize <= 0) {
            throw IllegalStateException("设备不支持 16kHz 单声道录音")
        }

        // 重建时先释放旧音效与录音器，避免 HAL 侧残留
        acousticEchoCanceler?.release(); acousticEchoCanceler = null
        noiseSuppressor?.release(); noiseSuppressor = null
        automaticGainControl?.release(); automaticGainControl = null
        audioRecord?.let { old ->
            try { if (old.recordingState == AudioRecord.RECORDSTATE_RECORDING) old.stop() } catch (_: Exception) {}
            try { old.release() } catch (_: Exception) {}
        }
        audioRecord = null

        var lastException: Exception? = null
        var selectedSource = PREFERRED_SOURCE
        var bestPeak = 0
        stereoAvailable = false
        useStereoArray = false
        activeChannelConfig = CHANNELS
        activeFrameSize = FRAME_SIZE
        stereoArrayProcessor = null

        if (forceSafe) {
            Log.w(TAG, "安全录音路径: 单声道 + 音源 $PREFERRED_SOURCE（跳过探测）")
        } else {
            // 静默探测各音源（全程不播放任何声音），选出真正有信号的一路。
            val sources = intArrayOf(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                MediaRecorder.AudioSource.MIC,
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.DEFAULT,
                MediaRecorder.AudioSource.CAMCORDER
            )
            for (source in sources) {
                try {
                    val probe = AudioRecord(
                        source,
                        RECORD_SAMPLE_RATE,
                        CHANNELS,
                        AUDIO_FORMAT,
                        maxOf(bufferSize * 2, FRAME_SIZE * 2)
                    )
                    if (probe.state != AudioRecord.STATE_INITIALIZED) {
                        Log.w(TAG, "音源 $source 初始化失败，跳过")
                        probe.release()
                        continue
                    }
                    probe.startRecording()
                    val scratch = ByteArray(FRAME_SIZE)
                    var peak = 0
                    var nonZero = 0
                    repeat(4) {
                        val n = probe.read(scratch, 0, scratch.size)
                        if (n > 0) {
                            var i = 0
                            while (i + 1 < n) {
                                val sample = ((scratch[i].toInt() and 0xFF) or
                                        (scratch[i + 1].toInt() shl 8)).toShort().toInt()
                                if (sample != 0) nonZero++
                                val amplitude = kotlin.math.abs(sample)
                                if (amplitude > peak) peak = amplitude
                                i += 2
                            }
                        }
                    }
                    try { probe.stop() } catch (_: Exception) {}
                    probe.release()
                    Log.d(TAG, "音源探测 source=$source nonZero=$nonZero peak=$peak")
                    // 严格大于：同峰值时优先排在首位的 VOICE_COMMUNICATION
                    if (nonZero > 0 && peak > bestPeak) {
                        bestPeak = peak
                        selectedSource = source
                    }
                } catch (e: Exception) {
                    lastException = e
                    Log.w(TAG, "音源 $source 探测异常: ${e.message}")
                }
            }
            // 环境安静或 audio server 刚重启时探测结果不可靠。
            // 没有任何音源达到有效门限就强制回退到已验证的 VOICE_COMMUNICATION，
            // 绝不留在默认 MIC（本机 MIC 读到全零，会导致上行静音）。
            if (bestPeak < MIN_VALID_PEAK) {
                if (bestPeak == 0) {
                    Log.e(TAG, "所有音源均采集到静音(全零 PCM)，回退已验证音源")
                }
                Log.w(TAG, "音源探测信号过弱(bestPeak=$bestPeak)，回退音源 $PREFERRED_SOURCE")
                selectedSource = PREFERRED_SOURCE
            }
            Log.d(TAG, "选用音源=$selectedSource peak=$bestPeak")
        }

        // 立体声采集只在「音源确有有效信号 + 非单麦模式 + 两路都足够强」时启用。
        // MTK 平台 PcmMerge 在无声/异常状态下会持续 read fail(-22)，
        // 此时若强行开 2ch，上行会全部静音。
        if (!forceSafe && bestPeak >= MIN_VALID_PEAK && micMode != MicMode.MONO) {
            val stereoBufferSize = AudioRecord.getMinBufferSize(
                RECORD_SAMPLE_RATE, AudioFormat.CHANNEL_IN_STEREO, AUDIO_FORMAT
            )
            if (stereoBufferSize > 0) {
                try {
                    val stereoProbe = AudioRecord(
                        selectedSource,
                        RECORD_SAMPLE_RATE,
                        AudioFormat.CHANNEL_IN_STEREO,
                        AUDIO_FORMAT,
                        maxOf(stereoBufferSize * 2, FRAME_SIZE * 4)
                    )
                    if (stereoProbe.state == AudioRecord.STATE_INITIALIZED) {
                        stereoProbe.startRecording()
                        val scratch = ByteArray(FRAME_SIZE * 2)
                        val probeProcessor = StereoArrayProcessor(RECORD_SAMPLE_RATE)
                        var probeResult = StereoArrayProcessor.ProbeResult(false, 0, 0, 0f)
                        repeat(6) {
                            val n = stereoProbe.read(scratch, 0, scratch.size)
                            if (n >= 4) {
                                probeResult = probeProcessor.probeStereo(scratch.copyOf(n))
                            }
                        }
                        try { stereoProbe.stop() } catch (_: Exception) {}
                        stereoProbe.release()
                        Log.d(TAG, "双麦探测: valid=${probeResult.stereoValid} " +
                                "L=${probeResult.leftPeak} R=${probeResult.rightPeak} " +
                                "corr=${String.format("%.3f", probeResult.correlation)}")
                        if (probeResult.stereoValid &&
                            probeResult.leftPeak >= MIN_STEREO_PEAK &&
                            probeResult.rightPeak >= MIN_STEREO_PEAK
                        ) {
                            stereoAvailable = true
                            activeChannelConfig = AudioFormat.CHANNEL_IN_STEREO
                            activeFrameSize = FRAME_SIZE * 2
                            stereoArrayProcessor = StereoArrayProcessor(RECORD_SAMPLE_RATE)
                            Log.d(TAG, "立体声采集可用，麦克风模式=${micMode.label}")
                        } else {
                            Log.w(TAG, "双麦信号不足，保持单声道采集")
                        }
                    } else {
                        stereoProbe.release()
                        Log.w(TAG, "立体声 AudioRecord 初始化失败，保持单声道")
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "双麦探测异常，保持单声道: ${e.message}")
                    stereoAvailable = false
                    useStereoArray = false
                    activeChannelConfig = CHANNELS
                    activeFrameSize = FRAME_SIZE
                }
            }
        } else if (!forceSafe) {
            Log.d(TAG, "跳过立体声探测（音源信号弱或单麦模式），使用单声道采集")
        }

        audioRecord = AudioRecord(
            selectedSource,
            RECORD_SAMPLE_RATE,
            activeChannelConfig,
            AUDIO_FORMAT,
            maxOf(bufferSize * 2, activeFrameSize * 2)
        )
        if (audioRecord?.state != AudioRecord.STATE_INITIALIZED) {
            Log.w(TAG, "录音器创建失败，回退单声道安全路径")
            audioRecord?.release()
            stereoAvailable = false
            useStereoArray = false
            activeChannelConfig = CHANNELS
            activeFrameSize = FRAME_SIZE
            audioRecord = AudioRecord(
                PREFERRED_SOURCE,
                RECORD_SAMPLE_RATE,
                CHANNELS,
                AUDIO_FORMAT,
                maxOf(bufferSize * 2, FRAME_SIZE * 2)
            )
        }
        if (audioRecord?.state != AudioRecord.STATE_INITIALIZED) {
            throw lastException ?: IllegalStateException("无法创建 AudioRecord")
        }

        setupAudioEffects()
    }

    /**
     * 设置音频效果（AEC+NS）
     */
    private fun setupAudioEffects() {
        audioRecord?.let { record ->
            try {
                // 回音消除
                if (AcousticEchoCanceler.isAvailable()) {
                    acousticEchoCanceler = AcousticEchoCanceler.create(record.audioSessionId)
                    acousticEchoCanceler?.enabled = true
                    Log.d(TAG, "AEC已启用")
                } else {
                    Log.w(TAG, "设备不支持AEC")
                }

                // 噪声抑制
                if (NoiseSuppressor.isAvailable()) {
                    noiseSuppressor = NoiseSuppressor.create(record.audioSessionId)
                    noiseSuppressor?.enabled = true
                    Log.d(TAG, "NS已启用")
                } else {
                    Log.w(TAG, "设备不支持NS")
                }

                // 自动增益控制：双麦阵列合并后电平变化较大，AGC 保持上行音量稳定
                if (AutomaticGainControl.isAvailable()) {
                    automaticGainControl = AutomaticGainControl.create(record.audioSessionId)
                    automaticGainControl?.enabled = true
                    Log.d(TAG, "AGC已启用")
                } else {
                    Log.w(TAG, "设备不支持AGC")
                }
            } catch (e: Exception) {
                Log.e(TAG, "设置音频效果失败", e)
            }
        }
    }

    /**
     * 设置音频播放流
     */
    private fun setupAudioPlayback() {
        // 防止重复设置播放流
        if (isPlaybackSetup) {
            Log.d(TAG, "播放流已经设置，跳过重复设置")
            return
        }
        
        isPlaybackSetup = true
        Log.d(TAG, "首次设置音频播放流")
        
        // 创建持续的PCM数据流
        val pcmFlow = flow {
            _audioPlaybackFlow.collect { opusData ->
                try {
                    opusDecoder?.let { decoder ->
                        val pcmData = decoder.decode(opusData)
                        pcmData?.let { 
                            emit(it)
                            Log.d(TAG, "解码音频数据，PCM大小: ${it.size}")
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "解码音频数据失败", e)
                }
            }
        }
        
        // 启动播放器
        streamPlayer?.start(pcmFlow)
        Log.d(TAG, "音频播放流已设置并启动")
    }

    /**
     * 决策本帧是否走阵列合并。
     * AUTO 模式按两路峰值与相关性判断，连续 N 帧同向才切换，避免来回抖动。
     * @param quality 当前帧质量；null 表示刚开始录音、尚无采样数据。
     */
    private fun resolveUseArray(quality: StereoArrayProcessor.FrameQuality?): Boolean {
        if (!stereoAvailable) return false
        val result = when (micMode) {
            MicMode.ARRAY -> true
            MicMode.MONO -> false
            MicMode.AUTO -> {
                if (quality == null) {
                    autoUseArray
                } else {
                    // 两路都有明显信号且高度相关 → 相干叠加有效；否则取能量更高的一路
                    val wantArray = quality.leftPeak >= AUTO_MIN_PEAK &&
                            quality.rightPeak >= AUTO_MIN_PEAK &&
                            quality.correlation >= AUTO_CORR_THRESHOLD
                    if (wantArray == autoUseArray) {
                        switchVotes = 0
                    } else {
                        switchVotes++
                        if (switchVotes >= AUTO_SWITCH_FRAMES) {
                            Log.d(TAG, "自动切换麦克风: ${if (autoUseArray) "阵列" else "单路"} -> " +
                                    "${if (wantArray) "阵列" else "单路"} " +
                                    "L=${quality.leftPeak} R=${quality.rightPeak} " +
                                    "corr=${String.format("%.2f", quality.correlation)}")
                            autoUseArray = wantArray
                            switchVotes = 0
                        }
                    }
                    autoUseArray
                }
            }
        }
        useStereoArray = result
        return result
    }

    /** 切换麦克风模式（持久生效，正在录音时下一帧立即生效）。 */
    fun setMicMode(mode: MicMode) {
        micMode = mode
        audioSettings.micMode = mode
        switchVotes = 0
        if (mode != MicMode.AUTO) {
            autoUseArray = mode == MicMode.ARRAY
        }
        Log.d(TAG, "麦克风模式已设为 ${mode.label}")
    }

    /**
     * 开始录音。录音循环持续监测 PCM：
     * 连续读到静音/错误（audio server 崩溃、HAL PcmMerge 异常、音源选错）时，
     * 自动重建录音器并降级到「单声道 + VOICE_COMMUNICATION」，无需重启设备或 App。
     */
    fun startRecording() {
        if (isRecording) return

        // 每次新的录音会话重置重建预算
        rebuildCountThisSession = 0
        lastRebuildAtMs = 0L

        if (audioRecord?.state != AudioRecord.STATE_INITIALIZED) {
            try {
                setupAudioRecord()
            } catch (e: Exception) {
                Log.e(TAG, "重建 AudioRecord 失败", e)
                scope.launch { _audioEvents.emit(AudioEvent.Error("录音初始化失败: ${e.message}")) }
                return
            }
        }

        try {
            audioRecord?.startRecording()
            isRecording = true
            micMode = audioSettings.micMode
            stereoArrayProcessor?.reset()
            autoUseArray = stereoAvailable && micMode != MicMode.MONO
            switchVotes = 0
            useStereoArray = resolveUseArray(null)
            Log.d(TAG, "开始录音 mode=${micMode.label} stereoAvailable=$stereoAvailable useArray=$useStereoArray")

            scope.launch {
                var buffer = ByteArray(activeFrameSize)
                var frameCount = 0
                var windowPeak = 0
                var windowNonZero = 0
                var readErrors = 0
                while (isRecording) {
                    val record = audioRecord
                    if (record == null || record.state != AudioRecord.STATE_INITIALIZED) {
                        // 设备未就绪不在此疯狂重建，交给节流函数按冷却处理
                        rebuildSafely("录音器未初始化")
                        kotlinx.coroutines.delay(200)
                        continue
                    }
                    if (buffer.size != activeFrameSize) buffer = ByteArray(activeFrameSize)
                    micMode = audioSettings.micMode
                    val bytesRead = record.read(buffer, 0, buffer.size)
                    if (bytesRead < 0) {
                        // 只有明确的 read() 错误才计数；bytesRead==0 或全零 PCM 都是正常的安静状态
                        readErrors++
                        if (readErrors >= MAX_READ_ERRORS) {
                            Log.w(TAG, "连续 $readErrors 帧 read 错误，尝试重建录音器")
                            rebuildSafely("read 连续错误")
                            readErrors = 0
                        }
                        continue
                    }
                    readErrors = 0
                    if (bytesRead == 0) continue   // 本帧无数据：正常，绝不重建
                    val pcm = if (stereoAvailable && bytesRead >= FRAME_SIZE * 2) {
                        val stereo = buffer.copyOf(bytesRead)
                        val processor = stereoArrayProcessor
                        if (processor == null) {
                            stereo
                        } else {
                            val quality = processor.analyze(stereo)
                            val arrayNow = resolveUseArray(quality)
                            if (arrayNow) processor.process(stereo)
                            else processor.extractChannel(stereo, quality.leftPeak >= quality.rightPeak)
                        }
                    } else {
                        buffer.copyOf(bytesRead)
                    }
                    var framePeak = 0
                    var frameNonZero = 0
                    var i = 0
                    while (i + 1 < pcm.size) {
                        val sample = ((pcm[i].toInt() and 0xFF) or
                                (pcm[i + 1].toInt() shl 8)).toShort().toInt()
                        if (sample != 0) { frameNonZero++; windowNonZero++ }
                        val amplitude = kotlin.math.abs(sample)
                        if (amplitude > framePeak) framePeak = amplitude
                        if (amplitude > windowPeak) windowPeak = amplitude
                        i += 2
                    }
                    // 注意：全零 PCM = 环境安静，是正常状态，绝不能触发重建。
                    // （旧版在这里每 7.2s 重建一次，导致 native 句柄耗尽、待机后无法收音）
                    frameCount++
                    if (frameCount >= 50) {
                        Log.d(TAG, "PCM幅度统计(50帧): nonZero=$windowNonZero peak=$windowPeak dualMic=$useStereoArray")
                        frameCount = 0
                        windowNonZero = 0
                        windowPeak = 0
                    }
                    opusEncoder?.let { encoder ->
                        val opusData = encoder.encode(pcm)
                        opusData?.let { _audioEvents.emit(AudioEvent.AudioData(it)) }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "录音失败", e)
            isRecording = false
            scope.launch { _audioEvents.emit(AudioEvent.Error("录音失败: ${e.message}")) }
        }
    }

    /**
     * 运行时自愈：强制用单声道 + VOICE_COMMUNICATION 重建录音器并立刻开录。
     * 严格节流：每次录音会话最多重建 MAX_REBUILDS_PER_SESSION 次，且两次间隔至少
     * REBUILD_COOLDOWN_MS。到达上限后不再重建，避免疯狂创建/释放 AudioRecord
     * 耗尽 native 句柄（曾导致 pthread_create OOM 与待机后彻底无法收音）。
     */
    private fun rebuildSafely(reason: String) {
        if (!isRecording) return
        val now = System.currentTimeMillis()
        if (rebuildCountThisSession >= MAX_REBUILDS_PER_SESSION) {
            Log.e(TAG, "重建次数已达上限($MAX_REBUILDS_PER_SESSION)，停止重建: $reason")
            return
        }
        if (now - lastRebuildAtMs < REBUILD_COOLDOWN_MS) return
        rebuildCountThisSession++
        lastRebuildAtMs = now
        Log.w(TAG, "重建录音器($reason) 第 $rebuildCountThisSession 次")
        try {
            setupAudioRecord(forceSafe = true)
            val rec = audioRecord
            if (rec != null && rec.state == AudioRecord.STATE_INITIALIZED) {
                rec.startRecording()
                stereoArrayProcessor?.reset()
                autoUseArray = false
                useStereoArray = false
                switchVotes = 0
                Log.d(TAG, "录音器已重建: 单声道 + VOICE_COMMUNICATION")
            } else {
                Log.e(TAG, "录音器重建失败，本会话不再重试")
            }
        } catch (e: Exception) {
            Log.e(TAG, "录音器重建异常", e)
        }
    }

    /**
     * 停止录音
     */
    fun stopRecording() {
        if (!isRecording) return

        isRecording = false
        // 必须用 recordingState 判断：state 只有 INITIALIZED / UNINITIALIZED，
        // 旧代码拿 state 与 RECORDSTATE_RECORDING 比较恒为 false，从未真正 stop 过。
        try {
            if (audioRecord?.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                audioRecord?.stop()
            }
        } catch (e: Exception) {
            Log.w(TAG, "停止录音异常: ${e.message}")
        }
        Log.d(TAG, "停止录音")
    }

    /**
     * 播放音频数据（单次播放）
     */
    fun playAudio(audioData: ByteArray) {
        scope.launch {
            try {
                // 确保播放器已经启动
                if (!isPlayingState) {
                    isPlayingState = true
                    Log.d(TAG, "首次播放音频，设置播放流")
                    setupAudioPlayback()
                }
                
                // 直接发送到播放流
                _audioPlaybackFlow.emit(audioData)
                Log.d(TAG, "发送音频数据到播放流，长度: ${audioData.size}")
            } catch (e: Exception) {
                Log.e(TAG, "播放音频失败", e)
            }
        }
    }

    /**
     * 停止播放
     */
    fun stopPlaying() {
        isPlayingState = false
        isPlaybackSetup = false
        streamPlayer?.stop()
        
        Log.d(TAG, "停止播放并重置状态")
    }

    /**
     * 开始流式播放
     */
    fun startStreamPlayback(opusDataFlow: SharedFlow<ByteArray>) {
        playbackJob?.cancel()
        playbackJob = scope.launch {
            isPlayingState = true
            opusDataFlow.collect { opusData ->
                _audioPlaybackFlow.emit(opusData)
            }
        }
        Log.d(TAG, "开始流式播放")
    }

    /**
     * 停止流式播放
     */
    fun stopStreamPlayback() {
        isPlayingState = false
        isPlaybackSetup = false
        playbackJob?.cancel()
        streamPlayer?.stop()
        
        Log.d(TAG, "停止流式播放并重置状态")
    }

    /**
     * 等待播放完成
     */
    suspend fun waitForPlaybackCompletion() {
        streamPlayer?.waitForPlaybackCompletion()
    }

    /**
     * 检查权限
     */
    private fun checkPermissions(): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * 清理资源
     */
    fun cleanup() {
        stopRecording()
        stopStreamPlayback()
        
        acousticEchoCanceler?.release()
        noiseSuppressor?.release()
        automaticGainControl?.release()
        stereoArrayProcessor?.reset()

        audioRecord?.release()
        
        // 释放Opus编解码器资源
        opusEncoder?.release()
        opusDecoder?.release()
        streamPlayer?.release()
        
        scope.cancel()
        Log.d(TAG, "增强版音频资源已清理")
    }

    /**
     * 获取录音状态
     */
    fun isRecording(): Boolean = isRecording

    /**
     * 获取播放状态
     */
    fun isPlaying(): Boolean = isPlayingState
    
    /**
     * 测试音频播放（生成一个简单的测试音调）
     */
    fun testAudioPlayback() {
        scope.launch {
            try {
                // 创建一个独立的测试播放器
                val testPlayer = OpusStreamPlayer(PLAY_SAMPLE_RATE, 1, FRAME_DURATION_MS, context)
                
                // 生成一个440Hz的测试音调（A4音符）
                val sampleRate = PLAY_SAMPLE_RATE
                val duration = 1.0 // 1秒
                val frequency = 440.0
                val samples = (sampleRate * duration).toInt()
                val pcmData = ByteArray(samples * 2) // 16-bit = 2 bytes per sample
                
                for (i in 0 until samples) {
                    val sample = (32767 * kotlin.math.sin(2 * kotlin.math.PI * frequency * i / sampleRate)).toInt().toShort()
                    pcmData[i * 2] = (sample.toInt() and 0xFF).toByte()
                    pcmData[i * 2 + 1] = ((sample.toInt() shr 8) and 0xFF).toByte()
                }
                
                // 直接发送PCM数据到测试播放器
                val testFlow = flow {
                    emit(pcmData)
                }
                
                testPlayer.start(testFlow)
                Log.d(TAG, "开始播放测试音调")
                
                // 等待播放完成
                delay(1500)
                testPlayer.stop()
                testPlayer.release()
                Log.d(TAG, "测试音调播放完成")
                
            } catch (e: Exception) {
                Log.e(TAG, "测试音频播放失败", e)
            }
        }
    }
}