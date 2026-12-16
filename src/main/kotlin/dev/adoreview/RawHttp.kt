package dev.adoreview

import com.intellij.util.net.ssl.CertificateManager
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import javax.net.ssl.SSLSocket

/**
 * Tiny HTTP/1.1 client that keeps one TCP connection, which Windows authentication (NTLM, Kerberos
 * via Negotiate) requires. Uses the IDE trust store, so a private internal CA is honoured.
 */
class RawHttp(private val uri: URI) : AutoCloseable {
    data class Response(val status: Int, val headers: List<Pair<String, String>>, val body: String) {
        fun all(name: String) = headers.filter { it.first.equals(name, true) }.map { it.second }
    }

    private val tls = uri.scheme.equals("https", true)
    private val port = if (uri.port > 0) uri.port else if (tls) 443 else 80
    private val socket: Socket = open()
    private val input = BufferedInputStream(socket.getInputStream())
    private val output = socket.getOutputStream()

    private fun open(): Socket {
        val plain = Socket()
        plain.connect(InetSocketAddress(uri.host, port), 15000)
        plain.soTimeout = 30000
        if (!tls) return plain
        val factory = CertificateManager.getInstance().sslContext.socketFactory
        val s = factory.createSocket(plain, uri.host, port, true) as SSLSocket
        s.startHandshake()
        return s
    }

    fun send(method: String, target: URI, body: String? = null, authorization: String? = null): Response {
        val path = (target.rawPath.ifEmpty { "/" }) + (target.rawQuery?.let { "?$it" } ?: "")
        val bytes = body?.toByteArray(Charsets.UTF_8)
        val sb = StringBuilder()
        sb.append("$method $path HTTP/1.1\r\n")
        sb.append("Host: ${uri.host}${if (uri.port > 0) ":" + uri.port else ""}\r\n")
        sb.append("Accept: application/json\r\n")
        sb.append("User-Agent: ado-review-plugin\r\n")
        sb.append("Connection: keep-alive\r\n")
        // Work item updates are the one write that is a JSON Patch document.
        val type = if (method == "PATCH" && "/_apis/wit/workitems/" in path) "application/json-patch+json" else "application/json"
        if (bytes != null) sb.append("Content-Type: $type; charset=utf-8\r\n")
        if (bytes != null || method != "GET") sb.append("Content-Length: ${bytes?.size ?: 0}\r\n")
        if (authorization != null) sb.append("Authorization: $authorization\r\n")
        sb.append("\r\n")
        output.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        if (bytes != null) output.write(bytes)
        output.flush()
        var r = read()
        while (r.status in 100..199) r = read()
        if (r.all("Connection").any { it.equals("close", true) }) close()
        return r
    }

    fun get(authorization: String? = null) = send("GET", uri, authorization = authorization)

    val isClosed get() = socket.isClosed

    private fun line(): String? {
        val b = ByteArrayOutputStream()
        while (true) {
            val c = input.read()
            if (c < 0) return if (b.size() == 0) null else b.toString(Charsets.ISO_8859_1)
            if (c == '\n'.code) return b.toString(Charsets.ISO_8859_1).trimEnd('\r')
            b.write(c)
        }
    }

    private fun read(): Response {
        val status = line() ?: throw java.io.IOException("Connection closed by server")
        val code = status.split(' ').getOrNull(1)?.toIntOrNull() ?: throw java.io.IOException("Bad status line")
        val headers = mutableListOf<Pair<String, String>>()
        while (true) {
            val l = line() ?: break
            if (l.isEmpty()) break
            val i = l.indexOf(':')
            if (i > 0) headers += l.substring(0, i).trim() to l.substring(i + 1).trim()
        }
        fun h(n: String) = headers.firstOrNull { it.first.equals(n, true) }?.second
        val body = ByteArrayOutputStream()
        if (h("Transfer-Encoding")?.contains("chunked", true) == true) {
            while (true) {
                val size = (line() ?: break).substringBefore(';').trim().toIntOrNull(16) ?: break
                if (size == 0) { while (true) { val t = line(); if (t.isNullOrEmpty()) break }; break }
                body.write(input.readNBytes(size)); line()
            }
        } else {
            val len = h("Content-Length")?.toIntOrNull()
            if (len != null) body.write(input.readNBytes(len))
            else if (code != 204 && code != 304 && code >= 200) body.write(input.readAllBytes())
        }
        return Response(code, headers, body.toString(Charsets.UTF_8))
    }

    override fun close() { try { socket.close() } catch (_: Exception) {} }
}
