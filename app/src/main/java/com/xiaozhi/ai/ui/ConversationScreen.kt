package com.xiaozhi.ai.ui

import android.app.Activity
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.LocalOverscrollConfiguration
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Call
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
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
import com.xiaozhi.ai.data.Message
import com.xiaozhi.ai.data.MessageRole
import com.xiaozhi.ai.viewmodel.ConversationState
import com.xiaozhi.ai.viewmodel.ConversationViewModel

private val AuraBgTop = Color(0xFFF8F9FF)
private val AuraBgBottom = Color(0xFFFBF5FF)
private val AuraPrimary = Color(0xFF674BB5)
private val AuraSecondary = Color(0xFF64A8FE)
private val AuraTertiary = Color(0xFFF170B4)
private val AuraText = Color(0xFF121C2A)
private val AuraSubText = Color(0xFF6E6A78)

@OptIn(ExperimentalPermissionsApi::class)
@Composable
fun ConversationScreen(
    onNavigateToSettings: () -> Unit,
    viewModel: ConversationViewModel = viewModel()
) {
    val context = LocalContext.current

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as Activity).window
            window.statusBarColor = Color.Transparent.toArgb()
            WindowCompat.getInsetsController(window, view).isAppearanceLightStatusBars = true
        }
    }

    val permissionsState = rememberMultiplePermissionsState(
        permissions = listOf(
            android.Manifest.permission.RECORD_AUDIO,
            android.Manifest.permission.MODIFY_AUDIO_SETTINGS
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

    LaunchedEffect(permissionsState.allPermissionsGranted) {
        if (permissionsState.allPermissionsGranted) {
            viewModel.initializeAudio()
        } else {
            permissionsState.launchMultiplePermissionRequest()
        }
    }

    MainConversationContent(
        state = state,
        isConnected = isConnected,
        messages = messages,
        hasPermissions = permissionsState.allPermissionsGranted,
        onRequestPermissions = { permissionsState.launchMultiplePermissionRequest() },
        onShowSettings = onNavigateToSettings,
        showActivationDialog = showActivationDialog,
        activationCode = activationCode,
        showSubtitles = showSubtitles,
        showClock = showClock,
        onToggleSubtitles = { viewModel.toggleSubtitles() },
        errorMessage = errorMessage,
        viewModel = viewModel
    )

    // 汉字笔顺动画：整轮 TTS 播完后按整句汉字网格展示，点屏收起
    if (hanziGlyphs.isNotEmpty()) {
        HanziStrokeAnimation(
            items = hanziGlyphs,
            onDismiss = { viewModel.dismissHanziAnimation() }
        )
    }
}

@OptIn(ExperimentalPermissionsApi::class)
@Composable
private fun MainConversationContent(
    state: ConversationState,
    isConnected: Boolean,
    messages: List<Message>,
    hasPermissions: Boolean,
    onRequestPermissions: () -> Unit,
    onShowSettings: () -> Unit,
    showActivationDialog: Boolean,
    activationCode: String?,
    showSubtitles: Boolean,
    showClock: Boolean,
    onToggleSubtitles: () -> Unit,
    errorMessage: String?,
    viewModel: ConversationViewModel
) {
    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .navigationBarsPadding(),
        contentWindowInsets = WindowInsets.ime,
        containerColor = Color.Transparent,
        topBar = {
            TopBar(
                showSubtitles = showSubtitles,
                onShowSettings = onShowSettings,
                onToggleSubtitles = onToggleSubtitles
            )
        }
    ) { padding ->
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    brush = Brush.verticalGradient(
                        colors = listOf(AuraBgTop, AuraBgBottom)
                    )
                )
                .padding(padding)
        ) {
            // AIR1201-D01 物理屏 1024x600，横屏可用高度很小。
            // 按可用高度自适应，避免通话按钮被挤出屏幕导致点不到。
            val compact = maxHeight < 620.dp
            val orbSize: Dp = if (compact) 150.dp else 240.dp
            val topSpacer: Dp = if (compact) 8.dp else 60.dp
            val titleGap: Dp = if (compact) 8.dp else 26.dp

            AuroraDecor()

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Top
            ) {
                if (showSubtitles) {
                    MessageList(
                        messages = messages,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                    )
                } else if (showClock) {
                    // 待机翻页时钟：对话结束 15 秒后或未连接时全屏展示 HH:MM:SS + 日期/星期/生肖
                    Spacer(modifier = Modifier.height(topSpacer))
                    FlipClock(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .clickable {
                                if (hasPermissions) viewModel.connect() else onRequestPermissions()
                            },
                        compact = compact,
                        isDaytime = java.util.Calendar.getInstance().let { cal ->
                            val m = cal.get(java.util.Calendar.HOUR_OF_DAY) * 60 + cal.get(java.util.Calendar.MINUTE)
                            m in (7 * 60)..(17 * 60 + 30)
                        }
                    )
                } else {
                    Spacer(modifier = Modifier.height(topSpacer))
                    CenterPanel(
                        state = state,
                        isConnected = isConnected,
                        holdToTalkEnabled = isConnected && hasPermissions,
                        orbSize = orbSize,
                        titleGap = titleGap,
                        onHoldStart = { viewModel.onHoldToTalkPressed() },
                        onHoldEnd = { viewModel.onHoldToTalkReleased() }
                    )
                    Spacer(modifier = Modifier.weight(1f))
                }
                
                CallControlBar(
                    isConnected = isConnected,
                    compact = compact,
                    onStartCall = {
                        if (hasPermissions) {
                            viewModel.connect()
                        } else {
                            onRequestPermissions()
                        }
                    },
                    onHangup = { viewModel.disconnect() }
                )
            }

            if (!errorMessage.isNullOrBlank()) {
                Text(
                    text = errorMessage,
                    color = Color(0xFFBA1A1A),
                    fontSize = 12.sp,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 132.dp, start = 24.dp, end = 24.dp),
                    textAlign = TextAlign.Center
                )
            }
        }
    }

    if (showActivationDialog && activationCode != null) {
        AlertDialog(
            onDismissRequest = {},
            title = {
                Text(
                    text = "设备激活",
                    color = AuraText,
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Column {
                    Text(text = "激活码：", color = AuraSubText)
                    Spacer(modifier = Modifier.height(8.dp))
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        color = Color(0xFFF3EEFF)
                    ) {
                        Text(
                            text = activationCode,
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
                ) {
                    Text("我已激活", color = Color.White)
                }
            },
            containerColor = Color(0xFFFDFBFF)
        )
    }
}

@Composable
private fun TopBar(
    showSubtitles: Boolean,
    onShowSettings: () -> Unit,
    onToggleSubtitles: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .padding(horizontal = 20.dp, vertical = 12.dp)
    ) {
        Box(
            modifier = Modifier
                .align(Alignment.CenterStart)
                .clickable(onClick = onShowSettings)
                .padding(8.dp)
        ) {
            Icon(
                imageVector = Icons.Outlined.Settings,
                contentDescription = "设置",
                tint = AuraPrimary,
                modifier = Modifier.size(24.dp)
            )
        }

        // 三栏时间栏：本机时间（红字）/ 日期 / 星期
        TopBarClock(modifier = Modifier.align(Alignment.Center))

        Box(
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .clickable(onClick = onToggleSubtitles)
                .padding(8.dp)
        ) {
            Icon(
                painter = painterResource(
                    id = if (showSubtitles) com.xiaozhi.ai.R.drawable.subtitle_on else com.xiaozhi.ai.R.drawable.subtitle_off
                ),
                contentDescription = "字幕",
                tint = if (showSubtitles) AuraPrimary else AuraSubText,
                modifier = Modifier.size(24.dp)
            )
        }
    }
}

