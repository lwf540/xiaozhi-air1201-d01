package com.xiaozhi.ai

import android.os.Bundle
import android.util.Log
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.xiaozhi.ai.audio.AlarmEvents
import com.xiaozhi.ai.audio.AlarmScheduler
import com.xiaozhi.ai.data.ConfigManager
import com.xiaozhi.ai.data.DisplaySettings
import com.xiaozhi.ai.ui.ConversationScreen
import com.xiaozhi.ai.ui.SettingsScreen
import com.xiaozhi.ai.ui.theme.DarkColorScheme
import com.xiaozhi.ai.ui.theme.YTheme
import com.xiaozhi.ai.viewmodel.ConversationViewModel

sealed class Screen(val route: String) {
    object Conversation : Screen("conversation")
    object Settings : Screen("settings")
}

class MainActivity : ComponentActivity() {
    companion object {
        private const val TAG = "MainActivity"
    }
    
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        
        Log.d(TAG, "应用启动，开始初始化...")
        
        // 恢复断电前的闹钟调度
        try {
            AlarmScheduler(this).rescheduleAll()
        } catch (e: Exception) {
            Log.w(TAG, "恢复闹钟失败", e)
        }

        setContent {
            val context = LocalContext.current
            val displaySettings = remember { DisplaySettings(context) }
            // 昼夜主题 10 秒粒度检查：07:00 切浅色、17:30 切深色（ESP32 同策略）
            var isDay by remember { mutableStateOf(displaySettings.isDaytimeNow()) }
            LaunchedEffect(Unit) {
                while (true) {
                    kotlinx.coroutines.delay(10_000L)
                    isDay = displaySettings.isDaytimeNow()
                }
            }

            // 亮度持久化：0-100 映射到系统 Window 亮度
            LaunchedEffect(Unit) {
                val lp = window.attributes
                lp.screenBrightness =
                    (displaySettings.brightness / 100f).coerceIn(0.01f, 1f)
                window.attributes = lp
            }

            YTheme(
                darkTheme = !isDay
            ) {
                val configManager = remember { ConfigManager(context) }
                val navController = rememberNavController()

                // 获取当前配置
                val currentConfig = configManager.loadConfig()
                
                // 决定初始页面：如果未配置 OTA 或 WSS，跳转到设置页面
                val startDestination = if (currentConfig.otaUrl.isBlank() && currentConfig.websocketUrl.isBlank()) {
                    Screen.Settings.route
                } else {
                    Screen.Conversation.route
                }

                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = DarkColorScheme.background
                ) {
                    val conversationViewModel: ConversationViewModel = viewModel()

                    // 翻页时钟页面（含从设置页返回后翻回时钟）保持常亮：
                    // 既不进入待机息屏遮罩，也不让系统自动休眠。
                    // 离开时钟页面后恢复原来的 10 分钟无对话息屏策略。
                    val showClock by conversationViewModel.showClock.collectAsState()
                    val hanziGlyphs by conversationViewModel.hanziGlyphs.collectAsState()
                    val clockOnScreen = showClock && hanziGlyphs.isEmpty()

                    var screenAsleep by remember { mutableStateOf(false) }
                    LaunchedEffect(clockOnScreen) {
                        if (clockOnScreen) {
                            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                            displaySettings.wakeUp()
                            screenAsleep = false
                            val lp = window.attributes
                            lp.screenBrightness =
                                (displaySettings.brightness / 100f).coerceIn(0.01f, 1f)
                            window.attributes = lp
                            // 常亮期间持续视为活跃：离开时钟后重新计时，不会立刻黑屏；
                            // 同时清掉可能残留的语音关屏标记
                            while (true) {
                                kotlinx.coroutines.delay(30_000L)
                                displaySettings.wakeUp()
                                screenAsleep = false
                            }
                        } else {
                            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                            while (true) {
                                kotlinx.coroutines.delay(30_000L)
                                if (displaySettings.shouldSleep()) screenAsleep = true
                            }
                        }
                    }

                    // 闹钟到点自动唤醒屏幕（ESP32 alarm_service.cc Fire() 的同等行为）
                    val alarmBanner by AlarmEvents.banner.collectAsState()
                    LaunchedEffect(alarmBanner) {
                        if (alarmBanner != null) {
                            displaySettings.wakeUp()
                            screenAsleep = false
                            val lp = window.attributes
                            lp.screenBrightness =
                                (displaySettings.brightness / 100f).coerceIn(0.01f, 1f)
                            window.attributes = lp
                        }
                    }

                    androidx.compose.foundation.layout.Box(Modifier.fillMaxSize()) {
                    NavHost(
                        navController = navController,
                        startDestination = startDestination
                    ) {
                        composable(Screen.Conversation.route) {
                            ConversationScreen(
                                onNavigateToSettings = {
                                    navController.navigate(Screen.Settings.route)
                                },
                                viewModel = conversationViewModel
                            )
                        }
                        
                        composable(Screen.Settings.route) {
                            var editedConfig by remember { mutableStateOf(configManager.loadConfig()) }
                            SettingsScreen(
                                config = editedConfig,
                                onConfigChange = { newConfig ->
                                    configManager.saveConfig(newConfig)
                                    editedConfig = newConfig
                                    conversationViewModel.updateConfig(newConfig)
                                    
                                    // 如果配置已完成，返回或跳转到对话页面
                                    if (newConfig.otaUrl.isNotBlank() || newConfig.websocketUrl.isNotBlank()) {
                                        if (navController.previousBackStackEntry != null) {
                                            navController.popBackStack()
                                        } else {
                                            navController.navigate(Screen.Conversation.route) {
                                                popUpTo(Screen.Settings.route) { inclusive = true }
                                            }
                                        }
                                    }
                                },
                                onBack = {
                                    val config = configManager.loadConfig()
                                    if (config.otaUrl.isNotBlank() || config.websocketUrl.isNotBlank()) {
                                        if (navController.previousBackStackEntry != null) {
                                            navController.popBackStack()
                                        } else {
                                            navController.navigate(Screen.Conversation.route) {
                                                popUpTo(Screen.Settings.route) { inclusive = true }
                                            }
                                        }
                                    }
                                }
                            )
                        }
                    }

                    // 息屏遮罩：点击任意位置唤醒并恢复亮度
                    if (screenAsleep) {
                        androidx.compose.foundation.layout.Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(androidx.compose.ui.graphics.Color.Black)
                                .clickable {
                                    displaySettings.wakeUp()
                                    screenAsleep = false
                                    val lp = window.attributes
                                    lp.screenBrightness =
                                        (displaySettings.brightness / 100f).coerceIn(0.01f, 1f)
                                    window.attributes = lp
                                }
                        )
                    }
                    }
                }
            }
        }
    }
}