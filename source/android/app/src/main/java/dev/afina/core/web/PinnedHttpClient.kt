package dev.afina.core.web

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.URL
import java.util.Locale
import java.util.zip.GZIPInputStream
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Address policy shared by web fetch/search. No hostname is trusted after DNS:
 * every resolved address is checked, and the socket is then connected to the
 * exact checked address. Redirects are validated again.
 */
object AddressPolicy {
    fun blocked(a: InetAddress): Boolean {
        val b = a.address
        if (b.size == 4) {
            val u0 = b[0].toInt() and 0xff
            val u1 = b[1].toInt() and 0xff
            if (u0 == 0 || u0 == 10 || u0 == 127 || (u0 == 169 && u1 == 254) ||
                (u0 == 172 && u1 in 16..31) || (u0 == 192 && u1 == 168) ||
                (u0 == 100 && u1 in 64..127) || u0 >= 224) return true
        }
        if (b.size == 16) {
            val u0 = b[0].toInt() and 0xff
            val u1 = b[1].toInt() and 0xff
            if ((u0 == 0xfc || u0 == 0xfd) || (u0 == 0xfe && u1 in 0x80..0xbf)) return true
            if (b.all { it.toInt() == 0 }) return true
            if (b.take(15).all { it.toInt() == 0 } && b[15].toInt() == 1) return true
        }
        return false
    }

    fun isPrivateLan(a: InetAddress): Boolean {
        val b = a.address
        if (b.size == 4) {
            val u0 = b[0].toInt() and 0xff
            val u1 = b[1].toInt() and 0xff
            return u0 == 10 || (u0 == 172 && u1 in 16..31) || (u0 == 192 && u1 == 168) ||
                (u0 == 100 && u1 in 64..127)
        }
        if (b.size == 16) {
            val u0 = b[0].toInt() and 0xff
            return u0 == 0xfc || u0 == 0xfd || (u0 == 0xfe && (b[1].toInt() and 0xff) in 0x80..0xbf)
        }
        return false
    }

    fun resolve(host: String, allowPrivateLan: Boolean): List<InetAddress> {
        val clean = host.lowercase(Locale.ROOT).trimEnd('.')
        if (clean.isBlank() || clean == "localhost" || clean.endsWith(".localhost") ||
            clean.endsWith(".local") || clean.endsWith(".internal")) {
            throw WebFetchException("private_host")
        }
        val all = try { InetAddress.getAllByName(clean).toList() } catch (_: Throwable) { throw WebFetchException("dns_failure") }
        if (all.isEmpty()) throw WebFetchException("dns_failure")
        for (a in all) {
            if (a.isAnyLocalAddress || a.isLoopbackAddress || a.isLinkLocalAddress || a.isMulticastAddress) {
                throw WebFetchException("private_address")
            }
            if (blocked(a) && !(allowPrivateLan && isPrivateLan(a))) {
                throw WebFetchException("private_address")
            }
        }
        return all
    }
}

data class SafeResponse(
    val status: Int,
    val headers: Map<String, String>,
    val body: ByteArray,
    val finalUrl: String,
)

/**
 * Minimal HTTP/1.1 client with DNS pinning. TLS hostname verification is kept:
 * the certificate is checked against the URL host while the socket is opened to
 * the already validated IP address. This closes the resolve-then-connect TOCTOU
 * gap of the old HttpURLConnection path.
 */
