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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Background service: watches the TV and streams Ambilight colours to Hue
 * while Ambilight is on (or always, depending on the mode). Hands the lights back
 * to Hue when Ambilight / the screen goes off.
 */
class SyncService : Service(), SharedPreferences.OnSharedPreferenceChangeListener {

    private lateinit var prefs: Prefs
    private val running = AtomicBoolean(false)
    private val screenOn = AtomicBoolean(true)
    private var worker: Thread? = null
    private var web: WebConfig? = null
    @Volatile private var mapperDirty = false
    @Volatile private var sessionDirty = false

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            screenOn.set(i.action != Intent.ACTION_SCREEN_OFF)
            worker?.interrupt()
        }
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
        worker = Thread(::loop, "ambihue-sync").also { workerRef = it; it.start() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        running.set(false)
        worker?.interrupt()
        runCatching { unregisterReceiver(screenReceiver) }
        prefs.unregister(this)
        web?.stop()
        super.onDestroy()
    }

    override fun onSharedPreferenceChanged(p: SharedPreferences?, key: String?) {
        when (PrefClassifier.classify(key)) {
            PrefImpact.RESTART_SESSION -> {
                sessionDirty = true
                mapperDirty = true
                worker?.interrupt()
            }
            PrefImpact.REBUILD_MAPPER -> {
                mapperDirty = true
                worker?.interrupt()
            }
            PrefImpact.WAKE_ONLY -> worker?.interrupt()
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
    private fun sleep(ms: Long) = try { Thread.sleep(ms); true } catch (_: InterruptedException) { false }

    private fun loop() {
        while (running.get()) {
            try {
                if (!prefs.ready || prefs.mode == "off" || !screenOn.get()) { status.set(Status.IDLE); sleep(2000); continue }
                val tv = JointSpace(prefs.tvHost, prefs.tvUser, prefs.tvPass)
                if (prefs.mode == "ambilight" && !ambilightOn(tv)) { status.set(Status.WAITING); sleep(1500); continue }
                streamSession(tv)
            } catch (e: Exception) {
                Log.w(TAG, "sync error", e)
                val msg = e.message ?: e.javaClass.simpleName
                status.set(Status.ERROR); lastError.set(msg)
                diagnostics.recordReconnect(msg)
                sleep(5000)
            }
        }
    }

    /** Ambilight style from the TV menu; if the TV cannot tell, fall back to "does it output colours". */
    private fun ambilightOn(tv: JointSpace): Boolean =
        tv.ambilightOn() ?: tv.readLayer("processed").values.any { it[0] + it[1] + it[2] > 0.01f }

    /**
     * Where colours go: channels of normal lights via the entertainment stream (25/s), gradient strips via REST
     * with 5 points (~5/s). If an area holds only gradient strips no stream is started at all.
     */
    /** Gradient strips set to 5 points (default) go via REST; strips set to 3 stay in the fast stream. */
    /**
     * "precise": gradient strips get 5 colour points via the normal Hue API (finer, but slower and it shares the
     * Zigbee network with the stream). "fast" (default): everything through the entertainment stream (3 segments).
     */
    private fun restLights(capable: Map<String, String>) = if (prefs.stripMode == "precise") capable else emptyMap()

    private inner class Output(val hue: Hue, val area: Hue.Area) {
        val names = hue.channelNames(area)
        val capable: Map<String, String> = runCatching { hue.gradientLights(area) }.getOrDefault(emptyMap())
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
            if (streamIds.isNotEmpty()) stream = HueStream(hue, area, prefs.clientKey!!).also { it.start() }
            else snapshot = runCatching { hue.snapshot(area) }.getOrNull()
            if (gradients.isEmpty()) restRate.set(0f)
            if (gradients.isNotEmpty()) restThread = Thread {
                var sent = 0; var t = System.currentTimeMillis()
                while (alive.get()) {
                    val t0 = System.currentTimeMillis()
                    for ((n, d) in gradients) points.get()[n]?.let { (en, pts) ->
                        if (runCatching { d.send(pts, (REST_INTERVAL_MS + 50).toInt(), en) }.getOrDefault(false)) sent++
                    }
                    if (t0 - t > 5000) { restRate.set(sent * 1000f / (t0 - t) / gradients.size); sent = 0; t = t0 }
                    val wait = REST_INTERVAL_MS - (System.currentTimeMillis() - t0)
                    if (wait > 0) try { Thread.sleep(wait) } catch (_: InterruptedException) {}
                }
            }.apply { start() }
        }

        fun sendStream(c: Map<Int, FloatArray>) { stream?.send(c.filterKeys { it in streamIds }) }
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
        val hue = Hue(prefs.bridgeIp!!, prefs.appKey)
        val area = hue.areas().firstOrNull { it.id == prefs.areaId } ?: throw IllegalStateException("entertainment area not found")
        val out = Output(hue, area)
        val names = out.names
        knownLights.set(names.values.distinct())
        val topo = tv.topology() ?: throw IllegalStateException("TV not reachable")
        hasBottom = topo.optInt("bottom") > 0
        val strips = runCatching { Strips.candidates(hue, area) }.getOrDefault(emptyList())
        fun mappers(): Pair<Mapper, Pair<Mapper, Map<Int, Pair<String, Int>>>> {
            val lights = Strips.effective(prefs.lights, strips)
            val (pc, pids) = pointChannels(out.gradients.keys, lights)
            return Mapper(topo, area.channels, names, lights, prefs.tvWidthCm, spread = prefs.spread, flipRight = prefs.flipRight, flipBottom = prefs.flipBottom) to
                (Mapper(topo, pc, emptyMap(), org.json.JSONObject(), prefs.tvWidthCm, spread = prefs.spread, flipRight = prefs.flipRight, flipBottom = prefs.flipBottom) to pids)
        }
        var (mapper, pm) = mappers()
        mapperDirty = false
        sessionDirty = false
        val smoother = Smoother()
        val pointSmoother = Smoother()
        out.start()
        status.set(Status.SYNCING)
        diagnostics.recordSessionStart()
        val latest = AtomicReference<Map<Zone, FloatArray>>(emptyMap())
        val active = AtomicBoolean(true)

        // reader: newest TV colours, at most 25 reads/s (only GETs – never write to the TV)
        val reader = Thread {
            var lastCheck = 0L
            var useMeasuredUntil = 0L
            var prevCols: Map<Zone, FloatArray> = emptyMap()
            while (active.get()) {
                val t0 = System.currentTimeMillis()
                try {
                    // "processed" (colours after Ambilight styling) is all-zero on some models even when the
                    // LEDs are lit; then use "measured" (picture edge colours), re-checking processed every 3 s.
                    var src = "processed"
                    var cols = if (t0 < useMeasuredUntil) emptyMap() else tv.readLayer("processed")
                    if (cols.values.all { it[0] + it[1] + it[2] < 0.01f }) {
                        if (t0 >= useMeasuredUntil) useMeasuredUntil = t0 + 3000
                        src = "measured"
                        cols = tv.readLayer("measured")
                    }
                    val changed = !SyncDiagnostics.framesEqual(prevCols, cols)
                    prevCols = cols
                    diagnostics.recordRead(src, System.currentTimeMillis() - t0, changed)
                    latest.set(cols)
                    if (prefs.mode == "ambilight" && t0 - lastCheck > 1500) {
                        lastCheck = t0
                        if (!ambilightOn(tv)) active.set(false)
                    }
                } catch (e: Exception) {
                    diagnostics.recordReadError(e.message ?: e.javaClass.simpleName)
                    try { Thread.sleep(500) } catch (_: InterruptedException) {}
                }
                val wait = (1000L / prefs.fps.coerceIn(5, 25)) - (System.currentTimeMillis() - t0)
                if (wait > 0) try { Thread.sleep(wait) } catch (_: InterruptedException) {}
            }
        }.apply { start() }

        try {
            var frames = 0; var tStat = System.currentTimeMillis()
            while (running.get() && active.get() && screenOn.get() && prefs.mode != "off") {
                val t0 = System.currentTimeMillis()
                if (sessionDirty || prefs.areaId != area.id || out.outdated()) break
                if (mapperDirty) {
                    mapperDirty = false
                    val m = mappers(); mapper = m.first; pm = m.second
                }
                Thread.interrupted() // clear interrupts from pref changes
                val cols = latest.get()
                val (nBri, nWhite) = NightSchedule.effectiveMultipliers(NightSchedule.currentMinutesOfDay(), prefs.nightConfig)
                val effBri = prefs.brightness * nBri
                val effWhite = prefs.whiteBrightness * nWhite
                val minBri = prefs.minBrightness
                val minWarm = prefs.minBrightnessWarm
                val preserveHue = prefs.preserveHue
                val lightsCfg = prefs.lights
                val smoothed = smoother.step(
                    mapper.map(cols),
                    prefs.smoothingMs,
                    effBri,
                    prefs.saturation,
                    prefs.sceneCut,
                    prefs.gamma,
                    effWhite,
                    minBri,
                    minWarm,
                    preserveHue,
                )
                out.sendStream(LightControl.applyToChannels(smoothed, names, lightsCfg))
                diagnostics.recordSend()
                if (out.gradients.isNotEmpty()) {
                    val pc = pointSmoother.step(
                        pm.first.map(cols),
                        prefs.smoothingMs,
                        effBri,
                        prefs.saturation,
                        prefs.sceneCut,
                        prefs.gamma,
                        effWhite,
                        minBri,
                        minWarm,
                        preserveHue,
                    )
                    val byLight = HashMap<String, Array<FloatArray>>()
                    for ((id, c) in pc) { val (n, i) = pm.second[id] ?: continue; byLight.getOrPut(n) { Array(5) { FloatArray(3) } }[i] = c }
                    out.sendPoints(
                        byLight.mapValues { (n, v) ->
                            val ordered = if (lightsCfg.optJSONObject(n)?.optBoolean("reverse") == true) v.reversed() else v.toList()
                            LightControl.applyToGradientLight(n, ordered, lightsCfg)
                        }
                    )
                }
                frames++
                if (t0 - tStat > 5000) { fps.set(frames * 1000f / (t0 - tStat)); frames = 0; tStat = t0 }
                val wait = (1000L / prefs.fps.coerceIn(5, 25)) - (System.currentTimeMillis() - t0)
                if (wait > 0) try { Thread.sleep(wait) } catch (_: InterruptedException) {}
            }
        } finally {
            active.set(false)
            reader.interrupt()
            runCatching { reader.join(500) }
            out.stop()
            diagnostics.recordSessionStop()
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
        /** Gradient REST updates: ~3/s per strip, low enough to leave the Zigbee network room for the stream. */
        const val REST_INTERVAL_MS = 330L
        val knownLights = AtomicReference<List<String>>(emptyList())
        val diagnostics = SyncDiagnostics()

        @Volatile private var workerRef: Thread? = null
        /** Wake the main loop now instead of after its current pause. */
        fun poke() { workerRef?.interrupt() }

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
