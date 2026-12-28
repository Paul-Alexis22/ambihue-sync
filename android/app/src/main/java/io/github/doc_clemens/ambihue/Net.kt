package io.github.doc_clemens.ambihue

import java.net.InetAddress
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Locale
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/** Network, TLS TOFU pinning, and local-IP validation helpers. */
object Net {
    val secureRandom: SecureRandom = SecureRandom()
    private val HEX_CHARS = "0123456789abcdef".toCharArray()
    private val IPV4_LITERAL = Regex("^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$")
    private val IPV6_LITERAL = Regex("^[0-9a-fA-F:.]{2,45}$")
    private val ZONE_ID_SAFE = Regex("^[a-zA-Z0-9._-]{1,32}$")
    private val SHA256_HEX = Regex("^[0-9a-f]{64}$")

    /**
     * Hostname verification is paired with strict X.509 SHA-256 TOFU certificate pinning in
     * [sslFactoryPinned] because local Hue bridges and Philips TVs use self-signed certs
     * whose CN/SAN does not match LAN IP literals.
     */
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

    fun normalizeCertPin(raw: String?): String? {
        val clean = raw?.trim()?.lowercase(Locale.US) ?: return null
        return if (SHA256_HEX.matches(clean)) clean else null
    }

    fun certSha256(cert: X509Certificate): String =
        toHex(MessageDigest.getInstance("SHA-256").digest(cert.encoded))

    /**
     * Builds an [SSLSocketFactory] enforcing Trust-On-First-Use (TOFU) X.509 SHA-256 pinning.
     *
     * - When [expectedSha256] is set, the peer leaf certificate MUST match it (constant-time).
     * - When [expectedSha256] is null, [onFirstSeen] captures the fingerprint on first contact
     *   (pairing or transparent upgrade from a pre-TOFU install), and subsequent handshakes on
     *   the same factory enforce that captured fingerprint.
     * - If both [expectedSha256] and [onFirstSeen] are null, all untrusted peers are rejected.
     */
    fun sslFactoryPinned(
        expectedSha256: String?,
        onFirstSeen: ((String) -> Unit)? = null,
    ): SSLSocketFactory {
        val pinned = java.util.concurrent.atomic.AtomicReference(normalizeCertPin(expectedSha256))
        val lock = Any()
        val tm = arrayOf<TrustManager>(object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                throw CertificateException("client authentication not supported")
            }

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                if (chain.isNullOrEmpty()) throw CertificateException("empty server certificate chain")
                val actual = certSha256(chain[0])
                val current = synchronized(lock) {
                    val existing = pinned.get()
                    if (existing != null) {
                        existing
                    } else if (onFirstSeen != null) {
                        pinned.set(actual)
                        onFirstSeen(actual)
                        actual
                    } else {
                        null
                    }
                } ?: throw CertificateException("server TLS certificate is not pinned")
                val ok = MessageDigest.isEqual(
                    actual.toByteArray(Charsets.US_ASCII),
                    current.toByteArray(Charsets.US_ASCII),
                )
                if (!ok) throw CertificateException("TLS certificate fingerprint mismatch")
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
        })
        return SSLContext.getInstance("TLS").apply { init(null, tm, secureRandom) }.socketFactory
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

    /** True for loopback, RFC1918 private, link-local, or IPv6 ULA (`fc00::/7`) IP literals. */
    fun isLocalIpLiteral(raw: String?): Boolean {
        val ip = normalizeIpLiteral(raw) ?: return false
        val addr = runCatching { InetAddress.getByName(ip) }.getOrNull() ?: return false
        if (addr.isAnyLocalAddress || addr.isMulticastAddress) return false
        if (addr.isLoopbackAddress || addr.isSiteLocalAddress || addr.isLinkLocalAddress) return true
        val bytes = addr.address
        return bytes.size == 16 && (bytes[0].toInt() and 0xfe) == 0xfc // IPv6 ULA fc00::/7
    }

    /**
     * True for private LAN / link-local / IPv6 ULA IP literals suitable for an external LAN device
     * such as a Philips Hue bridge (excludes loopback and cloud metadata `169.254.169.254`).
     */
    fun isLocalLanIpLiteral(raw: String?): Boolean {
        val ip = normalizeIpLiteral(raw) ?: return false
        val addr = runCatching { InetAddress.getByName(ip) }.getOrNull() ?: return false
        if (addr.isAnyLocalAddress || addr.isMulticastAddress || addr.isLoopbackAddress) return false
        val bytes = addr.address
        if (bytes.size == 4 &&
            (bytes[0].toInt() and 0xFF) == 169 &&
            (bytes[1].toInt() and 0xFF) == 254 &&
            (bytes[2].toInt() and 0xFF) == 169 &&
            (bytes[3].toInt() and 0xFF) == 254
        ) return false
        if (addr.isSiteLocalAddress || addr.isLinkLocalAddress) return true
        return bytes.size == 16 && (bytes[0].toInt() and 0xfe) == 0xfc // IPv6 ULA fc00::/7
    }

    fun t(fr: String, en: String): String =
        if (Locale.getDefault().language == "fr") fr else en
}
