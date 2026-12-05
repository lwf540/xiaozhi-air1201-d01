package com.xiaozhi.ai.ui

import android.Manifest
import android.app.Activity
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Call
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import com.google.accompanist.permissions.ExperimentalPermissionsApi
import com.google.accompanist.permissions.rememberMultiplePermissionsState
import com.xiaozhi.ai.viewmodel.ConversationState
import com.xiaozhi.ai.viewmodel.ConversationViewModel

private val AuraPrimary = Color(0xFF674BB5)
private val AuraText = Color(0xFF121C2A)
private val AuraSubText = Color(0xFF6E6A78)

/**
 * 主界面：三栏仪表盘常驻 + 中栏状态/笔顺页 + 待机全屏翻页时钟。
 * 点屏统一交给 ViewModel.onScreenTap()（ESP32 的「点屏=通话键」策略）。
 */
@OptIn(ExperimentalPermissionsApi::class)
@Composable
fun ConversationScreen(
    onNavigateToSettings: () -> Unit,
    viewModel: ConversationViewModel = viewModel()
) {
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as Activity).window
            window.statusBarColor = Color.Transparent.toArgb()
            WindowCompat.getInsetsController(window, view).isAppearanceLightStatusBars = true
        }
    }

    val audioPermissions = rememberMultiplePermissionsState(
        permissions = listOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.MODIFY_AUDIO_SETTINGS
        )
    )
    // WiFi 扫描需要的定位权限单独申请，不阻塞语音主流程
    val locationPermissions = rememberMultiplePermissionsState(
        permissions = listOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
    )

    val state by viewModel.state.collectAsState()
    val isConnected by viewModel.isConnected.collectAsState()
    val errorMessage by viewModel.errorMessage.collectAsState()
    val showActivationDialog by viewModel.showActivationDialog.collectAsState()
    val activationCode by viewModel.activationCode.collectAsState()
    val showSubtitles by viewModel.showSubtitles.collectAsState()
    val showClock by viewModel.showClock.collectAsState()
    val hanziGlyphs by viewModel.hanziGlyphs.collectAsState()
    val messages by viewModel.messages.collectAsState()
    val weather by viewModel.weather.collectAsState()
    val wifiStatus by viewModel.wifiStatus.collectAsState()
    val isDaytime by viewModel.isDaytime.collectAsState()
    val clockSynced by viewModel.clockSynced.collectAsState()
    val bannerText by viewModel.bannerText.collectAsState()

    LaunchedEffect(audioPermissions.allPermissionsGranted) {
        if (audioPermissions.allPermissionsGranted) {
            viewModel.initializeAudio()
        } else {
            audioPermissions.launchMultiplePermissionRequest()
        }
    }
    LaunchedEffect(Unit) {
        if (!locationPermissions.allPermissionsGranted) {
            locationPermissions.launchMultiplePermissionRequest()
        }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val compact = maxHeight < 620.dp
        Box(
            modifier = Modifier
                .fillMaxSize()
                // 点屏 = 通话键；笔顺页/按钮等子控件优先消费点击
                .clickable { viewModel.onScreenTap() }
        ) {
            TriPaneDashboard(
                isDaytime = isDaytime,
                weather = weather,
                wifi = wifiStatus,
                messages = messages,
                compact = compact,
                center = { palette ->
                    CenterColumn(
                        state = state,
                        isConnected = isConnected,
                        messages = messages,
                        showSubtitles = showSubtitles,
                        showClock = showClock,
                        hanziEmpty = hanziGlyphs.isEmpty(),
                        hanziGlyphs = hanziGlyphs,
                        palette = palette,
                        compact = compact,
                        hasPermissions = audioPermissions.allPermissionsGranted,
                        onRequestPermissions = { audioPermissions.launchMultiplePermissionRequest() },
                        viewModel = viewModel
                    )
                }
            )

            // 待机翻页时钟是全屏覆盖层；笔顺页显示时禁止盖上来
            val clockVisible = showClock && hanziGlyphs.isEmpty()
            if (clockVisible) {
                FlipClock(
                    modifier = Modifier.fillMaxSize(),
                    compact = compact,
                    temperature = weather.temperatureText,
                    isDaytime = isDaytime,
                    synced = clockSynced,
                    active = true
                )
            }

            // 顶部按钮绘制在时钟之上，待机时改为极淡样式：
            // 既不破坏预览图的纯净版式，也保留设置/字幕入口
            TopBar(
                showSubtitles = showSubtitles,
                onShowSettings = onNavigateToSettings,
                onToggleSubtitles = { viewModel.toggleSubtitles() },
                palette = if (isDaytime) DashboardPalette.day() else DashboardPalette.night(),
                overClock = clockVisible
            )

            // 通知类横幅（闹钟到点等），额外保持 8 秒
            if (!bannerText.isNullOrBlank()) {
                Surface(
                    color = Color(0xEE1C6BE0),
                    shape = androidx.compose.foundation.shape.RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = if (compact) 44.dp else 56.dp)
                        .fillMaxWidth(0.7f)
                        .clickable { viewModel.onBannerTapped() }
                ) {
                    Text(
                        text = bannerText.orEmpty(),
                        color = Color.White,
                        fontSize = if (compact) 12.sp else 15.sp,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                    )
                }
            }

            if (!errorMessage.isNullOrBlank()) {
                Text(
                    text = errorMessage.orEmpty(),
                    color = Color(0xFFBA1A1A),
                    fontSize = 11.sp,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 8.dp, start = 24.dp, end = 24.dp),
                    textAlign = TextAlign.Center
                )
            }
        }
    }

    if (showActivationDialog && activationCode != null) {
        AlertDialog(
            onDismissRequest = {},
            title = { Text("设备激活", color = AuraText, fontWeight = FontWeight.Bold) },
            text = {
                Column {
                    Text(text = "激活码：", color = AuraSubText)
                    Spacer(modifier = Modifier.height(8.dp))
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = androidx.compose.foundation.shape.RoundedCornerShape(12.dp),
                        color = Color(0xFFF3EEFF)
                    ) {
                        Text(
                            text = activationCode.orEmpty(),
                            modifier = Modifier.padding(16.dp),
                            color = AuraPrimary,
                            textAlign = TextAlign.Center,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = { viewModel.onActivationConfirmed() },
                    colors = ButtonDefaults.buttonColors(containerColor = AuraPrimary)
                ) { Text("我已激活", color = Color.White) }
            },
            containerColor = Color(0xFFFDFBFF)
        )
    }
}

