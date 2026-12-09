package app.webmirror.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Activity
import android.app.AlarmManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.wifi.WifiManager
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.annotation.RequiresApi
import android.Manifest
import android.content.pm.PackageManager
import app.webmirror.android.audio.BrowserAudio
import app.webmirror.android.audio.OpusSupport
import app.webmirror.android.capture.ScreenCapture
import app.webmirror.android.input.KbdListener
import app.webmirror.android.input.PhoneRotation
import app.webmirror.android.input.RemoteControlState
import app.webmirror.android.input.Typing
import app.webmirror.android.input.TypingState
import app.webmirror.android.input.RemoteInput
import app.webmirror.android.input.RemoteInputService
import app.webmirror.android.net.Addresses
import app.webmirror.android.net.LocalNetworkAccess
import app.webmirror.android.net.TlsInfo
import app.webmirror.android.net.TlsStore
import app.webmirror.android.net.carCannotReach
import app.webmirror.android.net.VirtualIpService
import app.webmirror.android.net.Ipv4
import android.net.VpnService
import app.webmirror.android.server.WebServer
import app.webmirror.android.stream.StreamConfig
import app.webmirror.android.stream.Pairing
import app.webmirror.android.stream.StreamHub
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import app.webmirror.android.tile.MirrorTileService
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

data class ServiceState(
    val running: Boolean = false,
    val urls: Addresses.UrlList = Addresses.UrlList.EMPTY,
    /** True while the HTTPS server on [MirrorService.TLS_PORT] is up. */
    val httpsRunning: Boolean = false,
    /** Why HTTPS could not start (HTTP is unaffected), or null. */
    val tlsError: String? = null,
    /** Why the HTTP server could not start, or null. */
    val serverError: String? = null,
    val viewerCount: Int = 0,
    /** True while the server runs but screen capture has ended (screen lock, status-bar chip, ...). */
    val paused: Boolean = false,
    val lastStats: String? = null,
    val lastProbe: String? = null,
    /** Size of the picture being sent, e.g. "576x1280 @30 fps" or "@30 fps (fallback)", or null when not mirroring. */
    val stream: String? = null,
    /** The latest stream description (mode, codec string, encoder, hardware, why), or null when not mirroring. */
    val video: StreamHub.HelloInfo? = null,
    /** What the encoder actually accepted (profile, low latency, ...), multi-line, or null when not mirroring. */
    val encoder: String? = null,
    /** Why "In the browser" sound is not working (permission missing, capture failed), or null. */
    val audioNote: String? = null,
)

/**
 * Foreground service that owns everything while mirroring: the screen-capture projection, the capture and
 * encoder, the web server, and the wake/Wi-Fi locks. The server outlives the capture: when the projection
 * ends (screen lock, status-bar chip) the service goes to a "paused" state in which the server, the virtual
 * address and the viewers stay up (hello `mode:"paused"`) until the user taps Start again (new consent) or
 * Stop. Start order is fixed (plan M2.1): startForeground with the mediaProjection type first, then
 * getMediaProjection, then registerCallback, then the VirtualDisplay.
 *
 * Foreground type: mediaProjection while capturing; specialUse while paused (a mediaProjection service
 * without a projection is not a documented state, so the type is dropped when the projection ends).
 */
class MirrorService : Service() {

    private val hub by lazy { StreamHub().also { it.pairing = Pairing(Settings(this).pairingStore()) } }
    private var server: WebServer? = null
    private var tlsServer: WebServer? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var refreshJob: Job? = null
    private var netCallback: ConnectivityManager.NetworkCallback? = null
    private var sweeper: ScheduledExecutorService? = null

    private var projection: MediaProjection? = null
    private var capture: ScreenCapture? = null
    private var browserAudio: BrowserAudio? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var screenLock: PowerManager.WakeLock? = null

    /** The server is up (capturing or paused). */
    private var active = false

    /** The configuration currently applied (what [applyConfig] diffs against). */
    private var appliedConfig = StreamConfig()

