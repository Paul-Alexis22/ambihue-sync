package io.github.doc_clemens.ambihue

import java.net.InetAddress
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/** The TV and the Hue bridge both use self-signed certificates on the local network. */
object Net {
    val secureRandom: SecureRandom = SecureRandom()
    private val HEX_CHARS = "0123456789abcdef".toCharArray()
    private val IPV4_LITERAL = Regex("^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$")
    private val IPV6_LITERAL = Regex("^[0-9a-fA-F:.]{2,45}$")
    private val ZONE_ID_SAFE = Regex("^[a-zA-Z0-9._-]{1,32}$")

    private val trustAll = arrayOf<TrustManager>(object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
    })

    val sslFactory: SSLSocketFactory by lazy {
        SSLContext.getInstance("TLS").apply { init(null, trustAll, secureRandom) }.socketFactory
    }
    val anyHost = HostnameVerifier { _, _ -> true }

    fun toHex(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = HEX_CHARS[v ushr 4]
            out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(out)
    }

    fun normalizeIpLiteral(raw: String?): String? {
        val trimmed = raw?.trim()?.removeSurrounding("[", "]") ?: return null
        val zoneIdx = trimmed.indexOf('%')
        val ip = if (zoneIdx >= 0) {
            val zone = trimmed.substring(zoneIdx + 1)
            if (!ZONE_ID_SAFE.matches(zone)) return null
            trimmed.substring(0, zoneIdx)
        } else {
            trimmed
        }
        if (ip.isEmpty()) return null
        val v4 = IPV4_LITERAL.matchEntire(ip)
        if (v4 != null) {
            for (g in 1..4) if ((v4.groupValues[g].toIntOrNull() ?: 256) !in 0..255) return null
            return ip
        }
        if (':' in ip && IPV6_LITERAL.matches(ip)) return ip
        return null
    }

    fun isLocalIpLiteral(raw: String?): Boolean {
        val ip = normalizeIpLiteral(raw) ?: return false
        val addr = runCatching { InetAddress.getByName(ip) }.getOrNull() ?: return false
        if (addr.isAnyLocalAddress || addr.isMulticastAddress) return false
        if (addr.isLoopbackAddress || addr.isSiteLocalAddress || addr.isLinkLocalAddress) return true
        val bytes = addr.address
        return bytes.size == 16 && (bytes[0].toInt() and 0xfe) == 0xfc // IPv6 ULA fc00::/7
    }

    fun t(fr: String, en: String): String =
        if (java.util.Locale.getDefault().language == "fr") fr else en
}