class PinnedHttpClient(
    private val connectTimeoutMs: Int = 10_000,
    private val readTimeoutMs: Int = 20_000,
    private val maxRedirects: Int = 5,
) {
    fun get(url: String, maxBytes: Int, allowPrivateLan: Boolean = false): SafeResponse =
        request("GET", url, emptyMap(), null, maxBytes, allowPrivateLan)

    fun request(
        method: String,
        rawUrl: String,
        headers: Map<String, String>,
        body: ByteArray?,
        maxBytes: Int,
        allowPrivateLan: Boolean = false,
    ): SafeResponse {
        var uri = try { URI(rawUrl) } catch (_: Throwable) { throw WebFetchException("bad_url") }
        var bodyToSend = body
        repeat(maxRedirects + 1) { hop ->
            val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: throw WebFetchException("unsafe_scheme")
            if (scheme != "https" && scheme != "http") throw WebFetchException("unsafe_scheme")
            val host = uri.host ?: throw WebFetchException("private_host")
            val port = if (uri.port > 0) uri.port else if (scheme == "https") 443 else 80
            val addresses = AddressPolicy.resolve(host, allowPrivateLan)
            val address = addresses.first()
            val socket = connect(scheme, address, port, host)
            try {
                val path = buildString {
                    append(uri.rawPath?.ifBlank { "/" } ?: "/")
                    if (uri.rawQuery != null) append('?').append(uri.rawQuery)
                }
                val hostHeader = if (port == 443 || port == 80) host else "$host:$port"
                val out = socket.getOutputStream()
                val payload = bodyToSend
                val req = buildString {
                    append(method.uppercase(Locale.ROOT)).append(' ').append(path).append(" HTTP/1.1\r\n")
                    append("Host: ").append(hostHeader).append("\r\n")
                    append("Connection: close\r\nAccept-Encoding: identity\r\n")
                    append("User-Agent: AfinaPersonalAssistant/2.2 (safe reader)\r\n")
                    for ((k, v) in headers) {
                        if (k.equals("host", true) || k.equals("connection", true) || k.equals("content-length", true)) continue
                        append(k).append(": ").append(v).append("\r\n")
                    }
                    if (payload != null) append("Content-Length: ").append(payload.size).append("\r\n")
                    append("\r\n")
                }
                out.write(req.toByteArray(Charsets.ISO_8859_1))
                if (payload != null) out.write(payload)
                out.flush()
                val input = socket.getInputStream()
                val statusLine = readLine(input, 8192) ?: throw WebFetchException("empty_response")
                val parts = statusLine.split(' ')
                val status = parts.getOrNull(1)?.toIntOrNull() ?: throw WebFetchException("bad_status")
                val responseHeaders = linkedMapOf<String, String>()
                while (true) {
                    val line = readLine(input, 16_384) ?: break
                    if (line.isEmpty()) break
                    val idx = line.indexOf(':')
                    if (idx > 0) responseHeaders[line.substring(0, idx).trim().lowercase(Locale.ROOT)] =
                        line.substring(idx + 1).trim()
                }
                if (status in 300..399) {
                    val loc = responseHeaders["location"] ?: throw WebFetchException("redirect_without_location")
                    if (hop >= maxRedirects) throw WebFetchException("too_many_redirects")
                    uri = URI(uri.resolve(loc).toString())
                    if (status == 303) { bodyToSend = null }
                    return@repeat
                }
                if (status !in 200..299) throw WebFetchException("http_$status")
                var stream: InputStream = input
                if (responseHeaders["content-encoding"]?.contains("gzip", true) == true) {
                    stream = GZIPInputStream(stream)
                }
                val bytes = readBody(stream, responseHeaders, maxBytes)
                return SafeResponse(status, responseHeaders, bytes, uri.toString())
            } finally {
                try { socket.close() } catch (_: Throwable) {}
            }
        }
        throw WebFetchException("too_many_redirects")
    }

    private fun connect(scheme: String, address: InetAddress, port: Int, host: String): Socket {
        if (scheme == "http") {
            return Socket().apply { connect(InetSocketAddress(address, port), connectTimeoutMs) }
        }
        val ssl = SSLSocketFactory.getDefault().createSocket() as SSLSocket
        ssl.connect(InetSocketAddress(address, port), connectTimeoutMs)
        ssl.soTimeout = readTimeoutMs
        val params = ssl.sslParameters
        params.serverNames = listOf(SNIHostName(host))
        params.endpointIdentificationAlgorithm = "HTTPS"
        ssl.sslParameters = params
        ssl.startHandshake()
        return ssl
    }

    private fun readBody(input: InputStream, headers: Map<String, String>, maxBytes: Int): ByteArray {
        val declared = headers["content-length"]?.toLongOrNull()
        if (declared != null && declared > maxBytes) throw WebFetchException("page_too_large")
        if (headers["transfer-encoding"]?.contains("chunked", true) == true) return readChunked(input, maxBytes)
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            if (out.size() > maxBytes) throw WebFetchException("page_too_large")
        }
        return out.toByteArray()
    }

    private fun readChunked(input: InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val line = readLine(input, 1024) ?: throw WebFetchException("bad_chunk")
            val size = line.substringBefore(';').trim().toIntOrNull(16) ?: throw WebFetchException("bad_chunk")
            if (size == 0) {
                while (true) { val trailer = readLine(input, 4096) ?: break; if (trailer.isEmpty()) break }
                break
            }
            if (out.size() + size > maxBytes) throw WebFetchException("page_too_large")
            val buf = ByteArray(size)
            var off = 0
            while (off < size) {
                val n = input.read(buf, off, size - off)
                if (n < 0) throw EOFException("short_chunk")
                off += n
            }
            out.write(buf)
            readLine(input, 16)
        }
        return out.toByteArray()
    }

    private fun readLine(input: InputStream, limit: Int): String? {
        val out = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return if (out.size() == 0) null else out.toString(Charsets.ISO_8859_1.name())
            if (b == '\n'.code) break
            if (b != '\r'.code) out.write(b)
            if (out.size() > limit) throw WebFetchException("header_too_large")
        }
        return out.toString(Charsets.ISO_8859_1.name())
    }
}