    private val projectionCallback = object : MediaProjection.Callback() {
        /** Capture ended (screen lock, status-bar chip, system): keep the server, show "paused". */
        override fun onStop() {
            Log.i(TAG, "projection stopped by the system or the user")
            pauseCapture()
        }

        /** API 34+: the mirrored content changed size (rotation). The capture resizes its VirtualDisplay to match. */
        @RequiresApi(34)
        override fun onCapturedContentResize(width: Int, height: Int) {
            Log.i(TAG, "captured content resized ${width}x${height}")
            capture?.onContentResized(width, height)
        }
    }

    override fun onCreate() {
        super.onCreate()
        hubRef = hub
        hub.inputSink = RemoteInput
        hub.rotator = { PhoneRotation.toggle(this) }
        PhoneRotation.restore(this) // crash recovery: a rotation left behind by an earlier run
        RemoteInput.kbdListener = KbdListener { hub.kbdChanged(it) }
        // Keep the Quick Settings tile current even while the shade is closed.
        scope.launch {
            _state.map { it.running to it.paused }.distinctUntilChanged().collect { MirrorTileService.requestUpdate(this@MirrorService) }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /** Swiped away from Recents while paused: stop at once, so the VPN does not linger. Active mirroring keeps running. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        if (active && _state.value.paused) stopAll(null)
        super.onTaskRemoved(rootIntent)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startMirroring(intent)
            ACTION_STOP -> stopAll(null)
            ACTION_PAUSED_TIMEOUT -> if (active && _state.value.paused) {
                Log.i(TAG, "paused for ${Settings(this).pausedAutoStopMinutes} min, stopping")
                stopAll(null)
            } else if (!active) stopSelf()
            ACTION_REFRESH -> if (active) refreshUrls() else stopSelf()
            ACTION_APPLY_SETTINGS -> if (active) applySettings() else stopSelf()
            else -> if (!active) stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (active) stopAll(null)
        hubRef = null
        hub.rotator = null
        scope.cancel()
        MirrorTileService.requestUpdate(this)
        super.onDestroy()
    }

    private fun startMirroring(intent: Intent) {
        // startForegroundService() promises startForeground() within seconds, so do it before anything
        // else, and with the mediaProjection type (required on Android 14+ before getMediaProjection).
        val resuming = active
        if (resuming && capture != null) return // duplicate start while mirroring
        try {
            startForeground(
                NOTIFICATION_ID, buildNotification(false),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
            )
        } catch (e: Exception) {
            Log.e(TAG, "startForeground failed", e)
            failStart("Cannot start the foreground service: ${e.message ?: e.javaClass.simpleName}", resuming)
            return
        }
        // Repair the component and (with the adb grant) list the accessibility service as enabled while mirroring (removed again in stopAll).
        RemoteInputService.prepareForMirroring(this)
        val code = intent.getIntExtra(EXTRA_CODE, Activity.RESULT_CANCELED)
        val data = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_DATA)
        }
        if (code != Activity.RESULT_OK || data == null) {
            failStart("Screen capture was not allowed.", resuming)
            return
        }
        val settings = Settings(this)
        try {
            val p = getSystemService(MediaProjectionManager::class.java).getMediaProjection(code, data)
                ?: throw IllegalStateException("the system returned no projection")
            projection = p
            // Mandatory on Android 14+ before the display is created.
            p.registerCallback(projectionCallback, Handler(Looper.getMainLooper()))
            if (!resuming) {
                RemoteControlState.allowed.value = settings.remoteControlAllowed // persisted, default on; not reset by sessions
                TypingState.keyboard.value = settings.typingKeyboard
                hub.reset()
                bindEvents()
            }
            hub.setAudioEncoders(OpusSupport.available)
            applyAudioSettings(settings)
            hub.forceJpeg = settings.forceJpeg
            val cfg = settings.streamConfig
            appliedConfig = cfg
            hub.applyConfig(cfg)
            val cap = ScreenCapture(this, p, hub, settings.preset, cfg) { report ->
                _state.update { it.copy(encoder = report) }
            }
            capture = cap
            cap.start()
            val ba = BrowserAudio(applicationContext, p, hub) { note -> _state.update { it.copy(audioNote = note ?: if (micAllowed()) null else it.audioNote) } }
            browserAudio = ba
            hub.audioRequester = { plan -> ba.apply(plan) }
            ba.apply(hub.audioPlan())
        } catch (e: Exception) {
            Log.e(TAG, "cannot start capture", e)
            val message = "Cannot start screen capture: ${e.message ?: e.javaClass.simpleName}"
            if (resuming) {
                endCapture()
                enterPausedForeground()
                _state.update { it.copy(serverError = message) }
            } else {
                active = true
                stopAll(message)
            }
            return
        }
        if (!resuming) {
            val error = startServer()
            if (error != null) {
                active = true
                stopAll(error)
                return
            }
            active = true
            acquireLocks()
            // The virtual address (local VPN) lives only while mirroring. We are in the foreground here, so starting is allowed.
            if (settings.virtualIpEnabled && Ipv4.isValid(settings.virtualIp) && VpnService.prepare(this) == null) {
                VirtualIpService.start(this, settings.virtualIp)
            }
        }
        acquireScreenLock()
        cancelPausedStop()
        _state.update { it.copy(paused = false, serverError = null) }
        Log.i(TAG, if (resuming) "mirroring resumed" else "mirroring started")
    }

    /**
     * Could not even begin: show why. A first start leaves foreground state; a resume goes back to the
     * paused state so the server and viewers survive a refused consent.
     */
    private fun failStart(message: String, resuming: Boolean) {
        if (resuming) {
            enterPausedForeground()
            _state.update { it.copy(serverError = message) }
            return
        }
        _state.update { it.copy(running = false, serverError = message) }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /** Tears down capture and projection only; the server, locks and viewers stay. */
    private fun endCapture() {
        hub.audioRequester = null
        browserAudio?.stop()
        browserAudio = null
        capture?.stop()
        capture = null
        projection?.let {
            try {
                it.unregisterCallback(projectionCallback)
                it.stop()
            } catch (e: Exception) {
                Log.w(TAG, "projection stop: $e")
            }
        }
        projection = null
        releaseScreenLock()
    }

    /** Capture ended but the server keeps running: tell the viewers and change the notification. */
    private fun pauseCapture() {
        if (!active || capture == null && projection == null) return
        endCapture()
        hub.update { it.copy(mode = StreamHub.MODE_PAUSED) }
        _state.update { it.copy(paused = true, stream = null, video = null, encoder = null) }
        enterPausedForeground()
        Log.i(TAG, "capture paused, server still running")
    }

    /**
     * Auto-stop a session left paused (the VPN would otherwise stay up); 0 minutes = off. Replaces any pending alarm.
     * An alarm on elapsed real time, not a Handler: a paused phone is usually locked and asleep, and Handler delays
     * do not advance in deep sleep. Inexact in Doze (minutes late at most), which is fine here.
     */
    private fun schedulePausedStop() {
        cancelPausedStop()
        val minutes = Settings(this).pausedAutoStopMinutes
        if (minutes <= 0) return
        getSystemService(AlarmManager::class.java).setAndAllowWhileIdle(
            AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + minutes * 60_000L, pausedStopIntent(),
        )
    }

    private fun cancelPausedStop() = getSystemService(AlarmManager::class.java).cancel(pausedStopIntent())

    private fun pausedStopIntent(): PendingIntent = PendingIntent.getService(
        this, 2, Intent(this, MirrorService::class.java).setAction(ACTION_PAUSED_TIMEOUT),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /** Foreground type specialUse (no projection any more) with the "Paused" notification text. */
    private fun enterPausedForeground() {
        schedulePausedStop()
        val n = buildNotification(true)
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, n)
            }
        } catch (e: Exception) {
            Log.w(TAG, "cannot enter paused foreground state: $e")
        }
        _state.update { it.copy(paused = true, stream = null, video = null) }
    }

    /**
     * The one entry point for the stream tunables: applies only what changed. Encoder fields rebuild the
     * encoder (new encoder, `setSurface` on the same VirtualDisplay); flow-control and socket fields are read
     * live by sessions and the server (socket options only affect new connections); page fields go to every
     * viewer in a new `hello.cfg`.
     */
    private fun applyConfig(config: StreamConfig) {
        val diff = appliedConfig.diff(config)
        appliedConfig = config
        if (!diff.any) return
        Log.i(TAG, "config ${config.id} applied (changed: $diff): ${config.summary()}")
        hub.applyConfig(config)
        capture?.applyConfig(config) // always: a new config resets the adaptive target
    }

    private fun micAllowed() = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /**
     * Mode and profile of the audio to the hello (the capture follows through the hub's audio plan, live, without touching the
     * video). "In the browser" without the RECORD_AUDIO permission streams without sound and says why.
     */
    private fun applyAudioSettings(settings: Settings) {
        var mode = settings.audioMode
        var note: String? = null
        if (mode == AudioMode.BROWSER && !micAllowed()) {
            mode = AudioMode.OFF
            note = "Sound in the browser needs the Microphone permission (Android's name for capturing the phone's sound). Allow it under Settings > Audio."
            hub.notice("No sound: the phone has not allowed sound capture.", 8)
        }
        _state.update { it.copy(audioNote = note) }
        hub.update { it.copy(audio = mode.key, audioProfile = settings.audioProfile.key) }
    }

    /** Applies preset and audio mode from [Settings] to the running stream. */
    private fun applySettings() {
        val settings = Settings(this)
        hub.forceJpeg = settings.forceJpeg
        capture?.setPreset(settings.preset)
        applyAudioSettings(settings)
        applyConfig(settings.streamConfig)
        if (capture != null) {
            if (settings.keepScreenOn) acquireScreenLock() else releaseScreenLock()
        }
    }

    /** Full stop: capture, projection, server, locks, notification. [error] is shown in the UI. */
    private fun stopAll(error: String?) {
        if (!active) {
            stopSelf()
            return
        }
        active = false
        cancelPausedStop()
        hub.setControl(false, RemoteInputService.connected.value)
        PhoneRotation.restore(this)
        endCapture()
        releaseLocks()
        stopServer()
        VirtualIpService.stop(this)
        RemoteInputService.releaseIfIdle(this)
        hub.reset()
        _state.update { it.copy(running = false, paused = false, serverError = error, stream = null, video = null, encoder = null) }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        Log.i(TAG, "mirroring stopped")
    }

    @Suppress("WakelockTimeout")
    private fun acquireLocks() {
        try {
            val pm = getSystemService(PowerManager::class.java)
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WebMirror:mirroring").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: Exception) {
            Log.w(TAG, "wake lock failed: $e")
        }
        try {
            val wm = applicationContext.getSystemService(WifiManager::class.java)
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "WebMirror:wifi").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: Exception) {
            Log.w(TAG, "wifi lock failed: $e")
        }
    }

