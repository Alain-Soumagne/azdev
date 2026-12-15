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

    fun test(baseUrl: String, mode: AuthMode, user: String, password: String): Result =
        if (mode == AuthMode.JDK_BUILTIN) testJdk(baseUrl, mode, user, password) else testSspi(baseUrl, mode, user, password)

    private fun testSspi(baseUrl: String, mode: AuthMode, user: String, password: String): Result {
        val sb = StringBuilder()
        val url = baseUrl.trimEnd('/') + "/_apis/projects?api-version=7.0"
        val diag = StringBuilder("DIAG v2")
        sb.appendLine("URL: $url")
        sb.appendLine("Auth mode: $mode")
        sb.appendLine("OS: ${System.getProperty("os.name")}, Java ${System.getProperty("java.version")}")
        if (!System.getProperty("os.name").startsWith("Windows", true)) {
            sb.appendLine("RESULT: FAILED (Windows authentication needs Windows)")
            return Result(sb.toString())
        }
        try {
            val uri = java.net.URI(url)
            // Step 1: what does the server offer?
            val offered: List<String>
            RawHttp(uri).use { c ->
                val r = c.get()
                offered = r.all("WWW-Authenticate").map { it.substringBefore(' ') }.distinct()
                sb.appendLine("Step 1 (no credentials): HTTP ${r.status}, offered: ${offered.joinToString(", ").ifEmpty { "-" }}")
                diag.append(" s1=${r.status}[${offered.joinToString(",")}]")
                if (r.status in 200..299) { sb.appendLine("Server answered without authentication."); return Result(sb.toString()) }
            }
            val scheme = when {
                offered.any { it.equals("Negotiate", true) } -> "Negotiate"
                offered.any { it.equals("NTLM", true) } -> "NTLM"
                else -> { sb.appendLine("RESULT: FAILED (neither Negotiate nor NTLM offered)"); return Result(sb.append(diag).toString()) }
            }
            diag.append(" pkg=$scheme")
            val identity = if (mode == AuthMode.NTLM_CREDENTIALS) {
                val d = user.substringBefore('\\', "")
                val u = user.substringAfter('\\')
                Triple(d, u, password)
            } else null
            diag.append(" id=${if (identity == null) "session" else "explicit"}")
            val spn = "HTTP/${uri.host}"
            SspiContext(scheme, spn, identity).use { sspi ->
                RawHttp(uri).use { c ->
                    var token = sspi.step(null)
                    var r = c.get("$scheme " + java.util.Base64.getEncoder().encodeToString(token))
                    var round = 1
                    while (r.status == 401 && round < 6) {
                        val ch = r.all("WWW-Authenticate").firstOrNull { it.startsWith("$scheme ", true) }
                        diag.append(" r$round=401")
                        if (ch == null || sspi.finished) break
                        val serverToken = java.util.Base64.getDecoder().decode(ch.substringAfter(' ').trim())
                        token = sspi.step(serverToken)
                        r = c.get("$scheme " + java.util.Base64.getEncoder().encodeToString(token))
                        round++
                    }
                    diag.append(" final=${r.status} sspi=0x${Integer.toHexString(sspi.lastCode)}")
                    sb.appendLine("Step 2 (Windows authentication via $scheme): HTTP ${r.status}")
                    val count = Regex("\"count\"\\s*:\\s*(\\d+)").find(r.body)?.groupValues?.get(1)
                    if (count != null) sb.appendLine("Projects visible: $count")
                    if (r.status !in 200..299 || count == null) sb.appendLine(r.body.take(300))
                    sb.appendLine()
                    sb.appendLine(if (r.status in 200..299 && count != null) "RESULT: OK" else "RESULT: FAILED")
                }
            }
        } catch (e: Throwable) {
            sb.appendLine("RESULT: FAILED with ${e.javaClass.simpleName}: ${e.message}")
            diag.append(" err=${e.javaClass.simpleName}")
        }
        sb.appendLine(diag)
        return Result(sb.toString())
    }

    private fun testJdk(baseUrl: String, mode: AuthMode, user: String, password: String): Result {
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
            creds = if (mode != AuthMode.WINDOWS_SSO) Triple(u.host, user, password) else null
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