/**
 * 三栏时间栏：本机时间（红字）/ 日期 / 星期，按系统时间每秒刷新。
 */
@Composable
private fun TopBarClock(modifier: Modifier = Modifier) {
    var now: java.util.Calendar by remember { mutableStateOf(java.util.Calendar.getInstance()) }
    LaunchedEffect(Unit) {
        while (true) {
            kotlinx.coroutines.delay(1000)
            now = java.util.Calendar.getInstance()
        }
    }
    val time = "%02d:%02d:%02d".format(
        now.get(java.util.Calendar.HOUR_OF_DAY),
        now.get(java.util.Calendar.MINUTE),
        now.get(java.util.Calendar.SECOND)
    )
    val date = "%d/%02d/%02d".format(
        now.get(java.util.Calendar.YEAR),
        now.get(java.util.Calendar.MONTH) + 1,
        now.get(java.util.Calendar.DAY_OF_MONTH)
    )
    val week = when (now.get(java.util.Calendar.DAY_OF_WEEK)) {
        java.util.Calendar.MONDAY -> "周一"
        java.util.Calendar.TUESDAY -> "周二"
        java.util.Calendar.WEDNESDAY -> "周三"
        java.util.Calendar.THURSDAY -> "周四"
        java.util.Calendar.FRIDAY -> "周五"
        java.util.Calendar.SATURDAY -> "周六"
        else -> "周日"
    }
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(time, color = Color(0xFFE53935), fontSize = 16.sp, fontWeight = FontWeight.Bold)
        Text(date, color = AuraSubText, fontSize = 13.sp)
        Text(week, color = AuraPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun AuroraDecor() {
    Box(modifier = Modifier.fillMaxSize()) {
        Box(
            modifier = Modifier
                .size(420.dp)
                .align(Alignment.TopCenter)
                .background(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            AuraPrimary.copy(alpha = 0.16f),
                            AuraSecondary.copy(alpha = 0.10f),
                            Color.Transparent
                        )
                    ),
                    shape = CircleShape
                )
        )

        Box(
            modifier = Modifier
                .size(540.dp)
                .align(Alignment.Center)
                .background(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            AuraPrimary.copy(alpha = 0.14f),
                            AuraTertiary.copy(alpha = 0.09f),
                            Color.Transparent
                        )
                    ),
                    shape = CircleShape
                )
        )
    }
}

