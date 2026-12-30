package com.airplay.tv

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.Surface
import androidx.core.app.NotificationCompat
import com.airplay.tv.media.H264Decoder
import com.airplay.tv.ui.MainActivity
import io.github.jqssun.airplay.bridge.NativeBridge
import io.github.jqssun.airplay.bridge.RaopCallbackHandler
import io.github.jqssun.airplay.bridge.LogListener
import io.github.jqssun.airplay.discovery.NsdServiceManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.NetworkInterface
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

class AirPlayServerService : Service(), RaopCallbackHandler, LogListener {

    private val tag = "AirPlayServerService"
    private val binder = LocalBinder()
    private val decoderLock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val volumeUpdatePending = AtomicBoolean(false)
    @Volatile private var lastRequestedVolume: Float = Float.NaN

    private var nsdManager: NsdServiceManager? = null
    @Volatile private var nativeHandle: Long = 0L
    @Volatile private var videoDecoder: H264Decoder? = null
    @Volatile private var currentSurface: Surface? = null
    @Volatile private var lastVideoWidth: Int = 1920
    @Volatile private var lastVideoHeight: Int = 1080
    @Volatile private var displayFps: Int = 60

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private val _serverState = MutableStateFlow(ServerState.STOPPED)
    val serverState: StateFlow<ServerState> = _serverState.asStateFlow()

    private val _connectedDeviceName = MutableStateFlow<String?>(null)
    val connectedDeviceName: StateFlow<String?> = _connectedDeviceName.asStateFlow()

    private val _pinCode = MutableStateFlow<String?>(null)
    val pinCode: StateFlow<String?> = _pinCode.asStateFlow()

    var deviceName: String = "BloomAir TV"
        private set

    enum class ServerState {
        STOPPED,
        LISTENING,
        STREAMING
    }

    inner class LocalBinder : Binder() {
        val service: AirPlayServerService
            get() = this@AirPlayServerService
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val name = intent?.getStringExtra(EXTRA_DEVICE_NAME) ?: deviceName
        startServer(name)
        return START_NOT_STICKY
    }

    override fun onCreate() {
        super.onCreate()
    }

    fun startServer(tvName: String = "BloomAir TV") {
        if (nativeHandle != 0L) return
        deviceName = tvName

        acquirePowerAndWifiLocks()

        startForeground(
            AirPlayApp.NOTIFICATION_ID,
            buildNotification("BloomAir Server Ready: $deviceName"),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0
        )

        nsdManager = NsdServiceManager(this).apply { acquireMulticastLock() }

        val hwAddr = getHwAddr()
        val keyFile = filesDir.resolve("airplay.pem").absolutePath

        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        NativeBridge.nativeSetDefaultStreamValues(
            audioManager.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull() ?: 0,
            audioManager.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)?.toIntOrNull() ?: 0
        )

        nativeHandle = NativeBridge.nativeInit(this, hwAddr, deviceName, keyFile, nohold = true, requirePin = false)
        if (nativeHandle == 0L) {
            Log.e(tag, "NativeBridge.nativeInit failed")
            _serverState.value = ServerState.STOPPED
            nsdManager?.release()
            nsdManager = null
            stopForeground(STOP_FOREGROUND_REMOVE)
            releasePowerAndWifiLocks()
            stopSelf()
            return
        }

        NativeBridge.nativeSetAudioEnabled(nativeHandle, true)
        NativeBridge.nativeSetCodecs(nativeHandle, alac = true, aac = true)
        NativeBridge.nativeSetH265Enabled(nativeHandle, false)

        // Match advertised AirPlay display capabilities to the TV panel instead of
        // leaving the native library at its default 30 fps cap.
        val (displayWidth, displayHeight, refreshFps) = queryTargetDisplayMode()
        displayFps = refreshFps
        lastVideoWidth = displayWidth
        lastVideoHeight = displayHeight
        NativeBridge.nativeSetDisplaySize(nativeHandle, displayWidth, displayHeight, refreshFps)
        NativeBridge.nativeSetPlist(nativeHandle, "maxFPS", refreshFps)
        Log.i(tag, "Configured AirPlay display target: ${displayWidth}x${displayHeight}@${refreshFps}Hz")

