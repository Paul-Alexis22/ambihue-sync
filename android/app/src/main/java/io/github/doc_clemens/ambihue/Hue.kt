package io.github.doc_clemens.ambihue

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import org.bouncycastle.tls.BasicTlsPSKIdentity
import org.bouncycastle.tls.CipherSuite
import org.bouncycastle.tls.DTLSClientProtocol
import org.bouncycastle.tls.DTLSTransport
import org.bouncycastle.tls.PSKTlsClient
import org.bouncycastle.tls.ProtocolVersion
import org.bouncycastle.tls.UDPTransport
import org.bouncycastle.tls.crypto.impl.bc.BcTlsCrypto
import org.json.JSONArray
import org.json.JSONObject
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection

/** Philips Hue bridge: discovery, pairing, CLIP v2 REST. */
class Hue(
    val ip: String,
    var appKey: String? = null,
    private val port: Int = 443,
    private val scheme: String = "https",
    certPin: String? = null,
    onCertPin: ((String) -> Unit)? = null,
) {

    data class Resp(val code: Int, val body: String)

    private val cleanIp: String = ip.trim().substringBefore('%').removeSurrounding("[", "]")
    private fun hostForUrl(): String = if (':' in cleanIp) "[$cleanIp]" else cleanIp
    private val sslFactory by lazy { Net.sslFactoryPinned(certPin, onCertPin) }

    fun req(method: String, path: String, body: String? = null, close: Boolean = false): Resp {
        val portPart = if ((scheme == "https" && port == 443) || (scheme == "http" && port == 80)) "" else ":$port"
        val c = URL("$scheme://${hostForUrl()}$portPart$path").openConnection() as HttpURLConnection
        try {
            if (c is HttpsURLConnection) {
                c.sslSocketFactory = sslFactory
                c.hostnameVerifier = Net.anyHost
            }
            c.connectTimeout = 4000; c.readTimeout = 4000
            c.requestMethod = method
            if (close) c.setRequestProperty("Connection", "close")
            appKey?.let { c.setRequestProperty("hue-application-key", it) }
            if (body != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = c.responseCode
            val text = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            return Resp(code, text)
        } catch (e: Exception) {
            runCatching { c.disconnect() }
            throw e
        } finally {
            if (close) runCatching { c.disconnect() }
        }
    }

    fun get(res: String, close: Boolean = false): JSONArray =
        runCatching { JSONObject(req("GET", "/clip/v2/resource/$res", close = close).body).optJSONArray("data") }.getOrNull() ?: JSONArray()

    fun put(res: String, body: JSONObject, close: Boolean = false) = req("PUT", "/clip/v2/resource/$res", body.toString(), close)

    /** One try at pairing; returns (username, clientkey) once the link button was pressed. */
    fun tryPair(): Pair<String, String>? {
        val r = req("POST", "/api", JSONObject().put("devicetype", "ambihue#tv").put("generateclientkey", true).toString())
        val ok = runCatching { JSONArray(r.body).optJSONObject(0)?.optJSONObject("success") }.getOrNull() ?: return null
        val user = ok.optString("username").takeIf { it.isNotEmpty() } ?: return null
        val clientKey = ok.optString("clientkey").takeIf { it.isNotEmpty() } ?: return null
        return user to clientKey
    }

    data class Area(val id: String, val name: String, val channels: JSONArray)

    /** Pre-fetched CLIP v2 resources reused across startup queries to avoid hammering the Hue bridge. */
    class Catalog(
        val entertainments: JSONArray,
        val devices: JSONArray,
        val lights: JSONArray,
    )

    fun loadCatalog(): Catalog = Catalog(
        entertainments = get("entertainment"),
        devices = get("device"),
        lights = get("light"),
    )

    fun areas(): List<Area> {
        val a = get("entertainment_configuration")
        val out = ArrayList<Area>()
        for (i in 0 until a.length()) {
            val it = a.optJSONObject(i) ?: continue
            val id = it.optString("id").takeIf { s -> s.isNotEmpty() } ?: continue
            val name = it.optJSONObject("metadata")?.optString("name") ?: id
            val ch = it.optJSONArray("channels") ?: JSONArray()
            out.add(Area(id, name, ch))
        }
        return out
    }

    /** Fetches a single entertainment area by id (with strict path-safety validation). */
    fun area(id: String, close: Boolean = true): Area? {
        val safeId = id.trim()
        if (safeId.isEmpty() || '/' in safeId || '?' in safeId || '#' in safeId || ".." in safeId) return null
        val arr = get("entertainment_configuration/$safeId", close = close)
        val it = arr.optJSONObject(0) ?: return null
        val foundId = it.optString("id").takeIf { s -> s.isNotEmpty() } ?: return null
        val name = it.optJSONObject("metadata")?.optString("name") ?: foundId
        val ch = it.optJSONArray("channels") ?: JSONArray()
        return Area(foundId, name, ch)
    }

    /** channel_id -> light (device) name */
    fun channelNames(area: Area, catalog: Catalog? = null): Map<Int, String> {
        val ents = (catalog?.entertainments ?: get("entertainment")).let { a ->
            buildMap {
                for (i in 0 until a.length()) {
                    val e = a.optJSONObject(i) ?: continue
                    val id = e.optString("id").takeIf { it.isNotEmpty() } ?: continue
                    put(id, e)
                }
            }
        }
        val devs = (catalog?.devices ?: get("device")).let { a ->
            buildMap {
                for (i in 0 until a.length()) {
                    val d = a.optJSONObject(i) ?: continue
                    val id = d.optString("id").takeIf { it.isNotEmpty() } ?: continue
                    put(id, d)
                }
            }
        }
        val out = HashMap<Int, String>()
        for (i in 0 until area.channels.length()) {
            val ch = area.channels.optJSONObject(i) ?: continue
            if (!ch.has("channel_id")) continue
            val members = ch.optJSONArray("members") ?: continue
            if (members.length() == 0) continue
            val eRid = members.optJSONObject(0)?.optJSONObject("service")?.optString("rid")?.takeIf { it.isNotEmpty() } ?: continue
            val e = ents[eRid] ?: continue
            val dRid = e.optJSONObject("owner")?.optString("rid")?.takeIf { it.isNotEmpty() } ?: continue
            val d = devs[dRid] ?: continue
            val name = d.optJSONObject("metadata")?.optString("name")?.takeIf { it.isNotEmpty() } ?: continue
            out[ch.getInt("channel_id")] = name
        }
        return out
    }

    /** Gradient lights in an area (light name -> CLIP light id) that accept 5 colour points via REST. */
    fun gradientLights(area: Area, catalog: Catalog? = null): Map<String, String> {
        val ids = lightIds(area, catalog)
        val devs = (catalog?.devices ?: get("device")).let { a ->
            buildMap {
                for (i in 0 until a.length()) {
                    val d = a.optJSONObject(i) ?: continue
                    val id = d.optString("id").takeIf { it.isNotEmpty() } ?: continue
                    val name = d.optJSONObject("metadata")?.optString("name")?.takeIf { it.isNotEmpty() } ?: continue
                    put(id, name)
                }
            }
        }
        val lights = catalog?.lights ?: get("light")
        val out = HashMap<String, String>()
        for (i in 0 until lights.length()) {
            val l = lights.optJSONObject(i) ?: continue
            val lid = l.optString("id").takeIf { it.isNotEmpty() } ?: continue
            if (lid !in ids) continue
            if ((l.optJSONObject("gradient")?.optInt("points_capable", 0) ?: 0) < 5) continue
            val ownerRid = l.optJSONObject("owner")?.optString("rid")?.takeIf { it.isNotEmpty() } ?: continue
            val name = devs[ownerRid] ?: continue
            out[name] = lid
        }
        return out
    }

    /** light (device) name -> (model id, product name) for the lights of an area */
    fun lightProducts(area: Area, catalog: Catalog? = null): Map<String, Pair<String, String>> {
        val names = channelNames(area, catalog).values.toSet()
        val devs = catalog?.devices ?: get("device")
        val out = HashMap<String, Pair<String, String>>()
        for (i in 0 until devs.length()) {
            val d = devs.optJSONObject(i) ?: continue
            val n = d.optJSONObject("metadata")?.optString("name")?.takeIf { it.isNotEmpty() } ?: continue
            if (n !in names) continue
            val pd = d.optJSONObject("product_data") ?: continue
            out[n] = pd.optString("model_id") to pd.optString("product_name")
        }
        return out
    }

    /** Sends a CLIP v2 identify blink to the light matching [lightName] verbatim inside [area]. */
    fun identifyLight(area: Area, lightName: String): Boolean {
        if (lightName.isBlank()) return false
        val cat = loadCatalog()
        val ids = lightIds(area, cat)
        if (ids.isEmpty()) return false
        val devs = cat.devices
        val matchingOwners = HashSet<String>()
        for (i in 0 until devs.length()) {
            val d = devs.optJSONObject(i) ?: continue
            val id = d.optString("id").takeIf { it.isNotEmpty() } ?: continue
            val name = d.optJSONObject("metadata")?.optString("name")?.takeIf { it.isNotEmpty() } ?: continue
            if (name == lightName) matchingOwners.add(id)
        }
        if (matchingOwners.isEmpty()) return false
        val lights = cat.lights
        val targetLightIds = ArrayList<String>()
        for (i in 0 until lights.length()) {
            val l = lights.optJSONObject(i) ?: continue
            val lid = l.optString("id").takeIf { it.isNotEmpty() } ?: continue
            if (lid !in ids) continue
            val ownerRid = l.optJSONObject("owner")?.optString("rid")?.takeIf { it.isNotEmpty() } ?: continue
            if (ownerRid in matchingOwners) targetLightIds.add(lid)
        }
        if (targetLightIds.isEmpty()) return false
        var ok = false
        val payload = JSONObject().put("identify", JSONObject().put("action", "identify"))
        for (lid in targetLightIds) {
            val resp = runCatching { put("light/$lid", payload, close = true) }.getOrNull()
            if (resp != null && resp.code in 200..299) ok = true
        }
        return ok
    }

    // ------------------------------------------------------------------ snapshot / restore
    class Snapshot(val scenes: List<String>, val lights: Map<String, JSONObject>)

    /** Light ids (CLIP v2 "light" resources) that belong to the channels of an area. */
    fun lightIds(area: Area, catalog: Catalog? = null): Set<String> {
        val ents = (catalog?.entertainments ?: get("entertainment")).let { a ->
            buildMap {
                for (i in 0 until a.length()) {
                    val e = a.optJSONObject(i) ?: continue
                    val id = e.optString("id").takeIf { it.isNotEmpty() } ?: continue
                    put(id, e)
                }
            }
        }
        val lights = catalog?.lights ?: get("light")
        val byOwner = buildMap {
            for (i in 0 until lights.length()) {
                val l = lights.optJSONObject(i) ?: continue
                val ownerRid = l.optJSONObject("owner")?.optString("rid")?.takeIf { it.isNotEmpty() } ?: continue
                val lid = l.optString("id").takeIf { it.isNotEmpty() } ?: continue
                put(ownerRid, lid)
            }
        }
        val out = HashSet<String>()
        for (i in 0 until area.channels.length()) {
            val members = area.channels.optJSONObject(i)?.optJSONArray("members") ?: continue
            for (m in 0 until members.length()) {
                val eRid = members.optJSONObject(m)?.optJSONObject("service")?.optString("rid")?.takeIf { it.isNotEmpty() } ?: continue
                val e = ents[eRid] ?: continue
                val ownerRid = e.optJSONObject("owner")?.optString("rid")?.takeIf { it.isNotEmpty() } ?: continue
                byOwner[ownerRid]?.let { out.add(it) }
            }
        }
        return out
    }

    /** Remember active scenes touching these lights and each light's own state. */
    fun snapshot(area: Area, catalog: Catalog? = null): Snapshot {
        val ids = lightIds(area, catalog)
        val scenes = get("scene")
        val active = ArrayList<String>()
        for (i in 0 until scenes.length()) {
            val s = scenes.optJSONObject(i) ?: continue
            val sid = s.optString("id").takeIf { it.isNotEmpty() } ?: continue
            if (s.optJSONObject("status")?.optString("active", "inactive") == "inactive") continue
            val acts = s.optJSONArray("actions") ?: continue
            val touches = (0 until acts.length()).any {
                acts.optJSONObject(it)?.optJSONObject("target")?.optString("rid") in ids
            }
            if (touches) active.add(sid)
        }
        val states = HashMap<String, JSONObject>()
        val lights = catalog?.lights ?: get("light")
        for (i in 0 until lights.length()) {
            val l = lights.optJSONObject(i) ?: continue
            val lid = l.optString("id").takeIf { it.isNotEmpty() } ?: continue
            if (lid !in ids) continue
            val onObj = l.optJSONObject("on") ?: continue
            val isOn = onObj.optBoolean("on", false)
            val st = JSONObject().put("on", JSONObject().put("on", isOn))
            l.optJSONObject("dimming")?.optDouble("brightness", Double.NaN)?.takeIf { it.isFinite() }?.let {
                st.put("dimming", JSONObject().put("brightness", it))
            }
            val mirek = l.optJSONObject("color_temperature")?.opt("mirek")
            val mirekValid = l.optJSONObject("color_temperature")?.optBoolean("mirek_valid", false) == true
            if (mirek is Number && mirekValid) st.put("color_temperature", JSONObject().put("mirek", mirek))
            else l.optJSONObject("color")?.optJSONObject("xy")?.let { st.put("color", JSONObject().put("xy", it)) }
            l.optJSONObject("gradient")?.optJSONArray("points")?.takeIf { it.length() > 0 }?.let { st.put("gradient", JSONObject().put("points", it)) }
            states[lid] = st
        }
        return Snapshot(active, states)
    }

    /** After streaming: recall the scenes that were active, otherwise write back each light's state. */
    fun restore(s: Snapshot, delayMs: Long = 300L) {
        if (delayMs > 0) Thread.sleep(delayMs)
        if (s.scenes.isNotEmpty()) {
            for (id in s.scenes) {
                runCatching { put("scene/$id", JSONObject().put("recall", JSONObject().put("action", "active")), close = true) }
            }
            return
        }
        for ((id, st) in s.lights) {
            runCatching {
                if (st.optJSONObject("on")?.optBoolean("on", false) != true) {
                    put("light/$id", JSONObject().put("on", JSONObject().put("on", false)), close = true)
                } else {
                    put("light/$id", st, close = true)
                }
            }
        }
    }

    companion object {
        /** mDNS (_hue._tcp), falling back to the Hue cloud discovery endpoint. */
        fun discover(ctx: Context, timeoutMs: Long = 5000): String? {
            val wifi = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val lock = wifi.createMulticastLock("ambihue").apply { setReferenceCounted(false); acquire() }
            val nsd = ctx.getSystemService(Context.NSD_SERVICE) as NsdManager
            val latch = CountDownLatch(1)
            val resolving = java.util.concurrent.atomic.AtomicBoolean(false)
            val found = java.util.concurrent.atomic.AtomicReference<String?>(null)
            val listener = object : NsdManager.DiscoveryListener {
                override fun onServiceFound(s: NsdServiceInfo) {
                    if (found.get() != null || !resolving.compareAndSet(false, true)) return
                    @Suppress("DEPRECATION")
                    nsd.resolveService(s, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(si: NsdServiceInfo, e: Int) {
                            resolving.set(false)
                        }
                        override fun onServiceResolved(si: NsdServiceInfo) {
                            @Suppress("DEPRECATION")
                            val addrs = if (android.os.Build.VERSION.SDK_INT >= 34) si.hostAddresses else listOfNotNull(si.host)
                            val best = addrs.firstOrNull { it is java.net.Inet4Address } ?: addrs.firstOrNull()
                            val h = best?.hostAddress?.substringBefore('%')
                            val safeIp = h?.takeIf { Net.isLocalLanIpLiteral(it) }?.let { Net.normalizeIpLiteral(it) }
                            if (safeIp != null && found.compareAndSet(null, safeIp)) latch.countDown()
                            resolving.set(false)
                        }
                    })
                }
                override fun onDiscoveryStarted(t: String) {}
                override fun onDiscoveryStopped(t: String) {}
                override fun onServiceLost(s: NsdServiceInfo) {}
                override fun onStartDiscoveryFailed(t: String, e: Int) { latch.countDown() }
                override fun onStopDiscoveryFailed(t: String, e: Int) {}
            }
            try {
                nsd.discoverServices("_hue._tcp", NsdManager.PROTOCOL_DNS_SD, listener)
                latch.await(timeoutMs, TimeUnit.MILLISECONDS)
                runCatching { nsd.stopServiceDiscovery(listener) }
            } finally {
                lock.release()
            }
            found.get()?.let { return it }
            return runCatching {
                val c = URL("https://discovery.meethue.com").openConnection() as HttpURLConnection
                try {
                    c.connectTimeout = 4000
                    c.readTimeout = 4000
                    c.requestMethod = "GET"
                    if (c.responseCode !in 200..299) return@runCatching null
                    val text = c.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    val ip = JSONArray(text).optJSONObject(0)?.optString("internalipaddress")
                    ip?.takeIf { Net.isLocalLanIpLiteral(it) }?.let { Net.normalizeIpLiteral(it) }
                } finally {
                    runCatching { c.disconnect() }
                }
            }.getOrNull()
        }
    }
}

