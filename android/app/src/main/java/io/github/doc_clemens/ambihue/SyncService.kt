package io.github.doc_clemens.ambihue

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Cooperative sleep/wake primitive for the sync worker thread.
 * Supports both timed waits and zero-CPU passive standby without ever setting
 * Thread.isInterrupted(), so in-flight HTTP / OkHttp / DTLS I/O calls are never
 * aborted with "thread interrupted".
 */
internal class SyncWakeup {
    private val lock = Object()
    private var signaled = false

    fun signal() {
        synchronized(lock) {
            signaled = true
            lock.notifyAll()
        }
    }

    /** Sleeps up to [ms] ms unless [signal] was called (before or during the wait). Returns false if woken early or interrupted. */
    fun await(ms: Long): Boolean {
        if (ms <= 0L) return true
        val deadline = System.nanoTime() + ms * 1_000_000L
        synchronized(lock) {
            if (signaled) {
                signaled = false
                return false
            }
            while (!signaled) {
                val remNs = deadline - System.nanoTime()
                if (remNs <= 0L) return true
                val remMs = (remNs / 1_000_000L).coerceAtLeast(1L)
                try {
                    lock.wait(remMs)
                } catch (_: InterruptedException) {
                    return false
                }
            }
            signaled = false
            return false
        }
    }

    /** Blocks passively (zero CPU) while [shouldWait] remains true and no wakeup has been signaled. */
    fun awaitWhile(shouldWait: () -> Boolean) {
        synchronized(lock) {
            while (!signaled && shouldWait()) {
                try {
                    lock.wait()
                } catch (_: InterruptedException) {
                    break
                }
            }
            signaled = false
        }
    }
}

/**
 * Background service: watches the TV and streams Ambilight colours to Hue
 * while Ambilight is on (or always, depending on the mode). Hands the lights back
 * to Hue when Ambilight / the screen goes off.
 */
class SyncService : Service(), SharedPreferences.OnSharedPreferenceChangeListener {

