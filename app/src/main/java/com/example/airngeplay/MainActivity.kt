package com.example.airngeplay

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.draw.rotate
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.example.airngeplay.ui.theme.AirNgePlayTheme
import kotlin.math.roundToInt

/**
 * Picks an AirPlay receiver, asks for the capture permissions and hands the job over
 * to [BridgeService].
 */
class MainActivity : ComponentActivity() {

    private val devices = mutableStateListOf<RaopDevice>()
    /** Error or hint shown under the title; null when there is nothing to say. */
    private var message by mutableStateOf<String?>(null)
    /** The speaker the bridge streams to, or null when idle; owned by the service. */
    private var connected by BridgeService.target
    private var volumeKeysEnabled by mutableStateOf(false)
    /** Gain of the five equalizer bands, in dB; owned by the service. */
    private var eqGains by BridgeService.eqGains
    /** Name of the selected equalizer preset, or "Kustom". */
    private var eqPreset by BridgeService.eqPreset
    private var pendingDevice: RaopDevice? = null
    private lateinit var discovery: RaopDiscovery

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
            if (grants[Manifest.permission.RECORD_AUDIO] == true) {
                requestProjection()
            } else {
                message = getString(R.string.status_permission_denied)
            }
        }

    private val projectionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val device = pendingDevice
            pendingDevice = null
            if (result.resultCode != RESULT_OK || result.data == null || device == null) {
                message = getString(R.string.status_projection_denied)
                return@registerForActivityResult
            }
            startBridge(device, result.resultCode, result.data!!)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        discovery = RaopDiscovery(
            context = this,
            // NSD calls back on its own thread; Compose state belongs to the main thread.
            onFound = { device ->
                runOnUiThread {
                    if (devices.none { it.name == device.name && it.host == device.host }) {
                        devices.add(device)
                    }
                }
            },
            onLost = { device ->
                runOnUiThread { devices.removeAll { it.name == device.name && it.host == device.host } }
            },
        )
        discovery.start()

        // The equalizer settings survive a restart of the app.
        BridgeService.loadEqualizerGains(this)?.let { saved ->
            setEqualizerGains(saved, persist = false)
        }

        setContent {
            AirNgePlayTheme {
                BridgeScreen(
                    devices = devices,
                    message = message,
                    connected = connected,
                    volumeKeysEnabled = volumeKeysEnabled,
                    eqGains = eqGains,
                    eqPreset = eqPreset,
                    onDeviceClick = ::onDeviceClick,
                    onStop = ::stopBridge,
                    onVolumeChange = ::setVolume,
                    onEnableVolumeKeys = {
                        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    },
                    onPresetSelected = ::onPresetSelected,
                    onGainChange = ::onGainChanged,
                    onGainChangeFinished = ::saveEqualizerGains,
                    onResetEqualizer = ::onResetEqualizer,
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // The user may come back from the accessibility settings.
        val enabled = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ).orEmpty()
        volumeKeysEnabled = enabled.contains("$packageName/") &&
            enabled.contains(VolumeKeyService::class.java.simpleName)
    }

    private fun setVolume(step: Int) {
        val bridge = BridgeService.active
        if (bridge != null) bridge.setBoseVolume(step) else BridgeService.volumeStep.intValue = step
    }

    /** Applies a preset or a slider position to the equalizer. */
    private fun setEqualizerGains(gains: FloatArray, persist: Boolean = true) {
        BridgeService.eqGains.value = gains
        BridgeService.eqPreset.value = Equalizer.presetFor(gains)?.name
            ?: getString(R.string.eq_preset_custom)
        BridgeService.equalizer.setGains(gains)
        if (persist) saveEqualizerGains()
    }

    private fun saveEqualizerGains() {
        BridgeService.saveEqualizerGains(this, BridgeService.eqGains.value)
    }

    private fun onPresetSelected(preset: Equalizer.Preset) {
        setEqualizerGains(preset.gains.copyOf())
    }

    private fun onGainChanged(index: Int, gain: Float) {
        val gains = BridgeService.eqGains.value.copyOf()
        gains[index] = gain
        // The sound follows the slider, the file is only written when it is released.
        setEqualizerGains(gains, persist = false)
    }

    private fun onResetEqualizer() {
        setEqualizerGains(Equalizer.NORMAL_GAINS.copyOf())
    }

    override fun onDestroy() {
        discovery.stop()
        super.onDestroy()
    }

    private fun onDeviceClick(device: RaopDevice) {
        if (connected != null) return
        pendingDevice = device

        val missing = buildList {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                add(Manifest.permission.RECORD_AUDIO)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (missing.isEmpty()) {
            requestProjection()
        } else {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun requestProjection() {
        val manager = getSystemService(MediaProjectionManager::class.java)
        projectionLauncher.launch(manager.createScreenCaptureIntent())
    }

    private fun startBridge(device: RaopDevice, resultCode: Int, resultData: Intent) {
        val intent = Intent(this, BridgeService::class.java)
            .putExtra(BridgeService.EXTRA_HOST, device.host)
            .putExtra(BridgeService.EXTRA_PORT, device.port)
            .putExtra(BridgeService.EXTRA_RESULT_CODE, resultCode)
            .putExtra(BridgeService.EXTRA_RESULT_DATA, resultData)
        ContextCompat.startForegroundService(this, intent)
        connected = device
        message = null
    }

    private fun stopBridge() {
        startService(Intent(this, BridgeService::class.java).setAction(BridgeService.ACTION_STOP))
        connected = null
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BridgeScreen(
    devices: List<RaopDevice>,
    message: String?,
    connected: RaopDevice?,
    volumeKeysEnabled: Boolean,
    eqGains: FloatArray,
    eqPreset: String,
    onDeviceClick: (RaopDevice) -> Unit,
    onStop: () -> Unit,
    onVolumeChange: (Int) -> Unit,
    onEnableVolumeKeys: () -> Unit,
    onPresetSelected: (Equalizer.Preset) -> Unit,
    onGainChange: (Int, Float) -> Unit,
    onGainChangeFinished: () -> Unit,
    onResetEqualizer: () -> Unit,
) {
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            LargeTopAppBar(
                title = { Text(stringResource(R.string.screen_title)) },
                scrollBehavior = scrollBehavior,
            )
        },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = 16.dp,
                end = 16.dp,
                top = innerPadding.calculateTopPadding(),
                bottom = innerPadding.calculateBottomPadding() + 24.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (message != null) {
                item {
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }

            if (connected != null) {
                item {
                    NowStreamingCard(
                        device = connected,
                        volumeKeysEnabled = volumeKeysEnabled,
                        onStop = onStop,
                        onVolumeChange = onVolumeChange,
                        onEnableVolumeKeys = onEnableVolumeKeys,
                    )
                }
            }

            item {
                EqualizerCard(
                    gains = eqGains,
                    preset = eqPreset,
                    onPresetSelected = onPresetSelected,
                    onGainChange = onGainChange,
                    onGainChangeFinished = onGainChangeFinished,
                    onReset = onResetEqualizer,
                )
            }

            item {
                Text(
                    text = stringResource(R.string.section_speakers),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(start = 4.dp, top = 8.dp),
                )
            }

            if (devices.isEmpty()) {
                item { SearchingState() }
            } else {
                item {
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        ),
                    ) {
                        devices.forEachIndexed { index, device ->
                            if (index > 0) HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                            DeviceRow(
                                device = device,
                                isActive = device == connected,
                                enabled = connected == null,
                                onClick = { onDeviceClick(device) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun NowStreamingCard(
    device: RaopDevice,
    volumeKeysEnabled: Boolean,
    onStop: () -> Unit,
    onVolumeChange: (Int) -> Unit,
    onEnableVolumeKeys: () -> Unit,
) {
    val volume = BridgeService.volumeStep.intValue
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        ),
        shape = MaterialTheme.shapes.extraLarge,
    ) {
        Column(Modifier.padding(20.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconBadge(
                    icon = R.drawable.ic_speaker,
                    container = MaterialTheme.colorScheme.primary,
                    content = MaterialTheme.colorScheme.onPrimary,
                )
                Column(
                    Modifier
                        .padding(start = 16.dp)
                        .weight(1f),
                ) {
                    Text(
                        text = stringResource(R.string.label_streaming_to),
                        style = MaterialTheme.typography.labelLarge,
                    )
                    Text(
                        text = device.name,
                        style = MaterialTheme.typography.titleLarge,
                    )
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(top = 20.dp),
            ) {
                IconButton(onClick = { onVolumeChange(volume - 1) }) {
                    Icon(
                        painterResource(R.drawable.ic_volume_down),
                        contentDescription = stringResource(R.string.action_volume_down_description),
                    )
                }
                Slider(
                    value = volume.toFloat(),
                    onValueChange = { onVolumeChange(it.roundToInt()) },
                    valueRange = 0f..RaopSender.VOLUME_STEPS.toFloat(),
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = { onVolumeChange(volume + 1) }) {
                    Icon(
                        painterResource(R.drawable.ic_volume_up),
                        contentDescription = stringResource(R.string.action_volume_up_description),
                    )
                }
            }
            Text(
                text = stringResource(R.string.volume_label, volume, RaopSender.VOLUME_STEPS),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.align(Alignment.CenterHorizontally),
            )

            if (!volumeKeysEnabled) {
                TextButton(
                    onClick = onEnableVolumeKeys,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 12.dp),
                ) {
                    Text(stringResource(R.string.action_enable_volume_keys), maxLines = 1)
                }
            }
            FilledTonalButton(
                onClick = onStop,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = if (volumeKeysEnabled) 16.dp else 4.dp),
            ) {
                Text(stringResource(R.string.action_stop), maxLines = 1)
            }
        }
    }
}

/**
 * The equalizer card: a row of presets and one slider per band.
 */
@Composable
private fun EqualizerCard(
    gains: FloatArray,
    preset: String,
    onPresetSelected: (Equalizer.Preset) -> Unit,
    onGainChange: (Int, Float) -> Unit,
    onGainChangeFinished: () -> Unit,
    onReset: () -> Unit,
) {
    val isCustom = Equalizer.presetFor(gains) == null
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
    ) {
        var expanded by rememberSaveable { mutableStateOf(false) }
        val chevronRotation by animateFloatAsState(if (expanded) 180f else 0f, label = "chevron")
        // Collapsed header: tap anywhere on it to open or close the sliders.
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .clickable { expanded = !expanded }
                .padding(start = 20.dp, end = 12.dp, top = 16.dp, bottom = 16.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.section_equalizer),
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    text = preset,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            Icon(
                painterResource(R.drawable.ic_chevron_down),
                contentDescription = stringResource(
                    if (expanded) R.string.action_collapse_equalizer else R.string.action_expand_equalizer
                ),
                modifier = Modifier
                    .padding(8.dp)
                    .rotate(chevronRotation),
            )
        }

        AnimatedVisibility(visible = expanded) {
            Column(Modifier.padding(start = 20.dp, end = 20.dp, bottom = 20.dp)) {
                TextButton(
                    onClick = onReset,
                    modifier = Modifier.align(Alignment.End),
                ) {
                    Text(stringResource(R.string.action_reset))
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Equalizer.PRESETS.forEach { option ->
                        FilterChip(
                            selected = option.name == preset,
                            onClick = { onPresetSelected(option) },
                            label = { Text(option.name) },
                        )
                    }
                    if (isCustom) {
                        FilterChip(
                            selected = true,
                            onClick = {},
                            label = { Text(stringResource(R.string.eq_preset_custom)) },
                        )
                    }
                }

                Text(
                    text = stringResource(R.string.eq_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 12.dp),
                )

                Equalizer.FREQUENCIES.indices.forEach { index ->
                    BandSlider(
                        label = stringResource(BAND_LABELS[index].first),
                        hint = stringResource(BAND_LABELS[index].second),
                        gain = gains[index],
                        onGainChange = { onGainChange(index, it) },
                        onGainChangeFinished = onGainChangeFinished,
                    )
                }
            }
        }
    }
}

/** One band of the equalizer: the frequency, the gain and the slider itself. */
@Composable
private fun BandSlider(
    label: String,
    hint: String,
    gain: Float,
    onGainChange: (Float) -> Unit,
    onGainChangeFinished: () -> Unit,
) {
    Column(Modifier.padding(top = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = label,
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = gainLabel(gain),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        Text(
            text = hint,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Slider(
            value = gain,
            onValueChange = { onGainChange(it.roundToInt().toFloat()) },
            onValueChangeFinished = onGainChangeFinished,
            // No `steps`: the tick dots clutter the track; onValueChange already snaps to 1 dB.
            valueRange = Equalizer.MIN_GAIN_DB..Equalizer.MAX_GAIN_DB,
        )
        // Scale under the slider so the direction (cut vs boost) is obvious.
        Row(Modifier.fillMaxWidth()) {
            listOf(Equalizer.MIN_GAIN_DB, 0f, Equalizer.MAX_GAIN_DB).forEachIndexed { i, db ->
                Text(
                    text = gainLabel(db),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = when (i) {
                        0 -> TextAlign.Start
                        1 -> TextAlign.Center
                        else -> TextAlign.End
                    },
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

/** "+3 dB", "-5 dB", and a plain "0 dB" for the flat position. */
@Composable
private fun gainLabel(db: Float): String {
    val rounded = db.roundToInt()
    return if (rounded == 0) stringResource(R.string.eq_gain_zero) else stringResource(R.string.eq_gain_value, rounded)
}

@Composable
private fun DeviceRow(    device: RaopDevice,
    isActive: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    ListItem(
        headlineContent = { Text(device.name) },
        supportingContent = { Text(device.host) },
        leadingContent = {
            IconBadge(
                icon = R.drawable.ic_speaker,
                container = MaterialTheme.colorScheme.secondaryContainer,
                content = MaterialTheme.colorScheme.onSecondaryContainer,
            )
        },
        trailingContent = if (isActive) {
            {
                Text(
                    text = stringResource(R.string.label_active),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        } else {
            null
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.clickable(enabled = enabled, onClick = onClick),
    )
}

@Composable
private fun SearchingState() {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 48.dp, horizontal = 24.dp),
    ) {
        IconBadge(
            icon = R.drawable.ic_wifi_find,
            container = MaterialTheme.colorScheme.surfaceContainerHigh,
            content = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = stringResource(R.string.status_searching),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(top = 16.dp),
        )
        Text(
            text = stringResource(R.string.status_no_speakers),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 4.dp),
        )
        LinearProgressIndicator(
            modifier = Modifier
                .padding(top = 24.dp)
                .width(120.dp),
        )
    }
}

@Composable
private fun IconBadge(icon: Int, container: Color, content: Color) {
    Surface(shape = CircleShape, color = container, contentColor = content) {
        Icon(
            painterResource(icon),
            contentDescription = null,
            modifier = Modifier
                .padding(10.dp)
                .size(24.dp),
        )
    }
}

/**
 * Labels of the five equalizer bands; the order has to match
 * [Equalizer.FREQUENCIES].
 */
private val BAND_LABELS = listOf(
    R.string.eq_band_60_name to R.string.eq_band_60_hint,
    R.string.eq_band_230_name to R.string.eq_band_230_hint,
    R.string.eq_band_910_name to R.string.eq_band_910_hint,
    R.string.eq_band_3600_name to R.string.eq_band_3600_hint,
    R.string.eq_band_14000_name to R.string.eq_band_14000_hint,
)