        // Configure and start native low-latency Oboe audio engine with 60ms jitter cushion
        NativeBridge.nativeServerAudioConfigure(
            nativeHandle,
            cushionMs = 60,
            percentilePct = 95,
            oboeBufferFrames = 0,
            forceSwAlac = false,
            realtimePriority = true,
            lowLatency = true,
            benchmarkLog = false
        )
        NativeBridge.nativeServerAudioStart(nativeHandle)

        val port = NativeBridge.nativeStart(nativeHandle, 7000)
        if (port <= 0) {
            Log.e(tag, "Native AirPlay server failed to start (port=$port)")
            stopServer()
            return
        }
        Log.i(tag, "AirPlay native cryptographic server started on port $port")

        val raopTxt = NativeBridge.nativeGetRaopTxtRecords(nativeHandle) ?: emptyMap()
        val airplayTxt = (NativeBridge.nativeGetAirplayTxtRecords(nativeHandle) ?: emptyMap()).toMutableMap().apply {
            // The native helper's template has a fixed example deviceid. Keep it aligned
            // with this receiver's unique RAOP identity or Apple senders may target a stale device.
            put("deviceid", hwAddr.joinToString(":") { "%02X".format(it) })
        }
        val raopServiceName = NativeBridge.nativeGetRaopServiceName(nativeHandle) ?: (getMacHex(hwAddr) + "@" + deviceName)

        nsdManager?.registerRaop(raopServiceName, port, raopTxt)
        nsdManager?.registerAirplay(deviceName, port, airplayTxt)

        // Ensure the hardware decoder is pre-warmed if the Activity already owns a valid surface
        // (for example, after Stop Receiver -> Start Receiver).
        synchronized(decoderLock) {
            ensureDecoderLocked()
        }

