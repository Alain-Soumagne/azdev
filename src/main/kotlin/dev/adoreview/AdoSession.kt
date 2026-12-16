package dev.adoreview

import java.io.IOException
import java.net.URI
import java.util.Base64

class AdoException(message: String) : IOException(message)

/**
 * One authenticated keep-alive connection to the server. Windows authentication is bound to the
 * connection, so the handshake is only replayed when the server answers 401 again.
 */
class AdoSession(
    private val base: URI,
    private val mode: AuthMode,
    private val user: String,
    private val password: String
) : AutoCloseable {
    private var connection: RawHttp? = null

    @Synchronized
    fun send(method: String, url: String, body: String? = null): RawHttp.Response {
        val target = URI(url)
        // Never replay a write after a network error: it could post a comment twice.
        // Check the connection with a harmless read first instead.
        // That read reconnects if the server has dropped the idle connection.
        if (method != "GET") send("GET", base.toString().trimEnd('/') + "/_apis/connectionData")
        return try {
            exchange(method, target, body)
        } catch (e: IOException) {
            close()
            if (method != "GET" || e is AdoException) throw e
            exchange(method, target, body) // the server dropped the idle connection
        }
    }

    private fun exchange(method: String, target: URI, body: String?): RawHttp.Response {
        val c = connection?.takeUnless { it.isClosed } ?: RawHttp(base).also { connection = it }
        val first = c.send(method, target, body)
        if (first.status != 401) return first
        return authenticate(method, target, body, first)
    }

    private fun authenticate(method: String, target: URI, body: String?, challenge: RawHttp.Response): RawHttp.Response {
        if (!System.getProperty("os.name").startsWith("Windows", true))
            throw AdoException("The server asks for Windows authentication, which needs Windows.")
        val offered = challenge.all("WWW-Authenticate").map { it.substringBefore(' ') }
        val scheme = listOf("Negotiate", "NTLM").firstOrNull { s -> offered.any { it.equals(s, true) } }
            ?: throw AdoException("The server offers neither Negotiate nor NTLM.")
        val identity = if (mode == AuthMode.NTLM_CREDENTIALS)
            Triple(user.substringBefore('\\', ""), user.substringAfter('\\'), password) else null
        var c = connection?.takeUnless { it.isClosed } ?: RawHttp(base).also { connection = it }
        SspiContext(scheme, "HTTP/${base.host}", identity).use { sspi ->
            var response = c.send(method, target, body, "$scheme " + Base64.getEncoder().encodeToString(sspi.step(null)))
            var round = 1
            while (response.status == 401 && round < 6 && !sspi.finished) {
                val header = response.all("WWW-Authenticate").firstOrNull { it.startsWith("$scheme ", true) } ?: break
                val token = sspi.step(Base64.getDecoder().decode(header.substringAfter(' ').trim()))
                response = c.send(method, target, body, "$scheme " + Base64.getEncoder().encodeToString(token))
                round++
            }
            return response
        }
    }

    @Synchronized
    override fun close() {
        connection?.close()
        connection = null
    }
}