@Composable
private fun CenterColumn(
    state: ConversationState,
    isConnected: Boolean,
    messages: List<com.xiaozhi.ai.data.Message>,
    showSubtitles: Boolean,
    showClock: Boolean,
    hanziEmpty: Boolean,
    hanziGlyphs: List<Pair<Char, com.xiaozhi.ai.data.HanziStrokeRepository.Glyph>>,
    palette: DashboardPalette,
    compact: Boolean,
    hasPermissions: Boolean,
    onRequestPermissions: () -> Unit,
    viewModel: ConversationViewModel
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 10.dp, vertical = if (compact) 6.dp else 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Spacer(Modifier.height(if (compact) 30.dp else 40.dp))
        when {
            // 笔顺页只占中栏，左右两栏仍可见
            !hanziEmpty -> {
                HanziStrokeAnimation(
                    items = hanziGlyphs,
                    onDismiss = { viewModel.dismissHanziAnimation() },
                    embedded = true,
                    modifier = Modifier.weight(1f).fillMaxWidth()
                )
            }
            showSubtitles -> {
                Text(
                    text = messages.lastOrNull()?.content ?: "（暂无字幕）",
                    color = palette.strong,
                    fontSize = if (compact) 14.sp else 18.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 12.dp)
                )
            }
            showClock -> {
                // 时钟是外层全屏覆盖层，这里留空即可
                Spacer(Modifier.weight(1f))
            }
            else -> {
                CenterPanel(
                    state = state,
                    isConnected = isConnected,
                    holdToTalkEnabled = isConnected && hasPermissions,
                    orbSize = if (compact) 110.dp else 170.dp,
                    titleGap = if (compact) 6.dp else 14.dp,
                    palette = palette,
                    onHoldStart = { viewModel.onHoldToTalkPressed() }
                )
                Spacer(Modifier.weight(1f))
            }
        }
        CallControlBar(
            isConnected = isConnected,
            compact = compact,
            onStartCall = {
                if (hasPermissions) viewModel.connect() else onRequestPermissions()
            },
            onHangup = { viewModel.disconnect() }
        )
    }
}