@Composable
private fun CenterPanel(
    state: ConversationState,
    isConnected: Boolean,
    holdToTalkEnabled: Boolean,
    orbSize: Dp,
    titleGap: Dp,
    onHoldStart: () -> Unit,
    onHoldEnd: () -> Unit
) {
    val pulse = rememberInfiniteTransition(label = "orbPulse")
    val scale by pulse.animateFloat(
        initialValue = 0.96f,
        targetValue = 1.04f,
        animationSpec = infiniteRepeatable(
            animation = tween(1800),
            repeatMode = RepeatMode.Reverse
        ),
        label = "orbScale"
    )
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            modifier = Modifier
                .size(orbSize)
                .scale(if (state == ConversationState.LISTENING || state == ConversationState.SPEAKING) scale else 1f)
                .shadow(24.dp, CircleShape, ambientColor = AuraPrimary.copy(alpha = 0.15f))
                .background(Color.White.copy(alpha = 0.3f), CircleShape)
                .border(BorderStroke(4.dp, Color.White), CircleShape)
                .padding(4.dp)
                .clickable(enabled = holdToTalkEnabled) {
                    // 单击即可打断当前回答；正常说话由 auto 模式自动拾音。
                    // 使用 clickable 而非长按手势，兼容 AIR1201-D01 的触摸事件。
                    onHoldStart()
                }
        ) {
            Image(
                painter = painterResource(id = com.xiaozhi.ai.R.drawable.doubao),
                contentDescription = "长按说话",
                modifier = Modifier
                    .fillMaxSize()
                    .clip(CircleShape),
                contentScale = ContentScale.Crop
            )
        }

        Spacer(modifier = Modifier.height(titleGap))
        Text(
            text = stateTitle(state, isConnected),
            color = AuraText,
            style = TextStyle(fontSize = 26.sp, fontWeight = FontWeight.Black)
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = stateSubtitle(state, isConnected),
            color = AuraSubText,
            style = TextStyle(fontSize = 14.sp),
            textAlign = TextAlign.Center
        )
    }
}

