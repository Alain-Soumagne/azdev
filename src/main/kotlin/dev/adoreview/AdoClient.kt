package dev.adoreview

/** Minimal HTTP client on the JDK stack: NTLM/Negotiate come from the runtime, no extra library. */
object AdoClient {
    data class Result(val report: String)

    /** Step by step connection report, short enough to be retyped by hand from a locked-down PC. */
    fun test(baseUrl: String, mode: AuthMode, user: String, password: String): Result {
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
}