@Composable
private fun TopBar(
    showSubtitles: Boolean,
    onShowSettings: () -> Unit,
    onToggleSubtitles: () -> Unit,
    palette: DashboardPalette,
    overClock: Boolean
) {
    val iconBg = if (overClock) Color.White.copy(alpha = 0.10f)
    else palette.centerBg.copy(alpha = 0.85f)
    val iconTint = if (overClock) Color.White.copy(alpha = 0.42f) else palette.accent
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Box(
            modifier = Modifier
                .size(32.dp)
                .background(iconBg, CircleShape)
                .clickable(onClick = onShowSettings),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Outlined.Settings,
                contentDescription = "设置",
                tint = iconTint,
                modifier = Modifier.size(20.dp)
            )
        }
        Text(
            text = "小智 AI",
            color = if (overClock) Color.Transparent else palette.muted,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium
        )
        Box(
            modifier = Modifier
                .size(32.dp)
                .background(iconBg, CircleShape)
                .clickable(onClick = onToggleSubtitles),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                painter = painterResource(
                    id = if (showSubtitles) com.xiaozhi.ai.R.drawable.subtitle_on
                    else com.xiaozhi.ai.R.drawable.subtitle_off
                ),
                contentDescription = "字幕",
                tint = if (overClock) iconTint
                else if (showSubtitles) palette.accent else palette.muted,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}

@Composable
private fun CenterPanel(
    state: ConversationState,
    isConnected: Boolean,
    holdToTalkEnabled: Boolean,
    orbSize: Dp,
    titleGap: Dp,
    palette: DashboardPalette,
    onHoldStart: () -> Unit
) {
    val pulse = rememberInfiniteTransition(label = "orbPulse")
    val scale by pulse.animateFloat(
        initialValue = 0.96f,
        targetValue = 1.04f,
        animationSpec = infiniteRepeatable(tween(1800), RepeatMode.Reverse),
        label = "orbScale"
    )
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            modifier = Modifier
                .size(orbSize)
                .scale(if (state == ConversationState.LISTENING || state == ConversationState.SPEAKING) scale else 1f)
                .background(Color.White.copy(alpha = 0.25f), CircleShape)
                .border(BorderStroke(3.dp, Color.White), CircleShape)
                .padding(3.dp)
                .clickable(enabled = holdToTalkEnabled) { onHoldStart() }
        ) {
            Image(
                painter = painterResource(id = com.xiaozhi.ai.R.drawable.doubao),
                contentDescription = "点击打断",
                modifier = Modifier.fillMaxSize().clip(CircleShape),
                contentScale = ContentScale.Crop
            )
        }
        Spacer(modifier = Modifier.height(titleGap))
        Text(
            text = stateTitle(state, isConnected),
            color = palette.strong,
            style = TextStyle(fontSize = 20.sp, fontWeight = FontWeight.Bold)
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = stateSubtitle(state, isConnected),
            color = palette.muted,
            style = TextStyle(fontSize = 12.sp),
            textAlign = TextAlign.Center
        )
    }
}

private fun stateTitle(state: ConversationState, isConnected: Boolean): String {
    if (!isConnected) return if (state == ConversationState.CONNECTING) "连接中..." else "点击后开始对话"
    return when (state) {
        ConversationState.CONNECTING -> "连接中..."
        ConversationState.LISTENING -> "正在倾听..."
        ConversationState.PROCESSING -> "正在思考..."
        ConversationState.SPEAKING -> "正在回答..."
        ConversationState.IDLE -> "准备就绪"
    }
}

private fun stateSubtitle(state: ConversationState, isConnected: Boolean): String {
    if (!isConnected) return if (state == ConversationState.CONNECTING) "正在建立连接" else ""
    return when (state) {
        ConversationState.CONNECTING -> "正在建立连接"
        ConversationState.LISTENING -> "请直接说话，或点屏幕切换"
        ConversationState.PROCESSING -> "正在生成回复"
        ConversationState.SPEAKING -> "正在回复您，点屏幕可打断"
        ConversationState.IDLE -> "点击通话键开始对话"
    }
}

@Composable
private fun CallControlBar(
    isConnected: Boolean,
    compact: Boolean,
    onStartCall: () -> Unit,
    onHangup: () -> Unit
) {
    val backgroundColor = if (isConnected) Color(0xFFBD1620) else Color(0xFF4CAF50)
    val icon = if (isConnected) Icons.Outlined.Close else Icons.Outlined.Call
    val onClick = if (isConnected) onHangup else onStartCall
    val buttonSize: Dp = if (compact) 44.dp else 62.dp

    Box(
        modifier = Modifier
            .padding(vertical = if (compact) 4.dp else 10.dp)
            .size(buttonSize)
            .background(backgroundColor, CircleShape)
            .clip(CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = if (isConnected) "挂断" else "通话",
            tint = Color.White,
            modifier = Modifier.size(if (compact) 22.dp else 30.dp)
        )
    }
}