/** Hue Entertainment streaming: DTLS 1.2 PSK (BouncyCastle) + HueStream v2 packets on UDP 2100. */
class HueStream(
    private val hue: Hue,
    private val area: Hue.Area,
    private val clientKeyHex: String,
    private val catalog: Hue.Catalog? = null,
) {
    private val areaId = area.id
    private val areaIdBytes = areaId.toByteArray(Charsets.US_ASCII)
    private var sendBuf = ByteArray(0)
    private var snapshot: Hue.Snapshot? = null
    private var dtls: DTLSTransport? = null
    private var socket: DatagramSocket? = null
    private var seq = 0

    fun start() {
        val appKey = hue.appKey?.takeIf { it.isNotBlank() } ?: throw IllegalStateException("Hue app key missing")
        val psk = decodeClientKey(clientKeyHex)
        val client = createDtlsClient(appKey, psk)
        snapshot = runCatching { hue.snapshot(area, catalog) }.getOrNull()
        val r = hue.put("entertainment_configuration/$areaId", JSONObject().put("action", "start"), close = true)
        if (r.code !in 200..299) throw IllegalStateException("start streaming failed (HTTP ${r.code})")
        try {
            Thread.sleep(200)
            // the bridge opens its DTLS port a moment after "start" – retry the handshake a few times
            var last: Exception? = null
            val targetHost = Net.normalizeIpLiteral(hue.ip) ?: hue.ip.trim().substringBefore('%').removeSurrounding("[", "]")
            for (attempt in 0 until 3) {
                val s = DatagramSocket()
                try {
                    s.connect(InetAddress.getByName(targetHost), 2100)
                    s.soTimeout = DTLS_HANDSHAKE_TIMEOUT_MS
                    dtls = DTLSClientProtocol().connect(client, UDPTransport(s, 1400))
                    socket = s
                    return
                } catch (e: Exception) {
                    runCatching { s.close() }
                    last = e
                    if (attempt < 2) Thread.sleep(400L * (attempt + 1))
                }
            }
            throw last ?: IllegalStateException("DTLS handshake failed")
        } catch (t: Throwable) {
            val wasInterrupted = t is InterruptedException || Thread.interrupted()
            runCatching { hue.put("entertainment_configuration/$areaId", JSONObject().put("action", "stop"), close = true) }
            snapshot?.let { runCatching { hue.restore(it) } }
            snapshot = null
            if (wasInterrupted) Thread.currentThread().interrupt()
            throw t
        }
    }

    /** channels: id -> r,g,b in 0..1 */
    fun send(channels: Map<Int, FloatArray>) {
        val (buf, len) = encodePacket(areaIdBytes, seq++, channels, sendBuf)
        sendBuf = buf
        dtls?.send(buf, 0, len)
    }

    fun stop() {
        runCatching { dtls?.close() }
        runCatching { socket?.close() }
        dtls = null; socket = null
        val wasInterrupted = Thread.interrupted()
        try {
            runCatching { hue.put("entertainment_configuration/$areaId", JSONObject().put("action", "stop"), close = true) }
            snapshot?.let { runCatching { hue.restore(it) } }
            snapshot = null
        } finally {
            if (wasInterrupted) Thread.currentThread().interrupt()
        }
    }

    companion object {
        private val MAGIC = "HueStream".toByteArray(Charsets.US_ASCII)
        /** Explicit finite handshake timeout so BouncyCastle never waits forever (default is 0 = infinite). */
        internal const val DTLS_HANDSHAKE_TIMEOUT_MS = 5_000
        internal const val DTLS_HANDSHAKE_RESEND_MS = 500

        internal fun createDtlsClient(appKey: String, psk: ByteArray): PSKTlsClient {
            val crypto = BcTlsCrypto(Net.secureRandom)
            return object : PSKTlsClient(crypto, BasicTlsPSKIdentity(appKey, psk)) {
                override fun getSupportedVersions(): Array<ProtocolVersion> = ProtocolVersion.DTLSv12.only()
                override fun getSupportedCipherSuites(): IntArray = intArrayOf(
                    CipherSuite.TLS_PSK_WITH_AES_128_GCM_SHA256,
                    CipherSuite.TLS_PSK_WITH_AES_256_GCM_SHA384,
                )
                override fun getHandshakeTimeoutMillis(): Int = DTLS_HANDSHAKE_TIMEOUT_MS
                override fun getHandshakeResendTimeMillis(): Int = DTLS_HANDSHAKE_RESEND_MS
            }
        }

        internal fun decodeClientKey(hexRaw: String): ByteArray {
            val clean = hexRaw.trim()
            require(clean.length >= 2 && clean.length % 2 == 0) { "invalid Hue client key length" }
            return ByteArray(clean.length / 2) { i ->
                val hi = clean[i * 2].digitToIntOrNull(16) ?: throw IllegalArgumentException("invalid Hue client key hex")
                val lo = clean[i * 2 + 1].digitToIntOrNull(16) ?: throw IllegalArgumentException("invalid Hue client key hex")
                ((hi shl 4) or lo).toByte()
            }
        }

        internal fun encodePacket(
            areaIdBytes: ByteArray,
            seq: Int,
            channels: Map<Int, FloatArray>,
            reuse: ByteArray? = null,
        ): Pair<ByteArray, Int> {
            val len = 16 + areaIdBytes.size + 7 * channels.size
            val buf = if (reuse != null && reuse.size >= len) reuse else ByteArray(len)
            MAGIC.copyInto(buf, 0)
            buf[9] = 2; buf[10] = 0; buf[11] = (seq and 0xFF).toByte()
            buf[12] = 0; buf[13] = 0; buf[14] = 0; buf[15] = 0
            areaIdBytes.copyInto(buf, 16)
            var o = 16 + areaIdBytes.size
            for ((cid, c) in channels) {
                buf[o++] = cid.toByte()
                for (i in 0..2) {
                    val raw = c.getOrElse(i) { 0f }
                    val safe = if (raw.isFinite()) raw.coerceIn(0f, 1f) else 0f
                    val x = (safe * 65535f).toInt()
                    buf[o++] = (x shr 8).toByte()
                    buf[o++] = (x and 0xFF).toByte()
                }
            }
            return buf to len
        }
    }
}
