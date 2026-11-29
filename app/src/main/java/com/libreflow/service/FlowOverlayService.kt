package com.libreflow.service

import android.Manifest
import android.app.Notification
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.service.quicksettings.TileService
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.libreflow.LibreFlowApplication
import com.libreflow.MainActivity
import com.libreflow.R
import com.libreflow.engine.PipelineState
import com.libreflow.ui.overlay.FloatingBubbleView
import com.libreflow.ui.theme.FlowDanger
import com.libreflow.ui.theme.LibreFlowTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.math.hypot

/**
 * Floating Compose overlay host.
 * Starts under FOREGROUND_SERVICE_TYPE_SPECIAL_USE (Android 14+ safe even without mic permission)
 * and promotes to FOREGROUND_SERVICE_TYPE_MICROPHONE only during active dictation.
 * Supports instant hide/show (via drag-to-dismiss, notification action, or Quick Settings tile)
 * without unloading VAD/ASR/SLM models from RAM.
 */
class FlowOverlayService : LifecycleService(), SavedStateRegistryOwner {

    companion object {
        private const val NOTIFICATION_ID = 4102
        const val ACTION_SHOW_BUBBLE = "com.libreflow.action.SHOW_BUBBLE"
        const val ACTION_HIDE_BUBBLE = "com.libreflow.action.HIDE_BUBBLE"

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var isBubbleVisible: Boolean = false
            private set

        fun start(context: Context) {
            val intent = Intent(context, FlowOverlayService::class.java).setAction(ACTION_SHOW_BUBBLE)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, FlowOverlayService::class.java))
        }

        fun setBubbleVisible(context: Context, visible: Boolean) {
            val action = if (visible) ACTION_SHOW_BUBBLE else ACTION_HIDE_BUBBLE
            val intent = Intent(context, FlowOverlayService::class.java).setAction(action)
            ContextCompat.startForegroundService(context, intent)
        }
    }

    private val savedStateRegistryController = SavedStateRegistryController.create(this)
    override val savedStateRegistry: SavedStateRegistry
        get() = savedStateRegistryController.savedStateRegistry

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var windowManager: WindowManager
    private lateinit var overlayContainer: BubbleOverlayContainer
    private lateinit var layoutParams: WindowManager.LayoutParams
    private lateinit var dismissTargetContainer: OverlayComposeContainer
    private lateinit var dismissLayoutParams: WindowManager.LayoutParams

    private val isOverDismissTarget = mutableStateOf(false)
    private var isOverlayAttached = false
    private var isDismissTargetAttached = false

    override fun onCreate() {
        super.onCreate()
        savedStateRegistryController.performRestore(null)
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        isRunning = true

        setupOverlayViews()
        showBubble()

        val app = application as LibreFlowApplication
        serviceScope.launch {
            var wasDone = false
            app.pipeline.state.collectLatest { state ->
                val isDone = state is PipelineState.Done
                if (isDone && !wasDone) {
                    triggerHaptic()
                }
                wasDone = isDone
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_HIDE_BUBBLE -> hideBubble()
            ACTION_SHOW_BUBBLE, null -> showBubble()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        isRunning = false
        isBubbleVisible = false
        serviceScope.cancel()
        if (isOverlayAttached) {
            runCatching { windowManager.removeView(overlayContainer) }
            isOverlayAttached = false
        }
        hideDismissTarget()
        requestTileRefresh()
    }

    override fun onBind(intent: Intent): IBinder? {
        super.onBind(intent)
        return null
    }

    private fun setupOverlayViews() {
        val app = application as LibreFlowApplication
        val pipeline = app.pipeline
        val prefs = app.preferences

        val metrics = resources.displayMetrics
        val bubblePx = (66 * metrics.density).toInt()
        val marginPx = (14 * metrics.density).toInt()

        layoutParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (metrics.widthPixels - bubblePx - marginPx).coerceAtLeast(marginPx)
            y = (metrics.heightPixels * 0.65f).toInt()
        }

        overlayContainer = BubbleOverlayContainer(this).apply {
            setViewTreeLifecycleOwner(this@FlowOverlayService)
            setViewTreeSavedStateRegistryOwner(this@FlowOverlayService)
            composeView.setContent {
                val state by pipeline.state.collectAsState()
                val sizeScale by prefs.bubbleSize.collectAsState(initial = 1.0f)
                val alphaValue by prefs.bubbleOpacity.collectAsState(initial = 0.92f)

                LibreFlowTheme {
                    FloatingBubbleView(
                        state = state,
                        rmsProvider = pipeline.rmsProvider,
                        sizeScale = sizeScale,
                        opacity = alphaValue,
                        onTap = {
                            triggerHaptic()
                            pipeline.toggleDictation { micActive ->
                                startForegroundWithType(micActive)
                            }
                        },
                        onDrag = { dx, dy ->
                            showDismissTarget()
                            val params = this@FlowOverlayService.layoutParams
                            params.x += dx.toInt()
                            params.y += dy.toInt()
                            runCatching { windowManager.updateViewLayout(overlayContainer, params) }

                            val hovering = isBubbleInDismissZone()
                            if (hovering && !isOverDismissTarget.value) {
                                triggerHaptic()
                            }
                            isOverDismissTarget.value = hovering
                        },
                        onDragEnd = {
                            val shouldDismiss = isOverDismissTarget.value
                            isOverDismissTarget.value = false
                            hideDismissTarget()
                            if (shouldDismiss) {
                                triggerHaptic()
                                resetBubbleToRestingEdge()
                                hideBubble()
                            } else {
                                snapToNearestEdge()
                            }
                        }
                    )
                }
            }
        }

        dismissLayoutParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = (44 * metrics.density).toInt()
        }

        dismissTargetContainer = OverlayComposeContainer(this).apply {
            setViewTreeLifecycleOwner(this@FlowOverlayService)
            setViewTreeSavedStateRegistryOwner(this@FlowOverlayService)
            composeView.setContent {
                LibreFlowTheme {
                    DismissTargetPill(isHovered = isOverDismissTarget.value)
                }
            }
        }
    }

    private fun showBubble() {
        if (!isOverlayAttached && ::overlayContainer.isInitialized) {
            runCatching {
                windowManager.addView(overlayContainer, layoutParams)
                isOverlayAttached = true
            }
        }
        isBubbleVisible = isOverlayAttached
        val micActive = (application as LibreFlowApplication).pipeline.state.value is PipelineState.Listening
        startForegroundWithType(micActive)
        requestTileRefresh()
    }

    private fun hideBubble() {
        hideDismissTarget()
        if (isOverlayAttached && ::overlayContainer.isInitialized) {
            runCatching { windowManager.removeView(overlayContainer) }
            isOverlayAttached = false
        }
        isBubbleVisible = false
        val micActive = (application as LibreFlowApplication).pipeline.state.value is PipelineState.Listening
        startForegroundWithType(micActive)
        requestTileRefresh()
    }

    private fun showDismissTarget() {
        if (!isDismissTargetAttached && ::dismissTargetContainer.isInitialized) {
            runCatching {
                windowManager.addView(dismissTargetContainer, dismissLayoutParams)
                isDismissTargetAttached = true
            }
        }
    }

    private fun hideDismissTarget() {
        if (isDismissTargetAttached && ::dismissTargetContainer.isInitialized) {
            runCatching { windowManager.removeView(dismissTargetContainer) }
            isDismissTargetAttached = false
        }
    }

    private fun isBubbleInDismissZone(): Boolean {
        val metrics = resources.displayMetrics
        val density = metrics.density
        val bubbleCenterX = layoutParams.x + overlayContainer.width / 2f
        val bubbleCenterY = layoutParams.y + overlayContainer.height / 2f
        val targetCenterX = metrics.widthPixels / 2f
        val targetCenterY = metrics.heightPixels - (44f + 28f) * density
        return hypot(bubbleCenterX - targetCenterX, bubbleCenterY - targetCenterY) <= 76f * density
    }

    private fun resetBubbleToRestingEdge() {
        val metrics = resources.displayMetrics
        val bubblePx = (66 * metrics.density).toInt()
        val marginPx = (14 * metrics.density).toInt()
        layoutParams.x = (metrics.widthPixels - bubblePx - marginPx).coerceAtLeast(marginPx)
        layoutParams.y = (metrics.heightPixels * 0.65f).toInt()
    }

    private fun snapToNearestEdge() {
        val metrics = resources.displayMetrics
        val screenWidth = metrics.widthPixels
        val margin = (12 * metrics.density).toInt()
        val viewWidth = overlayContainer.width
        val centerX = layoutParams.x + viewWidth / 2
        layoutParams.x = if (centerX < screenWidth / 2) {
            margin
        } else {
            (screenWidth - viewWidth - margin).coerceAtLeast(margin)
        }
        if (isOverlayAttached) {
            runCatching { windowManager.updateViewLayout(overlayContainer, layoutParams) }
        }
    }

    private fun startForegroundWithType(micActive: Boolean) {
        val hasMicPerm = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        val notification = createNotification(micActive)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val type = if (micActive && hasMicPerm) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            }
            startForeground(NOTIFICATION_ID, notification, type)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createNotification(micActive: Boolean): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val toggleActionIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, FlowOverlayService::class.java).setAction(
                if (isBubbleVisible) ACTION_HIDE_BUBBLE else ACTION_SHOW_BUBBLE
            ),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val title = when {
            micActive -> "LibreFlow Listening (On-Device)"
            isBubbleVisible -> "LibreFlow Bubble Active"
            else -> "LibreFlow Ready (Bubble Hidden)"
        }
        val text = when {
            micActive -> "Streaming locally with zero cloud"
            isBubbleVisible -> "Tap bubble to dictate · Models warm in RAM"
            else -> "Models warm in RAM · Tap Show Bubble to restore"
        }

        return NotificationCompat.Builder(this, LibreFlowApplication.CHANNEL_OVERLAY)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openIntent)
            .addAction(
                0,
                if (isBubbleVisible) "Hide Bubble" else "Show Bubble",
                toggleActionIntent
            )
            .setOngoing(true)
            .setSilent(true)
            .build()
    }

    private fun requestTileRefresh() {
        runCatching {
            TileService.requestListeningState(
                this,
                ComponentName(this, LibreFlowBubbleTileService::class.java)
            )
        }
    }

    private fun triggerHaptic() {
        serviceScope.launch {
            val app = application as LibreFlowApplication
            if (!app.preferences.hapticsEnabled.first()) return@launch
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (getSystemService(VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(VIBRATOR_SERVICE) as? Vibrator
            } ?: return@launch

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                vibrator.vibrate(
                    VibrationEffect.startComposition()
                        .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 0.75f)
                        .compose()
                )
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(VibrationEffect.createOneShot(18L, VibrationEffect.DEFAULT_AMPLITUDE))
            }
        }
    }

    /**
     * Custom FrameLayout matching Wispr Flow's BubbleOverlayContainer measurement behavior
     * so dynamic pill expansion never clips horizontally.
     */
    private class BubbleOverlayContainer(context: Context) : FrameLayout(context) {
        val composeView = ComposeView(context)

        init {
            addView(composeView, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
            descendantFocusability = FOCUS_BLOCK_DESCENDANTS
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            super.onMeasure(View.MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED), heightMeasureSpec)
        }
    }

    private class OverlayComposeContainer(context: Context) : FrameLayout(context) {
        val composeView = ComposeView(context)

        init {
            addView(composeView, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
            descendantFocusability = FOCUS_BLOCK_DESCENDANTS
        }
    }
}

@Composable
private fun DismissTargetPill(isHovered: Boolean) {
    val bgColor by animateColorAsState(
        targetValue = if (isHovered) FlowDanger else Color(0xCC18181B),
        label = "dismissBg"
    )
    val scale by animateFloatAsState(
        targetValue = if (isHovered) 1.15f else 1.0f,
        label = "dismissScale"
    )
    Box(
        modifier = Modifier
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .size(56.dp)
            .clip(CircleShape)
            .background(bgColor)
            .border(1.5.dp, Color.White.copy(alpha = 0.35f), CircleShape),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = Icons.Rounded.Close,
            contentDescription = "Hide Bubble",
            tint = Color.White,
            modifier = Modifier.size(26.dp)
        )
    }
}
