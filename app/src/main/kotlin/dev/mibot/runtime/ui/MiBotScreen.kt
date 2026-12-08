package dev.mibot.runtime.ui

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.mibot.core.behavior.FaceEngine
import dev.mibot.core.state.FaceExpression
import dev.mibot.core.state.FaceParameters
import dev.mibot.runtime.RobotViewModel
import dev.mibot.runtime.remote.HostPairingApprovalDialog
import dev.mibot.runtime.ui.design.MiBotTheme
import dev.mibot.runtime.ui.shell.MiBotShell
import dev.mibot.runtime.ui.shell.ShellThemeStore
import kotlinx.coroutines.delay
import java.util.Calendar
import kotlin.math.max

private class L0FaceHostCache(var face: FaceParameters? = null)

/**
 * 本体 App 根入口（替代原 MiBotConsoleV1 外壳，MainActivity 零改动对接）：
 * - 开机默认进入冻结的 L0 脸面页（纯黑底、无 HUD、无急停、右上 70dp 隐形长按区）；
 * - L1 控制台支持浅/深双主题切换，不影响 L0 脸面；
 * - 局域网 Host 配对审批弹窗挂在根层，L0 脸面页可见时同样允许弹出批准。
 */
@Composable
fun MiBotScreen(model: RobotViewModel) {
    val context = LocalContext.current
    var showFace by rememberSaveable { mutableStateOf(true) }
    var themeMode by remember(context) { mutableStateOf(ShellThemeStore.read(context)) }

    Box(modifier = Modifier.fillMaxSize()) {
        if (showFace) {
            L0FaceHost(
                model = model,
                onOpenConsole = {
                    model.abortSplitCard()
                    showFace = false
                },
            )
        } else {
            MiBotTheme(mode = themeMode) {
                MiBotShell(
                    model = model,
                    themeMode = themeMode,
                    onThemeModeChange = { next ->
                        themeMode = next
                        ShellThemeStore.write(context, next)
                    },
                    onReturnToFace = { showFace = true },
                )
            }
        }

        // 根级配对审批弹窗：允许在 L0 脸面页上弹出（按第二轮拍板维持现行语义）
        MiBotTheme(mode = themeMode) {
            HostPairingApprovalDialog(model.host)
        }
    }
}

/**
 * 冻结的 L0 脸面宿主：严格沿用 03 号冻结裁定与既有传感器/分屏卡编排逻辑，不加任何常驻元素。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun L0FaceHost(
    model: RobotViewModel,
    onOpenConsole: () -> Unit,
) {
    val context = LocalContext.current
    val world by model.world.state.collectAsStateWithLifecycle()
    val scaleUi by model.scale.state.collectAsStateWithLifecycle()
    val cardState by model.splitCardState.collectAsStateWithLifecycle()

    var ambientLux by remember { mutableStateOf<Float?>(null) }
    var glareAtMs by remember { mutableLongStateOf(0L) }
    var touchPetActive by remember { mutableStateOf(false) }
    var faceTickMs by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    var navFailedUntilMs by remember { mutableLongStateOf(0L) }
    val faceCache = remember { L0FaceHostCache() }

    DisposableEffect(model) {
        model.setFaceScreenVisible(true)
        onDispose { model.setFaceScreenVisible(false) }
    }

    DisposableEffect(context) {
        val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        val lightSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_LIGHT)
        if (sensorManager == null || lightSensor == null) {
            onDispose {}
        } else {
            var previousLux: Float? = null
            val listener = object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent) {
                    val lux = event.values.firstOrNull() ?: return
                    if (!lux.isFinite() || lux < 0f) return
                    val prev = previousLux
                    if (prev != null && lux >= 600f && lux >= max(prev * 4f, prev + 450f)) {
                        glareAtMs = SystemClock.elapsedRealtime()
                    }
                    previousLux = lux
                    ambientLux = lux
                }

                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
            }
            sensorManager.registerListener(listener, lightSensor, SensorManager.SENSOR_DELAY_UI)
            onDispose { sensorManager.unregisterListener(listener) }
        }
    }

    LaunchedEffect(model) {
        while (true) {
            val tick = SystemClock.elapsedRealtime()
            faceTickMs = tick
            model.stepSplitCard(tick)
            delay(100L)
        }
    }

    LaunchedEffect(
        scaleUi.lastCompleted?.sequence,
        scaleUi.weighing,
        world.navigation.status,
        world.phone.charging,
        world.phone.batteryPercent,
        world.safety.motionStopLatch,
    ) {
        val tick = SystemClock.elapsedRealtime()
        faceTickMs = tick
        model.stepSplitCard(tick)
    }

    LaunchedEffect(cardState.fullScreenExpression) {
        if (cardState.fullScreenExpression != null) {
            navFailedUntilMs = SystemClock.elapsedRealtime() + 2_400L
        }
    }

    val livingActive = world.living.enabled && !world.living.paused
    val activeCardState = if (livingActive) cardState else null
    val displayFace = remember(
        world,
        livingActive,
        faceTickMs,
        cardState,
        scaleUi.weighing,
        touchPetActive,
        glareAtMs,
        navFailedUntilMs,
    ) {
        if (!livingActive) {
            faceCache.face = null
            world.living.face
        } else {
            val previous = faceCache.face ?: world.living.face
            val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
            val isNightHours = hour >= 22 || hour < 7
            val effectiveCardExpr = cardState.cardExpression
                ?: if (faceTickMs < navFailedUntilMs) FaceExpression.FAILED else null
            val extras = cardState.toFaceExtras().copy(
                cardExpression = effectiveCardExpr,
                weighingInProgress = scaleUi.weighing,
                touchPetActive = touchPetActive,
                isNightHours = isNightHours,
                glareAtMs = glareAtMs,
            )
            val inputWorld = world.copy(living = world.living.copy(face = previous))
            FaceEngine.update(inputWorld, inputWorld.living, faceTickMs, extras).also {
                faceCache.face = it
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .testTag("mibot-face-v1"),
    ) {
        MiBotFaceV2(
            mode = faceMode(world),
            parameters = displayFace,
            cardState = activeCardState,
            ambientLux = ambientLux,
            drawerOpen = false,
            onTouchPetChanged = { touchPetActive = it },
        )
        // 冻结约束：右上角 70dp 隐形长按区，最高 zIndex，同步中止分屏卡
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .size(70.dp)
                .zIndex(10f)
                .combinedClickable(
                    onClick = {},
                    onLongClick = onOpenConsole,
                )
                .testTag("open-console-long-press"),
        )
    }
}
