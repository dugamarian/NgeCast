package com.example.airngeplay

import android.accessibilityservice.AccessibilityService
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.example.airngeplay.ui.theme.AirNgePlayTheme
import kotlin.math.roundToInt

/**
 * Sends the hardware volume keys to the speaker while the bridge runs, and shows a
 * Material 3 volume panel for it.
 *
 * Apps like YouTube Music grab the volume keys for their own (local) session while
 * they are on screen, so a media session alone cannot reach the speaker. A key
 * filtering accessibility service sees the keys before any app does, and may draw an
 * accessibility overlay without the "display over other apps" permission.
 */
class VolumeKeyService : AccessibilityService(), LifecycleOwner, SavedStateRegistryOwner {

    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedStateController = SavedStateRegistryController.create(this)
    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val savedStateRegistry: SavedStateRegistry get() = savedStateController.savedStateRegistry

    private val handler = Handler(Looper.getMainLooper())
    private val panelVisible = mutableStateOf(false)
    private var overlay: ComposeView? = null
    private val hide = Runnable { panelVisible.value = false }
    private val detach = Runnable { removeOverlay() }

    override fun onCreate() {
        super.onCreate()
        savedStateController.performRestore(null)
        lifecycleRegistry.currentState = Lifecycle.State.RESUMED
    }

    override fun onServiceConnected() {
        instance = this
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        removeOverlay()
        lifecycleRegistry.currentState = Lifecycle.State.DESTROYED
        super.onDestroy()
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        val bridge = BridgeService.active ?: return false
        val direction = when (event.keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> 1
            KeyEvent.KEYCODE_VOLUME_DOWN -> -1
            else -> return false
        }
        // Holding the key repeats ACTION_DOWN, which steps the volume continuously.
        if (event.action == KeyEvent.ACTION_DOWN) bridge.adjustBoseVolume(direction)
        return true
    }

    /** Drops the panel down, or keeps it up while the volume keeps changing. */
    fun showPanel() {
        handler.removeCallbacks(hide)
        handler.removeCallbacks(detach)
        if (overlay == null) addOverlay()
        panelVisible.value = true
        handler.postDelayed(hide, PANEL_TIMEOUT_MS)
    }

    fun hidePanel() {
        handler.removeCallbacks(hide)
        hide.run()
    }

    private fun addOverlay() {
        val view = ComposeView(this).apply {
            setViewTreeLifecycleOwner(this@VolumeKeyService)
            setViewTreeSavedStateRegistryOwner(this@VolumeKeyService)
            setContent {
                AirNgePlayTheme {
                    AnimatedVisibility(
                        visible = panelVisible.value,
                        enter = slideInVertically { -it } + fadeIn(),
                        exit = slideOutVertically { -it } + fadeOut(),
                    ) {
                        VolumePanel(
                            name = BridgeService.target.value?.name.orEmpty(),
                            onVolumeChange = { step ->
                                showPanel()
                                BridgeService.active?.setBoseVolume(step)
                            },
                        )
                    }
                    // Free the window once the exit animation is done.
                    if (!panelVisible.value) handler.postDelayed(detach, EXIT_ANIMATION_MS)
                }
            }
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            // Touchable so the slider works, but never steals focus or outside touches.
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply { gravity = Gravity.TOP }
        getSystemService(WindowManager::class.java).addView(view, params)
        overlay = view
    }

    private fun removeOverlay() {
        val view = overlay ?: return
        overlay = null
        runCatching { getSystemService(WindowManager::class.java).removeView(view) }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    companion object {
        @Volatile
        var instance: VolumeKeyService? = null
            private set

        private const val PANEL_TIMEOUT_MS = 2_000L
        private const val EXIT_ANIMATION_MS = 400L
    }
}

@androidx.compose.runtime.Composable
private fun VolumePanel(name: String, onVolumeChange: (Int) -> Unit) {
    val volume = BridgeService.volumeStep.intValue
    Card(
        shape = MaterialTheme.shapes.extraLarge,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
        elevation = CardDefaults.cardElevation(defaultElevation = 6.dp),
        modifier = Modifier
            .statusBarsPadding()
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .widthIn(max = 480.dp)
            .fillMaxWidth(),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(start = 16.dp, end = 20.dp, top = 12.dp, bottom = 12.dp),
        ) {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            ) {
                Icon(
                    painterResource(if (volume == 0) R.drawable.ic_volume_down else R.drawable.ic_volume_up),
                    contentDescription = null,
                    modifier = Modifier
                        .padding(10.dp)
                        .size(24.dp),
                )
            }
            Column(
                Modifier
                    .padding(start = 16.dp)
                    .weight(1f),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = name,
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = "$volume/${RaopSender.VOLUME_STEPS}",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                Slider(
                    value = volume.toFloat(),
                    onValueChange = { onVolumeChange(it.roundToInt()) },
                    valueRange = 0f..RaopSender.VOLUME_STEPS.toFloat(),
                )
            }
        }
    }
}
