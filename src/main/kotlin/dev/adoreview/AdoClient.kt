package dev.adoreview

import com.intellij.util.net.ssl.CertificateManager
import java.net.Authenticator
import java.net.HttpURLConnection
import java.net.PasswordAuthentication
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/** Minimal HTTP client on the JDK stack: NTLM/Negotiate come from the runtime, no extra library. */
object AdoClient {
    init {
        // Must be set before the JDK NTLM classes initialise. Lets the JDK use the Windows session.
        System.setProperty("jdk.http.ntlm.transparentAuth", "allHosts")
    }

    @Volatile private var creds: Triple<String, String, String>? = null // host, user, password

    private val authenticator = object : Authenticator() {
        override fun getPasswordAuthentication(): PasswordAuthentication? {
            val c = creds ?: return null
            if (requestorType != RequestorType.SERVER) return null
            if (!requestingHost.equals(c.first, true)) return null
            return PasswordAuthentication(c.second, c.third.toCharArray())
        }
    }

    data class Result(val report: String)

    fun test(baseUrl: String, mode: AuthMode, user: String, password: String): Result {
        val sb = StringBuilder()
        val url = baseUrl.trimEnd('/') + "/_apis/projects?api-version=7.0"
        sb.appendLine("URL: $url")
        sb.appendLine("Auth mode: $mode")
        sb.appendLine("Runtime: ${System.getProperty("java.vm.name")} ${System.getProperty("java.version")} on ${System.getProperty("os.name")}")
        sb.appendLine("Windows user: ${System.getProperty("user.name")}")
        sb.appendLine("jdk.http.ntlm.transparentAuth=${System.getProperty("jdk.http.ntlm.transparentAuth")}")
        sb.appendLine()
        try {
            val u = URL(url)
            creds = if (mode == AuthMode.NTLM_CREDENTIALS) Triple(u.host, user, password) else null
            Authenticator.setDefault(authenticator)

            // Step 1: unauthenticated probe, shows what the server offers.
            sb.appendLine("--- Step 1: server challenge (no credentials)")
            val saved = Authenticator.getDefault()
            Authenticator.setDefault(null)
            try {
                val probe = open(u)
                sb.appendLine("HTTP ${probe.responseCode}")
                probe.headerFields.filterKeys { it?.equals("WWW-Authenticate", true) == true }
                    .values.flatten().forEach { sb.appendLine("WWW-Authenticate: $it") }
                probe.disconnect()
            } finally { Authenticator.setDefault(saved) }

            // Step 2: real request.
            sb.appendLine()
            sb.appendLine("--- Step 2: authenticated request")
            val c = open(u)
            val code = c.responseCode
            sb.appendLine("HTTP $code")
            val body = (if (code in 200..299) c.inputStream else c.errorStream)
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
            val count = Regex("\"count\"\\s*:\\s*(\\d+)").find(body)?.groupValues?.get(1)
            if (count != null) sb.appendLine("Projects visible: $count")
            sb.appendLine(body.take(1500))
            sb.appendLine()
            sb.appendLine(if (code in 200..299 && count != null) "RESULT: OK" else "RESULT: FAILED")
        } catch (e: Throwable) {
            sb.appendLine("RESULT: FAILED with ${e.javaClass.name}: ${e.message}")
            e.stackTrace.take(8).forEach { sb.appendLine("    at $it") }
        } finally {
            creds = null
        }
        return Result(sb.toString())
    }

    private fun open(u: URL): HttpURLConnection {
        val c = u.openConnection() as HttpURLConnection
        if (c is HttpsURLConnection) {
            // IDE trust store: includes the OS certificate store, so a private internal CA works.
            c.sslSocketFactory = CertificateManager.getInstance().sslContext.socketFactory
        }
        c.connectTimeout = 15000
        c.readTimeout = 30000
        c.setRequestProperty("Accept", "application/json")
        return c
    }
}
