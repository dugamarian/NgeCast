package com.example.airngeplay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.BitmapFactory
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaMetadata
import android.media.VolumeProvider
import android.media.projection.MediaProjection
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.compose.runtime.mutableIntStateOf
import androidx.core.content.ContextCompat
import androidx.compose.runtime.mutableStateOf
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Foreground service that captures the system playback audio and forwards it to an
 * AirPlay receiver.
 *
 * The capture uses the regular playback capture API: an [AudioRecord] bound to the
 * [MediaProjection] through an [AudioPlaybackCaptureConfiguration]. Only the usages
 * we care about are matched, so notifications and ringtones stay out of the stream.
 */
class BridgeService : Service() {

    private val running = AtomicBoolean(false)

    @Volatile
    private var sender: RaopSender? = null
    private var audioRecord: AudioRecord? = null
    private var projection: MediaProjection? = null
    private var mediaSession: MediaSession? = null
    private var volumeProvider: VolumeProvider? = null
    private var targetName = ""
    private val mainHandler = Handler(Looper.getMainLooper())
    private var savedMusicVolume = -1

    /** RTSP calls block, and volume callbacks arrive on the main thread. */
    private val volumeExecutor = Executors.newSingleThreadExecutor()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_VOLUME_UP -> {
                adjustBoseVolume(+1)
                return START_NOT_STICKY
            }
            ACTION_VOLUME_DOWN -> {
                adjustBoseVolume(-1)
                return START_NOT_STICKY
            }
        }
        if (running.get()) return START_NOT_STICKY

        val host = intent?.getStringExtra(EXTRA_HOST)
        val port = intent?.getIntExtra(EXTRA_PORT, RaopSender.DEFAULT_PORT) ?: RaopSender.DEFAULT_PORT
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        @Suppress("DEPRECATION")
        val resultData = intent?.getParcelableExtra(EXTRA_RESULT_DATA) as? Intent

        if (host == null || resultData == null) {
            Log.w(TAG, "Started without a target or without projection consent")
            stopSelf()
            return START_NOT_STICKY
        }

        return try {
            // Android 14 requires the foreground service to be up before the projection
            // is handed out, so this has to come first.
            targetName = target.value?.name ?: host
            createMediaSession()
            startForeground(
                NOTIFICATION_ID,
                buildNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
            )
            startBridge(host, port, resultCode, resultData)
            START_NOT_STICKY
        } catch (t: Throwable) {
            Log.e(TAG, "Could not start the bridge", t)
            stopSelf()
            START_NOT_STICKY
        }
    }

    override fun onDestroy() {
        running.set(false)
        if (active === this) active = null
        target.value = null
        mainHandler.removeCallbacksAndMessages(null)
        VolumeKeyService.instance?.hidePanel()
        mediaSession?.release()
        mediaSession = null
        if (phoneVolumeReceiverRegistered) {
            unregisterReceiver(phoneVolumeReceiver)
            phoneVolumeReceiverRegistered = false
        }
        if (savedMusicVolume >= 0) {
            val audio = getSystemService(AudioManager::class.java)
            audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, savedMusicVolume, 0)
        }
        volumeExecutor.shutdown()
        runCatching { audioRecord?.stop() }
        runCatching { audioRecord?.release() }
        audioRecord = null
        runCatching { projection?.stop() }
        projection = null

        // The teardown waits for the receiver, so it must not block the main thread.
        val sender = this.sender
        this.sender = null
        if (sender != null) {
            Thread({ runCatching { sender.stop() } }, "raop-teardown").start()
        }
        super.onDestroy()
    }

    private fun startBridge(host: String, port: Int, resultCode: Int, resultData: Intent) {
        val manager = getSystemService(MediaProjectionManager::class.java)
        val mediaProjection = manager.getMediaProjection(resultCode, resultData)
            ?: error("The projection consent could not be redeemed")
        projection = mediaProjection

        mediaProjection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                Log.i(TAG, "The media projection was revoked")
                stopSelf()
            }
        }, Handler(Looper.getMainLooper()))

        val audioFormat = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(RaopSender.SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()

        val captureConfiguration = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()

        val minBuffer = AudioRecord.getMinBufferSize(
            RaopSender.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_STEREO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val bufferSize = maxOf(minBuffer, RaopSender.PAYLOAD_BYTES * 4)

        val record = AudioRecord.Builder()
            .setAudioFormat(audioFormat)
            .setBufferSizeInBytes(bufferSize)
            .setAudioPlaybackCaptureConfig(captureConfiguration)
            .build()
        check(record.state == AudioRecord.STATE_INITIALIZED) { "The audio record could not be created" }
        audioRecord = record

        running.set(true)
        // The RTSP handshake is network I/O, which Android forbids on the main thread.
        Thread({
            val raop = RaopSender(host, port) { message -> Log.i(TAG, message) }
            try {
                raop.start()
            } catch (e: Exception) {
                Log.e(TAG, "The receiver refused the session", e)
                stopSelf()
                return@Thread
            }
            sender = raop
            active = this
            raop.setVolume(volumeStep.intValue)
            equalizer.setGains(eqGains.value)
            mainHandler.post { if (running.get()) mutePhoneSpeaker() }
            // The service may have been stopped while the handshake was running.
            if (!running.get()) {
                runCatching { raop.stop() }
                return@Thread
            }
            captureLoop(record, raop, bufferSize)
        }, "audio-capture").start()
    }

    /**
     * Reads the capture buffer and hands whole 352 frame chunks to the sender.
     *
     * The read is blocking, so the loop is paced by the capture itself.
     */
    private fun captureLoop(record: AudioRecord, raop: RaopSender, bufferSize: Int) {
        val readBuffer = ByteArray(bufferSize)
        val chunk = ByteArray(RaopSender.PAYLOAD_BYTES)
        var filled = 0
        try {
            record.startRecording()
            while (running.get()) {
                val read = record.read(readBuffer, 0, readBuffer.size)
                if (read < 0) {
                    Log.w(TAG, "The audio record failed with $read")
                    break
                }
                if (read == 0) {
                    Thread.sleep(10)
                    continue
                }
                var offset = 0
                while (offset < read && running.get()) {
                    val take = minOf(RaopSender.PAYLOAD_BYTES - filled, read - offset)
                    System.arraycopy(readBuffer, offset, chunk, filled, take)
                    filled += take
                    offset += take
                    if (filled == RaopSender.PAYLOAD_BYTES) {
                        equalizer.process(chunk)
                        raop.send(chunk)
                        filled = 0
                    }
                }
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            Log.e(TAG, "The capture loop failed", e)
        } finally {
            stopSelf()
        }
    }

    /**
     * The media session drives three things: the hardware volume keys when no app
     * grabs them (remote playback), the Material You media card in the notification
     * shade (metadata + custom actions), and the output shown in the volume panel.
     */
    private fun createMediaSession() {
        val provider = object : VolumeProvider(
            VOLUME_CONTROL_ABSOLUTE,
            RaopSender.VOLUME_STEPS,
            volumeStep.intValue,
        ) {
            override fun onSetVolumeTo(volume: Int) = setBoseVolume(volume)
            override fun onAdjustVolume(direction: Int) = adjustBoseVolume(direction)
        }
        volumeProvider = provider
        mediaSession = MediaSession(this, TAG).apply {
            setPlaybackToRemote(provider)
            setCallback(object : MediaSession.Callback() {
                override fun onCustomAction(action: String, extras: android.os.Bundle?) {
                    when (action) {
                        ACTION_VOLUME_DOWN -> adjustBoseVolume(-1)
                        ACTION_VOLUME_UP -> adjustBoseVolume(+1)
                        ACTION_STOP -> stopSelf()
                    }
                }

                override fun onStop() = stopSelf()
            }, mainHandler)
            setPlaybackState(
                PlaybackState.Builder()
                    .setState(PlaybackState.STATE_PLAYING, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1f)
                    .setActions(PlaybackState.ACTION_STOP)
                    .addCustomAction(customAction(ACTION_VOLUME_DOWN, R.string.action_volume_down_description, R.drawable.ic_action_volume_down))
                    .addCustomAction(customAction(ACTION_VOLUME_UP, R.string.action_volume_up_description, R.drawable.ic_action_volume_up))
                    .addCustomAction(customAction(ACTION_STOP, R.string.action_stop, R.drawable.ic_action_stop))
                    .build()
            )
            isActive = true
        }
        updateMetadata()
    }

    private fun customAction(action: String, label: Int, icon: Int) =
        PlaybackState.CustomAction.Builder(action, getString(label), icon).build()

    /** Title, subtitle and artwork of the media card. */
    private fun updateMetadata() {
        mediaSession?.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, targetName)
                .putString(
                    MediaMetadata.METADATA_KEY_ARTIST,
                    getString(R.string.volume_label, volumeStep.intValue, RaopSender.VOLUME_STEPS),
                )
                .putBitmap(MediaMetadata.METADATA_KEY_ART, artwork)
                .build()
        )
    }

    private val artwork by lazy { BitmapFactory.decodeResource(resources, R.drawable.artwork) }

    /**
     * Playback capture taps the mix before the phone's volume is applied, so the phone
     * speaker can go silent while the Bose keeps playing. Restored on stop.
     */
    private fun mutePhoneSpeaker() {
        val audio = getSystemService(AudioManager::class.java)
        savedMusicVolume = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        parkPhoneVolume(audio)
        // System broadcasts still reach a not-exported receiver.
        ContextCompat.registerReceiver(
            this,
            phoneVolumeReceiver,
            IntentFilter().apply {
                addAction(VOLUME_CHANGED_ACTION)
                addAction(STREAM_MUTE_CHANGED_ACTION)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        phoneVolumeReceiverRegistered = true
    }

    /**
     * Fallback for the volume keys when the accessibility filter never sees them (MIUI
     * hands them straight to the foreground app, e.g. YouTube Music, which adjusts the
     * phone's music volume). The phone is parked muted at [PHONE_BASELINE_INDEX]: a key
     * press moves the index and/or unmutes, which becomes one step on the speaker, and
     * the phone is parked again. Our own parking only re-mutes, so it never loops.
     */
    private val phoneVolumeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val stream = intent.getIntExtra(EXTRA_VOLUME_STREAM_TYPE, -1)
            if (stream != AudioManager.STREAM_MUSIC) return
            // Read the new index from the broadcast: getStreamVolume() reports 0 for a
            // muted stream, which would look like a volume-down press and loop forever.
            val index = if (intent.action == VOLUME_CHANGED_ACTION) {
                intent.getIntExtra(EXTRA_VOLUME_STREAM_VALUE, PHONE_BASELINE_INDEX)
            } else {
                PHONE_BASELINE_INDEX
            }
            if (index != PHONE_BASELINE_INDEX) {
                adjustBoseVolume(if (index > PHONE_BASELINE_INDEX) +1 else -1)
            }
            // Our own parking only ever writes the baseline or re-mutes, so it settles.
            parkPhoneVolume(getSystemService(AudioManager::class.java), index)
        }
    }

    /**
     * Index 1 keeps room below it so volume-down still registers; the mute keeps the
     * phone speaker silent. Playback capture taps the mix before either is applied.
     */
    private fun parkPhoneVolume(
        audio: AudioManager,
        index: Int = audio.getStreamVolume(AudioManager.STREAM_MUSIC),
    ) {
        if (index != PHONE_BASELINE_INDEX) {
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, PHONE_BASELINE_INDEX, 0)
        }
        if (!audio.isStreamMute(AudioManager.STREAM_MUSIC)) {
            audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0)
        }
    }
    private var phoneVolumeReceiverRegistered = false

    /** Hardware keys and notification buttons: also drop the volume panel down. */
    fun adjustBoseVolume(direction: Int) {
        setBoseVolume(volumeStep.intValue + direction)
        mainHandler.post { VolumeKeyService.instance?.showPanel() }
    }

    /**
     * Single entry point for every volume control (keys, slider, notification): updates
     * the shared state, the media card and the speaker.
     */
    fun setBoseVolume(step: Int) {
        val clamped = step.coerceIn(0, RaopSender.VOLUME_STEPS)
        volumeStep.intValue = clamped
        mainHandler.post {
            volumeProvider?.currentVolume = clamped
            updateMetadata()
        }
        runCatching { volumeExecutor.execute { sender?.setVolume(clamped) } }
    }

    /**
     * A media style notification: Android 13+ renders it as the Material You player
     * card from the session (artwork, title, custom actions); older versions use the
     * actions below.
     */
    private fun buildNotification(): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            )
        )

        fun action(requestCode: Int, action: String, label: Int, icon: Int) = Notification.Action.Builder(
            Icon.createWithResource(this, icon),
            getString(label),
            PendingIntent.getService(
                this,
                requestCode,
                Intent(this, BridgeService::class.java).setAction(action),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            ),
        ).build()

        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )

        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(targetName)
            .setContentText(getString(R.string.notification_title))
            .setLargeIcon(artwork)
            .setContentIntent(openApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .addAction(action(1, ACTION_VOLUME_DOWN, R.string.action_volume_down_description, R.drawable.ic_action_volume_down))
            .addAction(action(2, ACTION_VOLUME_UP, R.string.action_volume_up_description, R.drawable.ic_action_volume_up))
            .addAction(action(0, ACTION_STOP, R.string.action_stop, R.drawable.ic_action_stop))
            .setStyle(
                Notification.MediaStyle()
                    .setMediaSession(mediaSession?.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
            )
            .build()
    }

    companion object {
        private const val TAG = "AirNgePlay"

        const val ACTION_STOP = "com.example.airngeplay.action.STOP"
        const val ACTION_VOLUME_UP = "com.example.airngeplay.action.VOLUME_UP"
        const val ACTION_VOLUME_DOWN = "com.example.airngeplay.action.VOLUME_DOWN"

        /** The running bridge, for the accessibility key filter and the UI. */
        @Volatile
        var active: BridgeService? = null
            private set

        /** Speaker being streamed to; set by the UI on start, cleared when the bridge ends. */
        val target = mutableStateOf<RaopDevice?>(null)

        /** Speaker volume, 0..[RaopSender.VOLUME_STEPS]; survives between sessions. */
        val volumeStep = mutableIntStateOf(RaopSender.INITIAL_VOLUME_STEP)

        /**
         * The equalizer, shared by the UI and the capture thread.
         *
         * It lives in the companion because the equalizer card is always visible, so
         * the settings have to be changeable while nothing is being streamed.
         */
        val equalizer = Equalizer(RaopSender.SAMPLE_RATE)

        /** Gain of the five bands in dB; survives between sessions. */
        val eqGains = mutableStateOf(Equalizer.NORMAL_GAINS)

        /** Name of the selected preset, or "Kustom" once a slider moved. */
        val eqPreset = mutableStateOf(Equalizer.PRESETS.first().name)

        const val EXTRA_HOST = "com.example.airngeplay.extra.HOST"
        const val EXTRA_PORT = "com.example.airngeplay.extra.PORT"
        const val EXTRA_RESULT_CODE = "com.example.airngeplay.extra.RESULT_CODE"
        const val EXTRA_RESULT_DATA = "com.example.airngeplay.extra.RESULT_DATA"

        private const val PREFS_NAME = "airngeplay"
        private const val PREF_EQ_GAINS = "eq_gains"

        /** Reads the equalizer settings the UI stored earlier. */
        fun loadEqualizerGains(context: Context): FloatArray? {
            val stored = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(PREF_EQ_GAINS, null)
                ?: return null
            return stored.split(',')
                .mapNotNull { it.toFloatOrNull() }
                .toFloatArray()
                .takeIf { it.size == Equalizer.FREQUENCIES.size }
        }

        /** Stores the equalizer settings so they survive a restart of the app. */
        fun saveEqualizerGains(context: Context, gains: FloatArray) {
            val stored = gains.joinToString(",") { it.toString() }
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(PREF_EQ_GAINS, stored)
                .apply()
        }

        private const val CHANNEL_ID = "airplay_bridge"
        private const val NOTIFICATION_ID = 1

        /**
         * Lowest non-zero music index, kept muted while streaming: leaves room below it so
         * a volume-down press still registers as a change.
         */
        private const val PHONE_BASELINE_INDEX = 1

        // Hidden-API broadcast that AudioService has sent for every volume change since
        // Android 1.x; there is no public replacement for observing other apps' key presses.
        private const val VOLUME_CHANGED_ACTION = "android.media.VOLUME_CHANGED_ACTION"
        private const val EXTRA_VOLUME_STREAM_TYPE = "android.media.EXTRA_VOLUME_STREAM_TYPE"
        private const val STREAM_MUTE_CHANGED_ACTION = "android.media.STREAM_MUTE_CHANGED_ACTION"
        private const val EXTRA_VOLUME_STREAM_VALUE = "android.media.EXTRA_VOLUME_STREAM_VALUE"
    }
}