private fun stateTitle(state: ConversationState, isConnected: Boolean): String {
    if (!isConnected) {
        return if (state == ConversationState.CONNECTING) "连接中..." else "点击后开始对话"
    }
    return when (state) {
        ConversationState.CONNECTING -> "连接中..."
        ConversationState.LISTENING -> "正在倾听..."
        ConversationState.PROCESSING -> "正在思考..."
        ConversationState.SPEAKING -> "正在回答..."
        ConversationState.IDLE -> "准备就绪"
    }
}

private fun stateSubtitle(state: ConversationState, isConnected: Boolean): String {
    if (!isConnected) {
        return if (state == ConversationState.CONNECTING) "正在建立连接" else ""
    }
    return when (state) {
        ConversationState.CONNECTING -> "正在建立连接"
        ConversationState.LISTENING -> "请直接说话"
        ConversationState.PROCESSING -> "正在生成回复"
        ConversationState.SPEAKING -> "正在回复您"
        ConversationState.IDLE -> "点击头像可打断回答"
    }
}

@Composable
private fun SmallGlassAction(
    icon: @Composable () -> Unit,
    enablePulse: Boolean = false,
    onClick: () -> Unit,
    contentOverlay: @Composable (() -> Unit)? = null
) {
    Surface(
        modifier = Modifier.size(56.dp),
        shape = CircleShape,
        color = if (enablePulse) Color(0x40FFFFFF) else Color(0x2AFFFFFF),
        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.65f))
    ) {
        Box(contentAlignment = Alignment.Center) {
            IconButton(onClick = onClick, modifier = Modifier.fillMaxSize()) {
                icon()
            }
            contentOverlay?.invoke()
        }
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
    val buttonSize: Dp = if (compact) 60.dp else 82.dp

    Box(
        modifier = Modifier
            .padding(vertical = if (compact) 6.dp else 14.dp)
            .size(buttonSize)
            .shadow(8.dp, CircleShape)
            .background(backgroundColor, CircleShape)
            .clip(CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = if (isConnected) "挂断" else "通话",
            tint = Color.White,
            modifier = Modifier.size(32.dp)
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MessageList(
    messages: List<Message>,
    modifier: Modifier = Modifier
) {
    val listState = rememberLazyListState()

    // 自动滚动到底部：当消息数量变化或最后一条消息内容变化时触发
    val lastMessageContent = messages.lastOrNull()?.content
    LaunchedEffect(messages.size, lastMessageContent) {
        if (messages.isNotEmpty()) {
            listState.animateScrollToItem(messages.size - 1)
        }
    }

    CompositionLocalProvider(
        LocalOverscrollConfiguration provides null
    ) {
        LazyColumn(
            state = listState,
            modifier = modifier,
            contentPadding = PaddingValues(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            items(messages) { message ->
                ChatBubble(message = message)
            }
        }
    }
}

@Composable
private fun ChatBubble(message: Message) {
    val isUser = message.role == MessageRole.USER
    val alignment = if (isUser) Alignment.End else Alignment.Start
    val backgroundColor = if (isUser) AuraPrimary else Color.White
    val contentColor = if (isUser) Color.White else AuraText
    val shape = if (isUser) {
        RoundedCornerShape(20.dp, 4.dp, 20.dp, 20.dp)
    } else {
        RoundedCornerShape(4.dp, 20.dp, 20.dp, 20.dp)
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = alignment
    ) {
        Surface(
            color = backgroundColor,
            shape = shape,
            shadowElevation = 2.dp,
            modifier = Modifier.widthIn(max = 280.dp)
        ) {
            Text(
                text = message.content,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                color = contentColor,
                fontSize = 15.sp,
                lineHeight = 22.sp
            )
        }
    }
}