    private lateinit var prefs: Prefs
    private val running = AtomicBoolean(false)
    private val screenOn = AtomicBoolean(true)
    private val wakeup = SyncWakeup()
    private var worker: Thread? = null
    private var web: WebConfig? = null
    private val mapperDirty = AtomicBoolean(false)
    private val sessionDirty = AtomicBoolean(false)
    private val prefsDirty = AtomicBoolean(true)
    private val wakeAction: () -> Unit = { wakeLoop() }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            screenOn.set(i.action != Intent.ACTION_SCREEN_OFF)
            wakeLoop()
        }
    }

    private fun wakeLoop() {
        wakeup.signal()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        prefs.register(this)
        startAsForeground()
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        screenOn.set(pm.isInteractive)
        registerReceiver(screenReceiver, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_SCREEN_OFF)
        })
        web = WebConfig(this, prefs).also { it.start() }
        running.set(true)
        wakeRef = wakeAction
        worker = Thread(::loop, "ambihue-sync").also { workerRef = it; it.start() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        running.set(false)
        wakeup.signal()
        val w = worker
        w?.interrupt()
        runCatching { w?.join(1500) }
        if (workerRef === w) workerRef = null
        if (wakeRef === wakeAction) wakeRef = null
        worker = null
        runCatching { unregisterReceiver(screenReceiver) }
        prefs.unregister(this)
        web?.stop()
        super.onDestroy()
    }

    override fun onSharedPreferenceChanged(p: SharedPreferences?, key: String?) {
        when (PrefClassifier.classify(key)) {
            PrefImpact.RESTART_SESSION -> {
                sessionDirty.set(true)
                mapperDirty.set(true)
                prefsDirty.set(true)
                wakeLoop()
            }
            PrefImpact.REBUILD_MAPPER -> {
                mapperDirty.set(true)
                prefsDirty.set(true)
                wakeLoop()
            }
            PrefImpact.WAKE_ONLY -> {
                prefsDirty.set(true)
                wakeLoop()
            }
            PrefImpact.NONE -> Unit
        }
    }

    private fun startAsForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("sync", "Sync", NotificationManager.IMPORTANCE_MIN))
        val n = Notification.Builder(this, "sync")
            .setContentTitle(getString(R.string.app_name))
            .setSmallIcon(R.drawable.ic_launcher)
            .build()
        if (Build.VERSION.SDK_INT >= 34) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(1, n)
    }

    // ------------------------------------------------------------------ main loop
    private fun sleep(ms: Long) = wakeup.await(ms)

    private fun waitWhileIdle() {
        wakeup.awaitWhile { running.get() && (!prefs.ready || prefs.mode == "off" || !screenOn.get()) }
        Thread.interrupted()
    }

    private fun loop() {
        var cachedTv: JointSpace? = null
        var cachedTvKey: String? = null
        var errorBackoffMs = ERROR_BACKOFF_MIN_MS
        var localTvRefusedSinceNs = 0L
        while (running.get()) {
            // Never let a stale thread interrupt flag poison Android's OkHttp / DTLS I/O stack.
            Thread.interrupted()
            try {
                if (!prefs.ready || prefs.mode == "off" || !screenOn.get()) {
                    cachedTv = null
                    cachedTvKey = null
                    errorBackoffMs = ERROR_BACKOFF_MIN_MS
                    localTvRefusedSinceNs = 0L
                    lastError.set("")
                    intermissionActive.set(false)
                    status.set(Status.IDLE)
                    waitWhileIdle()
                    continue
                }
                val host = prefs.tvHost
                val user = prefs.tvUser
                val pass = prefs.tvPass
                val pin = prefs.tvCertPin
                val tvKey = "$host\u0000$user\u0000$pass\u0000$pin"
                val existingTv = cachedTv
                val tv = if (existingTv != null && cachedTvKey == tvKey) {
                    existingTv
                } else {
                    JointSpace(host, user, pass, certPin = pin, onCertPin = { prefs.tvCertPin = it }).also {
                        cachedTv = it
                        cachedTvKey = tvKey
                    }
                }
                if (prefs.mode == "ambilight" && !ambilightOn(tv)) {
                    errorBackoffMs = ERROR_BACKOFF_MIN_MS
                    localTvRefusedSinceNs = 0L
                    lastError.set("")
                    status.set(Status.WAITING)
                    sleep(1500)
                    continue
                }
                errorBackoffMs = ERROR_BACKOFF_MIN_MS
                streamSession(tv)
                localTvRefusedSinceNs = 0L
            } catch (e: Exception) {
                cachedTv = null
                cachedTvKey = null
                if (!running.get()) break
                if (isThreadInterruptFailure(e)) {
                    Thread.interrupted()
                    Log.i(TAG, "sync startup interrupted while restarting, retrying cleanly")
                    errorBackoffMs = ERROR_BACKOFF_MIN_MS
                    sleep(250)
                    continue
                }
                if (isLocalTvConnectRefused(e)) {
                    val nowNs = System.nanoTime()
                    if (localTvRefusedSinceNs == 0L) {
                        localTvRefusedSinceNs = nowNs
                        Log.w(TAG, "local TV JointSpace API not listening yet, waiting for restart")
                    }
                    val elapsedMs = (nowNs - localTvRefusedSinceNs) / 1_000_000L
                    if (elapsedMs < LOCAL_TV_CONNECT_GRACE_MS) {
                        status.set(Status.WAITING)
                        lastError.set("")
                        errorBackoffMs = ERROR_BACKOFF_MIN_MS
                        sleep(LOCAL_TV_RETRY_MS)
                        continue
                    }
                    val msg = e.message ?: e.javaClass.simpleName
                    status.set(Status.ERROR); lastError.set(msg)
                    diagnostics.recordReconnect(msg)
                    errorBackoffMs = ERROR_BACKOFF_MIN_MS
                    sleep(LOCAL_TV_LATE_RETRY_MS)
                    continue
                }
                localTvRefusedSinceNs = 0L
                Log.w(TAG, "sync error: ${e.javaClass.simpleName}")
                val msg = e.message ?: e.javaClass.simpleName
                status.set(Status.ERROR); lastError.set(msg)
                diagnostics.recordReconnect(msg)
                val wokeEarly = !sleep(errorBackoffMs)
                errorBackoffMs = if (wokeEarly) ERROR_BACKOFF_MIN_MS else (errorBackoffMs * 2L).coerceAtMost(ERROR_BACKOFF_MAX_MS)
            }
        }
    }

    /** Ambilight style from the TV menu; if the TV cannot tell, fall back to "does it output colours". */
    private fun ambilightOn(tv: JointSpace): Boolean =
        tv.ambilightOn() ?: tv.readLayer("processed").values.any { it[0] + it[1] + it[2] > 0.01f }

    /**
     * "precise": gradient strips get 5 colour points via the normal Hue API (finer, but slower and it shares the
     * Zigbee network with the stream). "fast" (default): everything through the entertainment stream (3 segments).
     */
    private fun restLights(capable: Map<String, String>) = if (prefs.stripMode == "precise") capable else emptyMap()

    private inner class Output(val hue: Hue, val area: Hue.Area, private val catalog: Hue.Catalog) {
        val names = hue.channelNames(area, catalog)
        val capable: Map<String, String> = runCatching { hue.gradientLights(area, catalog) }.getOrDefault(emptyMap())
            .also { hasGradient = it.isNotEmpty() }
        val gradients: Map<String, GradientDriver> = restLights(capable).mapValues { GradientDriver(hue, it.value) }
        fun outdated() = restLights(capable).keys != gradients.keys
        val streamIds: Set<Int> = names.filter { it.value !in gradients }.keys
        private var stream: HueStream? = null
        private var snapshot: Hue.Snapshot? = null
        private val points = AtomicReference<Map<String, Pair<Boolean, List<FloatArray>>>>(emptyMap())
        private val alive = AtomicBoolean(true)
        private var restThread: Thread? = null

        fun start() {
            if (streamIds.isNotEmpty()) {
                val clientKey = prefs.clientKey?.takeIf { it.isNotBlank() } ?: throw IllegalStateException("Hue client key missing")
                stream = HueStream(hue, area, clientKey, catalog).also { it.start() }
            } else {
                snapshot = runCatching { hue.snapshot(area, catalog) }.getOrNull()
            }
            if (gradients.isEmpty()) restRate.set(0f)
            if (gradients.isNotEmpty()) restThread = Thread({
                var sent = 0
                var tNs = System.nanoTime()
                val intervalNs = REST_INTERVAL_MS * 1_000_000L
                val statWindowNs = 5_000_000_000L
                while (alive.get()) {
                    val t0Ns = System.nanoTime()
                    val currentPts = points.get()
                    for ((n, d) in gradients) currentPts[n]?.let { (en, pts) ->
                        if (runCatching { d.send(pts, (REST_INTERVAL_MS + 50).toInt(), en) }.getOrDefault(false)) sent++
                    }
                    if (t0Ns - tNs > statWindowNs) {
                        restRate.set(sent * 1e9f / (t0Ns - tNs) / gradients.size)
                        sent = 0
                        tNs = t0Ns
                    }
                    val waitMs = (intervalNs - (System.nanoTime() - t0Ns)) / 1_000_000L
                    if (waitMs > 0) try { Thread.sleep(waitMs) } catch (_: InterruptedException) {}
                }
            }, "ambihue-rest").apply { isDaemon = true; start() }
        }

        fun sendStream(c: Map<Int, FloatArray>) {
            val payload = if (gradients.isEmpty() && c.keys.all { it in streamIds }) c else c.filterKeys { it in streamIds }
            stream?.send(payload)
        }
        fun sendPoints(p: Map<String, Pair<Boolean, List<FloatArray>>>) = points.set(p)

        fun stop() {
            alive.set(false); restThread?.interrupt(); runCatching { restThread?.join(1000) }
            stream?.stop()
            snapshot?.let { runCatching { hue.restore(it) } }
        }
    }

    /** Virtual channels at the 5 gradient points of each REST strip, so the normal Mapper can colour them. */
    private fun pointChannels(gradients: Set<String>, lights: org.json.JSONObject): Pair<org.json.JSONArray, Map<Int, Pair<String, Int>>> {
        val arr = org.json.JSONArray(); val ids = HashMap<Int, Pair<String, Int>>()
        var id = 1000
        for (n in gradients.sorted()) {
            val (uL, uR) = lights.optJSONObject(n)?.let { Mapper.stripExtent(it, prefs.tvWidthCm) } ?: (-1f to 1f)
            for (i in 0 until 5) {
                val u = uL + (uR - uL) * i / 4
                arr.put(org.json.JSONObject().put("channel_id", id).put("position",
                    org.json.JSONObject().put("x", u.coerceIn(-1f, 1f).toDouble()).put("y", 0.0).put("z", -1.15)))
                ids[id++] = n to i
            }
        }
        return arr to ids
    }

    private fun streamSession(tv: JointSpace) {
        sessionDirty.set(false)
        val bridgeIp = prefs.bridgeIp?.takeIf { it.isNotBlank() } ?: throw IllegalStateException("Hue bridge IP missing")
        val areaId = prefs.areaId?.takeIf { it.isNotBlank() } ?: throw IllegalStateException("entertainment area not configured")
        // Verify local TV API before querying the Hue bridge so a restarting xtvService fails fast without hitting Hue.
        val topo = tv.topology() ?: throw IllegalStateException("TV not reachable")
        hasBottom = topo.optInt("bottom") > 0
        val hue = Hue(bridgeIp, prefs.appKey, certPin = prefs.hueCertPin, onCertPin = { prefs.hueCertPin = it })
        val area = hue.area(areaId, close = false)
            ?: hue.areas().firstOrNull { it.id == areaId }
            ?: throw IllegalStateException("entertainment area not found")
        val catalog = hue.loadCatalog()
        val out = Output(hue, area, catalog)
        val names = out.names
        knownLights.set(names.values.distinct())
        var currentChannels = area.channels
        val channelPositionsRef = AtomicReference(LiveVisualizer.extractChannelPositions(area.channels))
        val pendingChannelsRef = AtomicReference<org.json.JSONArray?>(null)
        val strips = runCatching { Strips.candidates(hue, area, catalog) }.getOrDefault(emptyList())
        fun mappers(): Pair<Mapper, Pair<Mapper, Map<Int, Pair<String, Int>>>> {
            val lights = Strips.effective(prefs.lights, strips)
            val (pc, pids) = pointChannels(out.gradients.keys, lights)
            return Mapper(topo, currentChannels, names, lights, prefs.tvWidthCm, spread = prefs.spread, flipRight = prefs.flipRight, flipBottom = prefs.flipBottom) to
                (Mapper(topo, pc, emptyMap(), org.json.JSONObject(), prefs.tvWidthCm, spread = prefs.spread, flipRight = prefs.flipRight, flipBottom = prefs.flipBottom) to pids)
        }
        var (mapper, pm) = mappers()
        mapperDirty.set(false)
        prefsDirty.set(true)
        if (!running.get() || sessionDirty.get() || prefs.areaId != area.id || prefs.mode == "off" || !screenOn.get()) return
        val smoother = Smoother()
        val pointSmoother = Smoother()
        val intermission = IntermissionController()
        out.start()
        lastError.set("")
        status.set(Status.SYNCING)
        diagnostics.recordSessionStart()
        val latest = AtomicReference<Map<Zone, FloatArray>?>(null)
        val active = AtomicBoolean(true)

        // layout watcher: polls Hue every 3 s while the live preview is open (zero requests in background)
        val layoutWatcher = Thread({
            var lastPollNs = System.nanoTime()
            val watchedIntervalNs = 3_000_000_000L
            while (active.get()) {
                try { Thread.sleep(500) } catch (_: InterruptedException) { if (!active.get()) break }
                if (!active.get()) break
                val nowNs = System.nanoTime()
                if (!liveVisualizer.isWatched(nowNs)) continue
                if (nowNs - lastPollNs < watchedIntervalNs) continue
                lastPollNs = nowNs
                val freshArea = runCatching { hue.area(area.id, close = true) }.getOrNull() ?: continue
                val freshPos = LiveVisualizer.extractChannelPositions(freshArea.channels)
                if (freshPos.isEmpty()) continue
                when (LiveVisualizer.detectLayoutChange(channelPositionsRef.get(), freshPos)) {
                    LiveVisualizer.LayoutChange.MOVED -> {
                        channelPositionsRef.set(freshPos)
                        pendingChannelsRef.set(freshArea.channels)
                        mapperDirty.set(true)
                    }
                    LiveVisualizer.LayoutChange.TOPOLOGY_CHANGED -> {
                        sessionDirty.set(true)
                        wakeup.signal()
                    }
                    LiveVisualizer.LayoutChange.NONE -> Unit
                }
            }
        }, "ambihue-layout").apply { isDaemon = true; start() }

        // reader: newest TV colours, at most 25 reads/s (only GETs – never write to the TV)
        val reader = Thread({
            var lastCheckNs = 0L
            var useMeasuredUntilNs = 0L
            var prevCols: Map<Zone, FloatArray> = emptyMap()
            var consecutiveErrors = 0
            val checkIntervalNs = 1_500_000_000L
            val recheckProcessedNs = 3_000_000_000L
            while (active.get()) {
                val t0Ns = System.nanoTime()
                try {
                    // "processed" (colours after Ambilight styling) is all-zero on some models even when the
                    // LEDs are lit; then use "measured" (picture edge colours), re-checking processed every 3 s.
                    var src = "processed"
                    var cols = if (t0Ns < useMeasuredUntilNs) emptyMap() else tv.readLayer("processed")
                    if (cols.values.all { it[0] + it[1] + it[2] < 0.01f }) {
                        if (t0Ns >= useMeasuredUntilNs) useMeasuredUntilNs = t0Ns + recheckProcessedNs
                        src = "measured"
                        cols = tv.readLayer("measured")
                    }
                    consecutiveErrors = 0
                    val changed = !SyncDiagnostics.framesEqual(prevCols, cols)
                    prevCols = cols
                    val latencyMs = ((System.nanoTime() - t0Ns) / 1_000_000L).coerceAtLeast(0L)
                    diagnostics.recordRead(src, latencyMs, changed)
                    latest.set(cols)
                    if (prefs.mode == "ambilight" && t0Ns - lastCheckNs > checkIntervalNs) {
                        lastCheckNs = t0Ns
                        if (!ambilightOn(tv)) active.set(false)
                    }
                } catch (e: Exception) {
                    consecutiveErrors++
                    diagnostics.recordReadError(e.message ?: e.javaClass.simpleName)
                    if (consecutiveErrors >= MAX_CONSECUTIVE_READ_ERRORS) {
                        active.set(false)
                        break
                    }
                    val backoffMs = (250L shl (consecutiveErrors - 1).coerceAtMost(3)).coerceAtMost(2_000L)
                    try { Thread.sleep(backoffMs) } catch (_: InterruptedException) {}
                }
                val frameNs = 1_000_000_000L / prefs.fps.coerceIn(5, 25)
                val waitMs = (frameNs - (System.nanoTime() - t0Ns)) / 1_000_000L
                if (waitMs > 0) try { Thread.sleep(waitMs) } catch (_: InterruptedException) {}
            }
        }, "ambihue-reader").apply { isDaemon = true; start() }

        try {
            var smoothingMs = prefs.smoothingMs
            var brightness = prefs.brightness
            var whiteBrightness = prefs.whiteBrightness
            var saturation = prefs.saturation
            var sceneCut = prefs.sceneCut
            var gamma = prefs.gamma
            var minBrightness = prefs.minBrightness
            var minBrightnessWarm = prefs.minBrightnessWarm
            var preserveHue = prefs.preserveHue
            var targetFps = prefs.fps.coerceIn(5, 25)
            var flipRight = prefs.flipRight
            var flipBottom = prefs.flipBottom
            var nightConfig = prefs.nightConfig
            var intermissionConfig = prefs.intermissionConfig
            var lightsCfg = prefs.lights
            var lightOverrides = LightControl.parse(lightsCfg)
            var cachedMinuteOfDay = if (nightConfig.enabled) NightSchedule.currentMinutesOfDay() else 0
            var lastMinuteCheckNs = System.nanoTime()
            var mode = prefs.mode
            var lastObservedCols: Map<Zone, FloatArray>? = null

            var frames = 0
            var tStatNs = System.nanoTime()
            var lastGradientComputeNs = 0L
            val gradientIntervalNs = REST_INTERVAL_MS * 1_000_000L
            val statWindowNs = 5_000_000_000L
            while (running.get() && active.get() && screenOn.get()) {
                val t0Ns = System.nanoTime()
                if (sessionDirty.get() || prefs.areaId != area.id || out.outdated()) break
                if (prefsDirty.getAndSet(false)) {
                    mode = prefs.mode
                    smoothingMs = prefs.smoothingMs
                    brightness = prefs.brightness
                    whiteBrightness = prefs.whiteBrightness
                    saturation = prefs.saturation
                    sceneCut = prefs.sceneCut
                    gamma = prefs.gamma
                    minBrightness = prefs.minBrightness
                    minBrightnessWarm = prefs.minBrightnessWarm
                    preserveHue = prefs.preserveHue
                    targetFps = prefs.fps.coerceIn(5, 25)
                    flipRight = prefs.flipRight
                    flipBottom = prefs.flipBottom
                    nightConfig = prefs.nightConfig
                    intermissionConfig = prefs.intermissionConfig
                    lightsCfg = prefs.lights
                    lightOverrides = LightControl.parse(lightsCfg)
                    if (nightConfig.enabled) {
                        cachedMinuteOfDay = NightSchedule.currentMinutesOfDay()
                        lastMinuteCheckNs = t0Ns
                    }
                }
                if (mode == "off") break
                if (mapperDirty.getAndSet(false)) {
                    pendingChannelsRef.getAndSet(null)?.let { currentChannels = it }
                    val m = mappers(); mapper = m.first; pm = m.second
                }
                val cols = latest.get()
                if (cols == null) {
                    wakeup.await(20)
                    continue
                }
                if (cols !== lastObservedCols) {
                    lastObservedCols = cols
                    intermission.observeFrame(cols, t0Ns)
                }
                intermission.step(intermissionConfig, t0Ns)
                intermissionActive.set(intermission.isActive)
                if (nightConfig.enabled && t0Ns - lastMinuteCheckNs >= 1_000_000_000L) {
                    cachedMinuteOfDay = NightSchedule.currentMinutesOfDay()
                    lastMinuteCheckNs = t0Ns
                }
                val nightActive = nightConfig.enabled && NightSchedule.isActive(cachedMinuteOfDay, nightConfig)
                val effBri = if (nightActive) {
                    brightness * (nightConfig.brightnessScale.takeIf { it.isFinite() }?.coerceIn(0.1f, 1f) ?: 1f)
                } else {
                    brightness
                }
                val effWhite = if (nightActive) {
                    whiteBrightness * (nightConfig.whiteScale.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 1f)
                } else {
                    whiteBrightness
                }
                val smoothed = smoother.step(
                    mapper.map(cols, reuseOutput = true),
                    smoothingMs,
                    effBri,
                    saturation,
                    sceneCut,
                    gamma,
                    effWhite,
                    minBrightness,
                    minBrightnessWarm,
                    preserveHue,
                    reuseOutput = true,
                )
                val positions = channelPositionsRef.get()
                val controlled = LightControl.applyToChannels(smoothed, names, lightOverrides)
                val withIntermission = intermission.applyToChannels(
                    controlled,
                    positions,
                    names,
                    lightOverrides,
                    intermissionConfig,
                    reuseOutput = true,
                )
                val finalStream = liveVisualizer.applyIdentifyOverlay(withIntermission, names, t0Ns)
                out.sendStream(finalStream)
                diagnostics.recordSend()
                if (liveVisualizer.shouldPublish(t0Ns)) {
                    liveVisualizer.update(cols, positions, finalStream, names, flipRight, flipBottom, t0Ns)
                }
                if (out.gradients.isNotEmpty() && (lastGradientComputeNs == 0L || t0Ns - lastGradientComputeNs >= gradientIntervalNs)) {
                    lastGradientComputeNs = t0Ns
                    val pc = pointSmoother.step(
                        pm.first.map(cols, reuseOutput = true),
                        smoothingMs,
                        effBri,
                        saturation,
                        sceneCut,
                        gamma,
                        effWhite,
                        minBrightness,
                        minBrightnessWarm,
                        preserveHue,
                        reuseOutput = true,
                    )
                    val hasAnyRearLight = positions.values.any { it.y < IntermissionController.REAR_Y_THRESHOLD }
                    val byLight = HashMap<String, Array<FloatArray>>()
                    for ((id, c) in pc) { val (n, i) = pm.second[id] ?: continue; byLight.getOrPut(n) { Array(5) { FloatArray(3) } }[i] = c.copyOf() }
                    out.sendPoints(
                        byLight.mapValues { (n, v) ->
                            val ordered = if (lightsCfg.optJSONObject(n)?.optBoolean("reverse") == true) v.reversed() else v.toList()
                            val (en, pts) = LightControl.applyToGradientLight(n, ordered, lightOverrides)
                            val isRear = names.entries.any { (cid, cname) ->
                                cname == n && (positions[cid]?.y ?: 1f) < IntermissionController.REAR_Y_THRESHOLD
                            }
                            val (imEn, imPts) = intermission.applyToGradientLight(en, pts, isRear, hasAnyRearLight, intermissionConfig)
                            liveVisualizer.applyIdentifyToGradient(n, imEn, imPts, t0Ns)
                        }
                    )
                }
                frames++
                if (t0Ns - tStatNs > statWindowNs) {
                    fps.set(frames * 1e9f / (t0Ns - tStatNs))
                    frames = 0
                    tStatNs = t0Ns
                }
                val frameNs = 1_000_000_000L / targetFps
                val waitMs = (frameNs - (System.nanoTime() - t0Ns)) / 1_000_000L
                if (waitMs > 0) wakeup.await(waitMs)
            }
        } finally {
            active.set(false)
            layoutWatcher.interrupt()
            reader.interrupt()
            runCatching { layoutWatcher.join(500) }
            runCatching { reader.join(500) }
            out.stop()
            intermission.reset()
            intermissionActive.set(false)
            liveVisualizer.clear()
            diagnostics.recordSessionStop()
            fps.set(0f)
            restRate.set(0f)
            status.set(Status.IDLE)
        }
    }

    enum class Status { IDLE, WAITING, SYNCING, ERROR }

    companion object {
        /** Whether the entertainment area contains a gradient light strip (null until known). */
        @Volatile var hasGradient: Boolean? = null
        /** Whether the TV topology reports bottom Ambilight LEDs (4-sided Ambilight, null until known). */
        @Volatile var hasBottom: Boolean? = null
        const val TAG = "AmbiHue"
        val status = AtomicReference(Status.IDLE)
        val lastError = AtomicReference("")
        val fps = AtomicReference(0f)
        /** REST updates per second per gradient strip */
        val restRate = AtomicReference(0f)
        /** True while intermission ("Mode Entracte") pause lighting is visibly engaged. */
        val intermissionActive = AtomicBoolean(false)
        /** Gradient REST updates: ~3/s per strip, low enough to leave the Zigbee network room for the stream. */
        const val REST_INTERVAL_MS = 330L
        private const val ERROR_BACKOFF_MIN_MS = 2_000L
        private const val ERROR_BACKOFF_MAX_MS = 30_000L
        private const val LOCAL_TV_CONNECT_GRACE_MS = 60_000L
        private const val LOCAL_TV_RETRY_MS = 2_000L
        private const val LOCAL_TV_LATE_RETRY_MS = 5_000L
        private const val MAX_CONSECUTIVE_READ_ERRORS = 10
        val knownLights = AtomicReference<List<String>>(emptyList())
        val diagnostics = SyncDiagnostics()
        val liveVisualizer = LiveVisualizer()

        @Volatile private var workerRef: Thread? = null
        @Volatile private var wakeRef: (() -> Unit)? = null

        /** Wake the main loop now instead of after its current pause (never interrupts active I/O). */
        fun poke() { wakeRef?.invoke() }

        /** True when [t] is a loopback JointSpace ConnectException (e.g. Philips org.droidtv.xtv restarting). */
        internal fun isLocalTvConnectRefused(t: Throwable): Boolean {
            var cur: Throwable? = t
            val seen = HashSet<Throwable>()
            while (cur != null && seen.add(cur)) {
                if (cur is JointSpace.LocalTvConnectException) return true
                cur = cur.cause
            }
            return false
        }

        /** True when [t] (or a cause) represents a thread interrupt rather than a socket timeout or real I/O fault. */
        internal fun isThreadInterruptFailure(t: Throwable): Boolean {
            var cur: Throwable? = t
            val seen = HashSet<Throwable>()
            while (cur != null && seen.add(cur)) {
                if (cur is InterruptedException) return true
                if (cur is InterruptedIOException && cur !is SocketTimeoutException) return true
                cur = cur.cause
            }
            return false
        }

        fun start(ctx: Context) {
            val i = Intent(ctx, SyncService::class.java)
            ctx.startForegroundService(i)
        }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (i.action != Intent.ACTION_BOOT_COMPLETED && i.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        if (Prefs(c).mode != "off") runCatching { SyncService.start(c) }
    }
}