        _serverState.value = ServerState.LISTENING
        Log.i(tag, "BloomAir Service active for: $deviceName")
    }

    private fun queryTargetDisplayMode(): Triple<Int, Int, Int> {
        return try {
            val dm = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            val display = dm?.getDisplay(Display.DEFAULT_DISPLAY)
            val mode = display?.mode
            val rawW = mode?.physicalWidth ?: 1920
            val rawH = mode?.physicalHeight ?: 1080
            val rawFps = mode?.refreshRate?.roundToInt() ?: 60
            // Keep H.264 mirroring within 1080p60 bounds for broad TV hardware decoder support.
            val fps = rawFps.coerceIn(30, 60)
            val width = if (rawW > 0) minOf(rawW, 1920) else 1920
            val height = if (rawH > 0) minOf(rawH, 1080) else 1080
            Triple(width, height, fps)
        } catch (e: Exception) {
            Log.w(tag, "Failed to query display mode, defaulting to 1920x1080@60: ${e.message}")
            Triple(1920, 1080, 60)
        }
    }

    private fun getHwAddr(): ByteArray {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            for (nif in interfaces) {
                if (nif.isUp && (nif.name.startsWith("wlan") || nif.name.startsWith("eth"))) {
                    val mac = nif.hardwareAddress
                    if (mac != null && mac.size == 6 && !mac.all { it == 0.toByte() } &&
                        !(mac[0] == 0x02.toByte() && mac.drop(1).all { it == 0.toByte() })) return mac
                }
            }
        } catch (_: Exception) {}

        // Android restricts hardware-address access on many TV builds. Use a stable,
        // per-device locally administered address instead of a shared hardcoded identity.
        val androidId = Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID)
            ?: Build.FINGERPRINT
        val digest = MessageDigest.getInstance("SHA-256").digest(androidId.toByteArray(Charsets.UTF_8))
        return digest.copyOfRange(0, 6).also { it[0] = ((it[0].toInt() and 0xFC) or 0x02).toByte() }
    }

    private fun getMacHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02X".format(it) }

    fun attachSurface(surface: Surface) {
        val old: H264Decoder?
        synchronized(decoderLock) {
            old = videoDecoder
            videoDecoder = null
            currentSurface = surface
            // Pre-initialize the hardware decoder while idle (drain timer stays stopped
            // until frames flow, so idle CPU is 0%) to avoid a ~2s OMX cold-start backlog
            // when an Apple device connects.
            if (surface.isValid) {
                videoDecoder = H264Decoder(surface, displayFps).apply {
                    initialize(lastVideoWidth, lastVideoHeight)
                }
            }
        }
        old?.release()
    }

    fun detachSurface() {
        val old: H264Decoder?
        synchronized(decoderLock) {
            old = videoDecoder
            videoDecoder = null
            currentSurface = null
        }
        old?.release()
    }

    private fun ensureDecoderLocked(width: Int = lastVideoWidth, height: Int = lastVideoHeight): H264Decoder? {
        val existing = videoDecoder
        if (existing != null) return existing
        val surface = currentSurface?.takeIf { it.isValid } ?: return null
        return H264Decoder(surface, displayFps).also {
            it.initialize(width, height)
            videoDecoder = it
        }
    }

    private fun releaseDecoder() {
        val old: H264Decoder?
        synchronized(decoderLock) {
            old = videoDecoder
            videoDecoder = null
        }
        old?.release()
    }

    fun getFps(): Int = videoDecoder?.currentFps ?: 0

    fun stopServer() {
        nsdManager?.release()
        nsdManager = null

        val handle = nativeHandle
        nativeHandle = 0L
        if (handle != 0L) {
            NativeBridge.nativeServerAudioStop(handle)
            NativeBridge.nativeStop(handle)
            NativeBridge.nativeDestroy(handle)
        }

        releaseDecoder()
        mainHandler.removeCallbacksAndMessages(null)
        volumeUpdatePending.set(false)

        _serverState.value = ServerState.STOPPED
        _connectedDeviceName.value = null
        _pinCode.value = null

        stopForeground(STOP_FOREGROUND_REMOVE)
        releasePowerAndWifiLocks()
        stopSelf()
        Log.i(tag, "BloomAir Service stopped")
    }

    // --- RaopCallbackHandler Callbacks ---

    override fun onVideoData(data: ByteArray, ntpTimeNs: Long, isH265: Boolean) {
        val decoder = synchronized(decoderLock) {
            ensureDecoderLocked()
        }
        decoder?.decodeNalUnit(data, 0, data.size, ntpTimeNs / 1000, isH265)
    }

    override fun onAudioFormat(ct: Int, spf: Int, usingScreen: Boolean) {
        Log.i(tag, "onAudioFormat: ct=$ct, spf=$spf, usingScreen=$usingScreen")
        val handle = nativeHandle
        if (handle != 0L) {
            NativeBridge.nativeServerAudioStart(handle)
            NativeBridge.nativeServerAudioFormat(handle, ct, spf)
        }
    }

    override fun onVideoSize(srcW: Float, srcH: Float, w: Float, h: Float) {
        Log.i(tag, "onVideoSize: src=${srcW}x${srcH} target=${w}x${h}")
        val width = if (w > 0) w.toInt() else 1920
        val height = if (h > 0) h.toInt() else 1080
        lastVideoWidth = width
        lastVideoHeight = height
        synchronized(decoderLock) {
            val decoder = ensureDecoderLocked(width, height)
            decoder?.initialize(width, height)
        }
    }

    override fun onVolumeChange(volume: Float) {
        // Offload AudioManager binder IPC from the native audio thread and coalesce rapid updates.
        lastRequestedVolume = volume
        if (volumeUpdatePending.compareAndSet(false, true)) {
            mainHandler.post {
                volumeUpdatePending.set(false)
                val vol = lastRequestedVolume
                if (!vol.isNaN()) applySystemVolume(vol)
            }
        }
    }

    private fun applySystemVolume(volume: Float) {
        try {
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val linearVol = if (volume <= -144.0f) 0.0f
            else if (volume <= 0.0f && volume >= -30.0f) Math.pow(10.0, volume / 30.0).toFloat()
            else volume.coerceIn(0.0f, 1.0f)
            val targetVol = (linearVol * maxVol).toInt().coerceIn(0, maxVol)
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, targetVol, 0)
        } catch (e: Exception) {
            Log.w(tag, "Failed to adjust volume: ${e.message}")
        }
    }

    override fun onClientVolume(): Float = 1.0f

    override fun onAudioTeardown() {
        Log.i(tag, "onAudioTeardown")
        if (nativeHandle != 0L) {
            NativeBridge.nativeServerAudioStop(nativeHandle)
        }
    }

    override fun onConnectionInit() {
        Log.i(tag, "onConnectionInit - Apple device connected!")
        acquireWakeLock()
        _serverState.value = ServerState.STREAMING
        _connectedDeviceName.value = "Apple Device"
        _pinCode.value = null
    }

    override fun onConnectionDestroy() {
        Log.i(tag, "onConnectionDestroy - Session ended")
        val handle = nativeHandle
        if (handle != 0L) {
            NativeBridge.nativeServerAudioStop(handle)
        }
        // Keep the codec warm so reconnects avoid a ~2s OMX cold start; just stop draining.
        videoDecoder?.stopDraining()
        releaseWakeLock()
        _serverState.value = ServerState.LISTENING
        _connectedDeviceName.value = null
        _pinCode.value = null
    }

    override fun onConnectionReset(reason: Int) {
        Log.i(tag, "onConnectionReset: $reason")
        val handle = nativeHandle
        if (handle != 0L) {
            NativeBridge.nativeServerAudioStop(handle)
        }
        videoDecoder?.stopDraining()
        releaseWakeLock()
        _serverState.value = ServerState.LISTENING
        _connectedDeviceName.value = null
        _pinCode.value = null
    }

    override fun onDisplayPin(pin: String) {
        Log.i(tag, "Pairing PIN required: $pin")
        _pinCode.value = pin
    }

    override fun onMetadata(data: ByteArray) {}
    override fun onCoverArt(data: ByteArray) {}
    override fun onProgress(start: Long, curr: Long, end: Long) {}
    override fun onDacpId(dacpId: String, activeRemote: String) {}

    override fun onMirrorRunning(running: Boolean) {
        Log.i(tag, "onMirrorRunning: $running")
        if (running) {
            acquireWakeLock()
        } else {
            videoDecoder?.stopDraining()
            releaseWakeLock()
        }
        _serverState.value = if (running) ServerState.STREAMING else ServerState.LISTENING
    }

    override fun onVideoPlay(location: String, startPositionSeconds: Float) {}
    override fun onVideoScrub(positionSeconds: Float) {}
    override fun onVideoRate(rate: Float) {}
    override fun onVideoStop() {}
    override fun onVideoSessionPoll() {}
    override fun onLog(msg: String) {
        Log.d(tag, "[Native] $msg")
    }

    private fun buildNotification(text: String): Notification {
        val launchIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this, 0, launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, AirPlayApp.CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setSmallIcon(R.mipmap.ic_bloomair_launcher)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun acquireWakeLock() {
        synchronized(this) {
            val existing = wakeLock
            if (existing == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BloomAir:WakeLock").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            } else if (!existing.isHeld) {
                existing.acquire()
            }
        }
    }

    private fun releaseWakeLock() {
        synchronized(this) {
            wakeLock?.let {
                try {
                    if (it.isHeld) it.release()
                } catch (_: Exception) {}
            }
        }
    }

    private fun acquirePowerAndWifiLocks() {
        if (wifiLock == null) {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val lockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm.createWifiLock(lockMode, "BloomAir:LowLatencyWifiLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releasePowerAndWifiLocks() {
        releaseWakeLock()
        wakeLock = null
        wifiLock?.let {
            try {
                if (it.isHeld) it.release()
            } catch (_: Exception) {}
            wifiLock = null
        }
    }

    override fun onDestroy() {
        stopServer()
        releasePowerAndWifiLocks()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_DEVICE_NAME = "com.airplay.tv.extra.DEVICE_NAME"
    }
}