    /** Keeps the screen on while capturing (plan M3.5): Android stops the projection when the screen locks. */
    @Suppress("DEPRECATION", "WakelockTimeout")
    private fun acquireScreenLock() {
        if (!Settings(this).keepScreenOn || screenLock?.isHeld == true) return
        try {
            val pm = getSystemService(PowerManager::class.java)
            screenLock = pm.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "WebMirror:screen").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: Exception) {
            Log.w(TAG, "screen wake lock failed: $e")
        }
    }

    private fun releaseScreenLock() {
        try {
            screenLock?.let { if (it.isHeld) it.release() }
        } catch (e: Exception) {
            Log.w(TAG, "screen wake lock release: $e")
        }
        screenLock = null
    }

    private fun releaseLocks() {
        releaseScreenLock()
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (e: Exception) {
            Log.w(TAG, "wake lock release: $e")
        }
        wakeLock = null
        try {
            wifiLock?.let { if (it.isHeld) it.release() }
        } catch (e: Exception) {
            Log.w(TAG, "wifi lock release: $e")
        }
        wifiLock = null
    }

    private fun bindEvents() {
        hub.events = object : StreamHub.Events {
            override fun onViewerCountChanged(count: Int) {
                _state.update { it.copy(viewerCount = count) }
            }

            override fun onStats(json: String) {
                try {
                    statsListener?.invoke(json)
                } catch (e: Exception) {
                    Log.w(TAG, "stats listener failed: $e")
                }
                // The per-frame e2e list is for the automatic test only; keep the state and log readable.
                val shown = try {
                    JSONObject(json).apply { remove("e2eRaw") }.toString()
                } catch (e: Exception) {
                    json
                }
                _state.update { it.copy(lastStats = shown) }
            }

            override fun onProbe(json: String) {
                _state.update { it.copy(lastProbe = json) }
            }

            override fun onStreamChanged(info: StreamHub.HelloInfo) {
                _state.update { it.copy(stream = "${info.width}x${info.height} @${info.fpsText} (${info.mode})", video = info) }
            }
        }
    }

    private fun guarded(name: String, task: () -> Unit): Runnable = Runnable {
        val t0 = System.nanoTime()
        try {
            task()
        } catch (t: Throwable) {
            Log.w(TAG, "$name failed: $t")
        }
        val ms = (System.nanoTime() - t0) / 1_000_000
        if (ms > 1000) Log.w(TAG, "$name took $ms ms")
    }

    /** Starts the web server and its helpers. Returns an error message, or null on success. */
    private fun startServer(): String? {
        val s = WebServer(PORT, applicationContext.assets, hub)
        try {
            s.start(0, true) // timeout 0: idle WebSockets must not be killed by the default 5 s read timeout
        } catch (e: IOException) {
            Log.e(TAG, "cannot start server on port $PORT", e)
            return "Cannot start the server on port $PORT: ${e.message}"
        }
        server = s
        sweeper = Executors.newScheduledThreadPool(3) { r ->
            Thread(r, "svc-task").apply { isDaemon = true }
        }.also { ex ->
            // Separate threads and a guard per task: one stuck or crashing task must not stop the others.
            ex.scheduleWithFixedDelay(guarded("idle sweep") { hub.sweepIdle(IDLE_TIMEOUT_MS) }, 2, 2, TimeUnit.SECONDS)
            ex.scheduleWithFixedDelay(guarded("ping") { hub.pingAll() }, 1, 1, TimeUnit.SECONDS)
            // Also catches changes that send no network callback, e.g. the hotspot being toggled.
            ex.scheduleWithFixedDelay(guarded("url refresh") { refreshUrls() }, URL_POLL_SECONDS, URL_POLL_SECONDS, TimeUnit.SECONDS)
        }
        _state.update { it.copy(running = true, urls = Addresses.UrlList.EMPTY, viewerCount = 0, serverError = null) }
        registerNetworkCallback()
        TlsStore.refresh(this)
        scope.launch { TlsStore.state.collect { applyTls(it.info) } }
        scope.launch { VirtualIpService.state.collect { refreshUrls() } }
        // The notification warns while the car cannot reach the phone; update it when that changes.
        scope.launch {
            combine(VirtualIpService.state, TlsStore.state) { v, t -> carUnreachable(v.active, t.info) }
                .distinctUntilChanged()
                .drop(1)
                .collect { if (_state.value.running) getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(_state.value.paused)) }
        }
        // Remote control: the phone's switch and the accessibility service state go to the hub (and in hello.control to the viewers).
        scope.launch {
            combine(RemoteControlState.allowed, RemoteInputService.connected) { a, r -> a to r }
                .collect { hub.setControl(it.first, it.second) }
        }
        // Typing from the car: the user's choice (live) and whether this Android can do the Tesla keyboard.
        scope.launch {
            TypingState.keyboard.collect { hub.setTypingKeyboard(it == TypingKeyboard.TESLA, Typing.supported(Build.VERSION.SDK_INT)) }
        }
        refreshUrls()
        Log.i(TAG, "server started on port $PORT: ${_state.value.urls}")
        return null
    }

    /** (Re)starts or stops the HTTPS server to match the stored certificate. HTTP is never affected. */
    private fun applyTls(info: app.webmirror.android.net.TlsInfo?) {
        stopTls()
        server?.httpsRedirectHost = null
        if (info != null) {
            try {
                val ctx = TlsStore.sslContext(this)
                val t = WebServer(TLS_PORT, applicationContext.assets, hub)
                t.enableTls(ctx)
                t.start(0, true)
                tlsServer = t
                server?.httpsRedirectHost = info.hostNames.firstOrNull()
                server?.httpsPort = TLS_PORT
                _state.update { it.copy(httpsRunning = true, tlsError = null) }
                Log.i(TAG, "https started on port $TLS_PORT")
            } catch (e: Exception) {
                Log.w(TAG, "cannot start https on port $TLS_PORT", e)
                _state.update { it.copy(httpsRunning = false, tlsError = "HTTPS not started: ${e.message ?: e.javaClass.simpleName}") }
            }
        } else {
            _state.update { it.copy(httpsRunning = false, tlsError = null) }
        }
        refreshUrls()
    }

    private fun stopTls() {
        val t = tlsServer
        tlsServer = null
        if (t != null) {
            try {
                t.stop()
            } catch (e: Exception) {
                Log.w(TAG, "stop https failed: $e")
            }
        }
    }

    /** Recomputes the URL list from the current addresses, virtual address and certificate. Thread-safe. */
    private fun refreshUrls() {
        val virtual = VirtualIpService.state.value.let { if (it.active) it.address else null }
        val httpsNames = if (_state.value.httpsRunning) TlsStore.state.value.info?.hostNames.orEmpty() else emptyList()
        val urls = Addresses.buildUrls(Addresses.localIpv4().map { it.ip }, virtual, PORT, httpsNames, TLS_PORT, Addresses.localIpv6().map { it.ip })
        _state.update { if (it.running) it.copy(urls = urls) else it }
    }

    private fun scheduleRefresh() {
        // Debounce: the interface address may lag behind the callback, and callbacks come in bursts.
        scope.launch {
            refreshJob?.cancel()
            refreshJob = launch {
                delay(500)
                refreshUrls()
            }
        }
    }

    private fun registerNetworkCallback() {
        if (netCallback != null) return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = scheduleRefresh()
            override fun onLost(network: Network) = scheduleRefresh()
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) = scheduleRefresh()
        }
        try {
            getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(cb)
            netCallback = cb
        } catch (e: Exception) {
            Log.w(TAG, "cannot register network callback: $e")
        }
    }

    private fun unregisterNetworkCallback() {
        val cb = netCallback ?: return
        netCallback = null
        try {
            getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(cb)
        } catch (e: Exception) {
            Log.w(TAG, "cannot unregister network callback: $e")
        }
    }

    private fun stopServer() {
        scope.coroutineContext[Job]?.children?.forEach { it.cancel() }
        unregisterNetworkCallback()
        stopTls()
        sweeper?.shutdownNow()
        sweeper = null
        val s = server
        server = null
        if (s != null) {
            try {
                s.stop()
            } catch (e: Exception) {
                Log.w(TAG, "stop failed: $e")
            }
        }
        hub.events = null
        _state.update { it.copy(running = false, paused = false, urls = Addresses.UrlList.EMPTY, viewerCount = 0, httpsRunning = false, tlsError = null) }
    }

    private fun carUnreachable(active: Boolean, tls: TlsInfo?): Boolean =
        carCannotReach(_state.value.running, active, Settings(this).virtualIpLost, tls?.hostNames.orEmpty().isNotEmpty(), LocalNetworkAccess.isMissing(this))

    private fun buildNotification(paused: Boolean): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.notification_channel_name), NotificationManager.IMPORTANCE_LOW),
        )
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, MirrorService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(
                when {
                    paused -> getString(R.string.notification_paused)
                    LocalNetworkAccess.isMissing(this) -> getString(R.string.notification_local_network)
                    carUnreachable(VirtualIpService.state.value.active, TlsStore.state.value.info) -> getString(R.string.notification_car_unreachable)
                    else -> getString(R.string.notification_text)
                },
            )
            .setOngoing(true)
            .setContentIntent(openApp)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_notification),
                    getString(R.string.notification_stop),
                    stop,
                ).build(),
            )
            .build()
    }

    companion object {
        private const val TAG = "WebMirror"
        const val PORT = 8080
        const val TLS_PORT = 8443
        private const val URL_POLL_SECONDS = 5L
        private const val ACTION_REFRESH = "app.webmirror.android.REFRESH"
        private const val IDLE_TIMEOUT_MS = 10_000L
        private const val ACTION_STOP = "app.webmirror.android.STOP"
        private const val ACTION_PAUSED_TIMEOUT = "app.webmirror.android.PAUSED_TIMEOUT"
        private const val ACTION_START = "app.webmirror.android.START"
        private const val ACTION_APPLY_SETTINGS = "app.webmirror.android.APPLY_SETTINGS"
        private const val EXTRA_CODE = "code"
        private const val EXTRA_DATA = "data"
        private const val CHANNEL_ID = "webmirror"
        private const val NOTIFICATION_ID = 1

        private val _state = MutableStateFlow(ServiceState())
        val state: StateFlow<ServiceState> = _state.asStateFlow()

        /** The running service's hub (null when no service instance exists); used by the automatic test. */
        @Volatile
        var hubRef: StreamHub? = null
            private set

        /** Receives every viewer `stats` message (JSON text, with `vid` and the raw `e2eRaw` list) on a session thread. */
        @Volatile
        var statsListener: ((String) -> Unit)? = null

        /** Shows [text] on every viewer's screen for [ttlS] seconds (plan 2.1 `notice`). */
        fun notifyViewers(text: String, ttlS: Int) {
            hubRef?.notice(text, ttlS)
        }

        /**
         * Starts mirroring with the result of the screen-capture consent dialog. The result can be used
         * once; never keep it for a later session.
         */
        fun start(context: Context, resultCode: Int, data: Intent) {
            context.startForegroundService(
                Intent(context, MirrorService::class.java)
                    .setAction(ACTION_START)
                    .putExtra(EXTRA_CODE, resultCode)
                    .putExtra(EXTRA_DATA, data),
            )
        }

        /** Asks a running service to recompute its URL list (e.g. when the app comes to the foreground). */
        fun refresh(context: Context) {
            if (_state.value.running) {
                context.startService(Intent(context, MirrorService::class.java).setAction(ACTION_REFRESH))
            }
        }

        /**
         * Stores [config] as the current one and applies it live (only what changed). Safe to call while
         * nothing is mirroring: it is then used at the next start.
         */
        fun applyConfig(context: Context, config: StreamConfig) {
            Settings(context).streamConfig = config
            applySettings(context)
        }

        /** The pairing logic of the running service (it owns the rate limit), else a fresh one over the saved settings. */
        private fun pairing(context: Context): Pairing = hubRef?.pairing ?: Pairing(Settings(context).pairingStore())

        /** The current pairing PIN (created on first use). */
        fun pairingPin(context: Context): String = pairing(context).pin

        /** The PIN length (4 or 6) changed: a new PIN of that length is made, paired viewers stay paired. */
        fun setPairingPinLength(context: Context, digits: Int): String {
            val p = pairing(context)
            p.pinLength = digits
            return p.pin
        }

        /** "New PIN": paired viewers stay paired. Returns the new PIN. */
        fun newPairingPin(context: Context): String = pairing(context).newPin()

        /** "Forget paired viewers": drops every token and disconnects the viewers that used one. */
        fun forgetPairedViewers(context: Context) {
            pairing(context).forgetAll()
            hubRef?.disconnectPaired()
        }

        /** The "Require pairing PIN" switch changed. Turning it on disconnects viewers that are not paired. */
        fun setPairingRequired(context: Context, required: Boolean) {
            pairing(context).required = required
            if (required) hubRef?.disconnectUnpaired()
        }

        /** Tells a running service that the preset or audio mode changed. */
        fun applySettings(context: Context) {
            if (_state.value.running) {
                context.startService(Intent(context, MirrorService::class.java).setAction(ACTION_APPLY_SETTINGS))
            }
        }

        fun stop(context: Context) {
            context.startService(Intent(context, MirrorService::class.java).setAction(ACTION_STOP))
        }
    }
}
