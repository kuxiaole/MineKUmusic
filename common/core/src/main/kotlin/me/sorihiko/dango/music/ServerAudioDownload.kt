package me.sorihiko.dango.music

import me.sorihiko.dango.DangoLogger
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.net.URL
import java.util.Locale

/** Channel audio never inherits the player's personal NetEase credentials. */
internal object ServerAudioDownload {
    private val cdnDomains = listOf("music.126.net", "music.163.com", "qqmusic.qq.com", "tc.qq.com")

    // Signed URLs and exception messages can contain account-specific parameters.
    private fun rejected(reason: String): Nothing? {
        DangoLogger.warn("Server audio download failed: {}", reason)
        return null
    }

    fun read(address: String, active: () -> Boolean): ByteArray? = try {
        read(address, active, { InetAddress.getAllByName(it) }) { it.openConnection() as HttpURLConnection }
    } catch (e: IOException) {
        if (active()) rejected(e.javaClass.simpleName) else null
    }

    internal fun read(address: String, active: () -> Boolean,
                      lookup: (String) -> Array<InetAddress>, connect: (URL) -> HttpURLConnection): ByteArray? {
        if (!active()) return null
        var url = approved(address, lookup) ?: return null
        repeat(6) {
            if (!active()) return null
            val connection = connect(url)
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 8000
                connection.readTimeout = 15000
                connection.setRequestProperty("User-Agent", "Mozilla/5.0")
                val status = connection.responseCode
                if (status in 300..399) {
                    val location = connection.getHeaderField("Location") ?: return rejected("HTTP $status without Location")
                    url = redirect(url, location, lookup) ?: return null
                    return@repeat
                }
                if (status !in 200..299) return rejected("HTTP $status")
                connection.inputStream.use { input ->
                    val out = ByteArrayOutputStream()
                    val buffer = ByteArray(65536)
                    while (active()) {
                        val n = input.read(buffer)
                        if (n < 0) return out.toByteArray()
                        if (out.size() + n > 64 * 1024 * 1024) return rejected("audio exceeds 64 MiB")
                        out.write(buffer, 0, n)
                    }
                }
                return null
            } finally { connection.disconnect() }
        }
        return rejected("too many redirects")
    }

    internal fun redirect(current: URL, location: String,
                          lookup: (String) -> Array<InetAddress> = { InetAddress.getAllByName(it) }): URL? =
        try { approved(URL(current, location).toExternalForm(), lookup) } catch (_: Exception) { rejected("invalid redirect") }

    internal fun approved(address: String,
                          lookup: (String) -> Array<InetAddress> = { InetAddress.getAllByName(it) }): URL? {
        if (address.length > 8192 || address.any { it.isISOControl() || it == '\\' }) return rejected("invalid URL")
        return try {
            val uri = URI(address)
            val scheme = uri.scheme?.lowercase(Locale.ROOT)
            if (scheme != "https" && scheme != "http" || uri.userInfo != null) return rejected("invalid scheme or user info")
            val host = uri.host?.lowercase(Locale.ROOT)?.removeSuffix(".") ?: return rejected("invalid host")
            if (uri.port != -1 && uri.port != if (scheme == "https") 443 else 80) return rejected("non-standard port")
            val domain = cdnDomains.firstOrNull { host == it || host.endsWith(".$it") } ?: return rejected("unrecognized CDN")
            val resolved = lookup(host)
            if (resolved.isEmpty()) return rejected("no DNS results for $domain")
            if (resolved.size == 1 && isFakeIpRange(resolved[0])) {
                // A proxy assigns distinct synthetic addresses to different names. Never send
                // plaintext to the benchmark range, or substitute a numeric IP for the TLS host.
                val reference = when (domain) {
                    "qqmusic.qq.com", "tc.qq.com" -> "y.qq.com"
                    "music.163.com" -> "m10.music.126.net"
                    else -> "music.163.com"
                }
                val other = lookup(reference).singleOrNull()
                if (other == null || !isFakeIpRange(other) || other == resolved[0])
                    return rejected("unconfirmed Fake-IP DNS for $domain")
                return URL("https", host, -1, uri.toURL().file)
            }
            if (resolved.any { !isPublicAddress(it) }) return rejected("non-public DNS answer for $domain")
            uri.toURL()
        } catch (e: Exception) { rejected("address check: ${e.javaClass.simpleName}") }
    }

    private fun isFakeIpRange(address: InetAddress): Boolean {
        if (address !is Inet4Address) return false
        val bytes = address.address
        val first = bytes[0].toInt() and 0xff
        val second = bytes[1].toInt() and 0xff
        return first == 198 && second in 18..19
    }

    private fun isPublicAddress(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress
            || address.isSiteLocalAddress || address.isMulticastAddress) return false
        val bytes = address.address
        if (address is Inet4Address) {
            val a = bytes[0].toInt() and 0xff
            val b = bytes[1].toInt() and 0xff
            val c = bytes[2].toInt() and 0xff
            return when {
                a == 0 || a >= 240 || a == 100 && b in 64..127 || a == 192 && b == 0 && c == 0 -> false
                a == 192 && b == 0 && c == 2 || a == 192 && b == 168 -> false
                isFakeIpRange(address) || a == 198 && b == 51 && c == 100 -> false
                a == 203 && b == 0 && c == 113 -> false
                else -> true
            }
        }
        if (address is Inet6Address) {
            val first = bytes[0].toInt() and 0xff
            val second = bytes[1].toInt() and 0xff
            if (first and 0xfe == 0xfc) return false
            if (first == 0x20 && second == 0x01 && bytes[2].toInt() == 0x0d && bytes[3].toInt() == 0xb8) return false
            if (first == 0x00 && second == 0x64 && bytes[2].toInt() and 0xff == 0xff && bytes[3].toInt() and 0xff == 0x9b) return false
            val mapped = (0..9).all { bytes[it].toInt() == 0 } && bytes[10].toInt() == -1 && bytes[11].toInt() == -1
            if (mapped) return isPublicAddress(InetAddress.getByAddress(bytes.copyOfRange(12, 16)))
        }
        return true
    }
}
