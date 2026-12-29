package io.github.doc_clemens.ambihue

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.HttpsURLConnection

/**
 * Minimal Philips JointSPACE v6 client (https port 1926, HTTP digest auth).
 * Only *reads* Ambilight data – writing via this API is slow and can crash the TV's API service.
 */
class JointSpace(
    var host: String,
    var user: String? = null,
    var pass: String? = null,
    private val port: Int = 1926,
    private val scheme: String = "https",
    certPin: String? = null,
    onCertPin: ((String) -> Unit)? = null,
) {

    data class Resp(val code: Int, val body: String) {
        fun json(): JSONObject? = runCatching { JSONObject(body) }.getOrNull()
    }

    private var realm: String? = null
    private var nonce: String? = null
    private var opaque: String? = null
    private var qop: String? = null
    private var nc = 0
    private var cachedHa1Key: String? = null
    private var cachedHa1: String? = null
    private var cachedHa2Method: String? = null
    private var cachedHa2Uri: String? = null
    private var cachedHa2: String? = null
    private val md5Digest: MessageDigest = MessageDigest.getInstance("MD5")
    private val cnonceBytes = ByteArray(8)
    private val sslFactory by lazy { Net.sslFactoryPinned(certPin, onCertPin) }

    fun get(path: String) = request("GET", path, null)
    fun post(path: String, body: JSONObject) = request("POST", path, body.toString())

    @Synchronized
    fun request(method: String, path: String, body: String?, retry: Boolean = true): Resp {
        val uri = "/6/" + path.trimStart('/')
        val c = URL("$scheme://${hostForUrl()}:$port$uri").openConnection() as HttpURLConnection
        try {
            if (c is HttpsURLConnection) {
                c.sslSocketFactory = sslFactory
                c.hostnameVerifier = Net.anyHost
            }
            c.connectTimeout = 3000
            c.readTimeout = 3000
            c.requestMethod = method
            if (user != null && nonce != null) c.setRequestProperty("Authorization", authHeader(method, uri))
            if (body != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = c.responseCode
            if (code == 401 && user != null && retry) {
                val chal = c.getHeaderField("WWW-Authenticate")
                runCatching { c.errorStream?.use { it.readBytes() } }
                if (chal != null && chal.startsWith("Digest", true)) {
                    parseChallenge(chal)
                    return request(method, path, body, false)
                }
            }
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            return Resp(code, text)
        } catch (e: java.net.ConnectException) {
            runCatching { c.disconnect() }
            if (isLoopbackHost(host)) throw LocalTvConnectException(e)
            throw e
        } catch (e: Exception) {
            runCatching { c.disconnect() }
            throw e
        }
    }

    class LocalTvConnectException(cause: java.net.ConnectException) : java.net.ConnectException(cause.message) {
        init { initCause(cause) }
    }

    private fun hostForUrl() = if (host.contains(':')) "[$host]" else host

    private fun parseChallenge(h: String) {
        val m = CHALLENGE_REGEX.findAll(h.substringAfter(' ')).associate {
            it.groupValues[1] to (if (it.groupValues[2].isNotEmpty()) it.groupValues[2] else it.groupValues[3])
        }
        realm = m["realm"]; nonce = m["nonce"]; opaque = m["opaque"]; qop = m["qop"]; nc = 0
        cachedHa1Key = null; cachedHa1 = null
    }

    private fun md5(s: String): String {
        md5Digest.reset()
        return Net.toHex(md5Digest.digest(s.toByteArray(Charsets.UTF_8)))
    }

    private fun ha1(): String {
        val key = "$user:$realm:$pass"
        val cached = cachedHa1
        if (cached != null && key == cachedHa1Key) return cached
        return md5(key).also {
            cachedHa1Key = key
            cachedHa1 = it
        }
    }

    private fun ha2(method: String, uri: String): String {
        val cached = cachedHa2
        if (cached != null && method == cachedHa2Method && uri == cachedHa2Uri) return cached
        return md5("$method:$uri").also {
            cachedHa2Method = method
            cachedHa2Uri = uri
            cachedHa2 = it
        }
    }

    private fun authHeader(method: String, uri: String): String {
        val ha1Val = ha1()
        val ha2Val = ha2(method, uri)
        nc++
        val ncs = String.format(Locale.US, "%08x", nc)
        Net.secureRandom.nextBytes(cnonceBytes)
        val cnonce = Net.toHex(cnonceBytes)
        val response = if (qop != null) md5("$ha1Val:$nonce:$ncs:$cnonce:auth:$ha2Val") else md5("$ha1Val:$nonce:$ha2Val")
        val sb = StringBuilder(220)
        sb.append("Digest username=\"").append(user)
            .append("\", realm=\"").append(realm)
            .append("\", nonce=\"").append(nonce)
            .append("\", uri=\"").append(uri)
            .append("\", response=\"").append(response)
            .append("\", algorithm=MD5")
        if (qop != null) sb.append(", qop=auth, nc=").append(ncs).append(", cnonce=\"").append(cnonce).append('"')
        if (opaque != null) sb.append(", opaque=\"").append(opaque).append('"')
        return sb.toString()
    }

    // ------------------------------------------------------------------ pairing
    class Pending(val deviceId: String, val authKey: String, val timestamp: Long)

    private fun device(id: String) = JSONObject()
        .put("device_name", "AmbiHueSync").put("device_os", "Android").put("app_name", "AmbiHueSync")
        .put("type", "native").put("app_id", "app.id").put("id", id)

    /** Step 1: the TV shows a 4-digit PIN for ~60 s. Tries least-privilege ["read"] first. */
    fun pairRequest(): Pending {
        val chars = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        val id = buildString(16) {
            repeat(16) { append(chars[Net.secureRandom.nextInt(chars.length)]) }
        }
        user = null
        val scopesToTry = listOf(listOf("read"), listOf("read", "write", "control"))
        var lastCode = -1
        for (scope in scopesToTry) {
            val r = post("pair/request", JSONObject().put("scope", JSONArray(scope)).put("device", device(id)))
            lastCode = r.code
            val j = r.json()
            if (r.code == 200 && j != null && j.has("auth_key") && j.has("timestamp")) {
                return Pending(id, j.getString("auth_key"), j.getLong("timestamp"))
            }
        }
        throw IllegalStateException("pair/request failed (HTTP $lastCode)")
    }

    /** Step 2: sign timestamp+PIN with the shared Philips key (public, from the Pylips project). */
    fun pairGrant(p: Pending, pin: String): Boolean {
        val key = Base64.getDecoder().decode(SECRET)
        val mac = Mac.getInstance("HmacSHA1").apply { init(SecretKeySpec(key, "HmacSHA1")) }
        val hex = Net.toHex(mac.doFinal("${p.timestamp}$pin".toByteArray(Charsets.UTF_8)))
        val sig = Base64.getEncoder().encodeToString(hex.toByteArray(Charsets.UTF_8))
        val auth = JSONObject().put("auth_AppId", "1").put("pin", pin).put("auth_timestamp", p.timestamp).put("auth_signature", sig)
        user = p.deviceId; pass = p.authKey; nonce = null
        cachedHa1Key = null; cachedHa1 = null
        val r = post("pair/grant", JSONObject().put("auth", auth).put("device", device(p.deviceId)))
        return r.code == 200
    }

    // ------------------------------------------------------------------ ambilight
    /** Colours per (side, index) as r,g,b floats 0..1. */
    fun readLayer(endpoint: String): Map<Pair<String, Int>, FloatArray> {
        val j = get("ambilight/$endpoint").json()?.optJSONObject("layer1") ?: return emptyMap()
        val out = HashMap<Pair<String, Int>, FloatArray>()
        for (side in j.keys()) {
            val zs = j.optJSONObject(side) ?: continue
            for (i in zs.keys()) {
                val idx = i.toIntOrNull() ?: continue
                val c = zs.optJSONObject(i) ?: continue
                val r = c.optInt("r", 0).coerceIn(0, 255) / 255f
                val g = c.optInt("g", 0).coerceIn(0, 255) / 255f
                val b = c.optInt("b", 0).coerceIn(0, 255) / 255f
                out[side to idx] = floatArrayOf(r, g, b)
            }
        }
        return out
    }

    fun topology(): JSONObject? = get("ambilight/topology").json()

    /** (style node, "off" child) from the TV's settings menu; node ids differ per model, so look them up by name. */
    private fun findStyleNodes(): Pair<Long, Long>? {
        styleNodesByHost[host]?.let { return it }
        val r = get("menuitems/settings/structure")
        val root = r.json()?.optJSONObject("node")
        if (root == null) { debug("structure HTTP ${r.code}"); return null }
        fun find(n: JSONObject, ctx: String): JSONObject? {
            if (n.optString("context") == ctx) return n
            val kids = n.optJSONObject("data")?.optJSONArray("nodes") ?: return null
            for (i in 0 until kids.length()) {
                val kid = kids.optJSONObject(i) ?: continue
                find(kid, ctx)?.let { return it }
            }
            return null
        }
        val style = find(root, "ambilight_style") ?: return null.also { debug("structure: no ambilight_style node") }
        val off = find(style, "ambilight_off") ?: return null.also { debug("structure: no ambilight_off node") }
        val styleId = style.optLong("node_id", -1L).takeIf { it > 0L } ?: return null
        val offId = off.optLong("node_id", -1L).takeIf { it > 0L } ?: return null
        debug("style node $styleId, off node $offId")
        return (styleId to offId).also { styleNodesByHost[host] = it }
    }

    /**
     * true/false if the TV says whether Ambilight is on, null if unknown.
     * Primary source: the active child of the "Ambilight style" menu node (reliable on Google TV models,
     * where ambilight/currentconfiguration and ambilight/power stay "OFF").
     */
    fun ambilightOn(): Boolean? {
        findStyleNodes()?.let { (style, off) ->
            val body = JSONObject().put("nodes", JSONArray().put(JSONObject().put("nodeid", style)))
            val r = post("menuitems/settings/current", body)
            val active = r.json()?.optJSONArray("values")
                ?.optJSONObject(0)?.optJSONObject("value")?.optJSONObject("data")?.optLong("activenode_id", -1L) ?: -1L
            debug("style active=$active (http ${r.code})")
            if (active > 0) return active != off
        }
        val style = get("ambilight/currentconfiguration").json()?.optString("styleName")?.takeIf { it.isNotEmpty() } ?: return null
        return !style.equals("OFF", true)
    }

    private fun debug(msg: String) {
        if (msg != lastDebug) { lastDebug = msg; android.util.Log.d("AmbiHue", "tv: $msg") }
    }

    companion object {
        private val CHALLENGE_REGEX = Regex("""(\w+)=(?:"([^"]*)"|([^,\s]*))""")
        /** Cached per host: the menu structure is ~100 kB and does not change. */
        private val styleNodesByHost = ConcurrentHashMap<String, Pair<Long, Long>>()
        @Volatile private var lastDebug: String? = null
        const val SECRET = "ZmVay1EQVFOaZhwQ4Kv81ypLAZNczV9sG4KkseXWn1NEk6cXmPKO/MCa9sryslvLCFMnNe4Z4CPXzToowvhHvA=="

        internal fun isLoopbackHost(host: String?): Boolean {
            val h = host?.trim()?.removeSurrounding("[", "]")?.lowercase(Locale.US) ?: return false
            return h == "127.0.0.1" || h == "::1" || h == "localhost"
        }
    }
}
