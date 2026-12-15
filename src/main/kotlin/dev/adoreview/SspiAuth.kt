package dev.adoreview

import com.sun.jna.Memory
import com.sun.jna.platform.win32.Secur32
import com.sun.jna.platform.win32.Sspi
import com.sun.jna.platform.win32.WinError
import com.sun.jna.ptr.IntByReference

/** Windows SSPI client (Negotiate = Kerberos with NTLM fallback, or plain NTLM). Windows only. */
class SspiContext(
    private val pkg: String,
    private val targetSpn: String,
    private val identity: Triple<String, String, String>? // domain, user, password; null = current Windows user
) : AutoCloseable {
    private val cred = Sspi.CredHandle()
    private var ctx: Sspi.CtxtHandle? = null
    var finished = false
        private set
    var lastCode = 0
        private set

    init {
        val expiry = Sspi.TimeStamp()
        var pAuth: com.sun.jna.Pointer? = null
        var ident: Sspi.SEC_WINNT_AUTH_IDENTITY? = null
        if (identity != null) {
            ident = Sspi.SEC_WINNT_AUTH_IDENTITY().apply {
                Domain = identity.first; DomainLength = identity.first.length
                User = identity.second; UserLength = identity.second.length
                Password = identity.third; PasswordLength = identity.third.length
                Flags = Sspi.SEC_WINNT_AUTH_IDENTITY_UNICODE
                write()
            }
            pAuth = ident.pointer
        }
        val rc = Secur32.INSTANCE.AcquireCredentialsHandle(
            null, pkg, Sspi.SECPKG_CRED_OUTBOUND, null, pAuth, null, null, cred, expiry
        )
        if (rc != WinError.SEC_E_OK) throw IllegalStateException("AcquireCredentialsHandle failed: 0x${Integer.toHexString(rc)}")
    }

    /** Produces the next token to send. [serverToken] is null for the first call. */
    fun step(serverToken: ByteArray?): ByteArray {
        val outBuf = Sspi.SecBuffer(Sspi.SECBUFFER_TOKEN, Sspi.MAX_TOKEN_SIZE)
        val outDesc = Sspi.SecBufferDesc().apply { ulVersion = 0; cBuffers = 1; pBuffers = outBuf.pointer }
        var inDesc: Sspi.SecBufferDesc? = null
        var inBuf: Sspi.SecBuffer? = null
        if (serverToken != null) {
            inBuf = Sspi.SecBuffer(Sspi.SECBUFFER_TOKEN, serverToken)
            inDesc = Sspi.SecBufferDesc().apply { ulVersion = 0; cBuffers = 1; pBuffers = inBuf.pointer }
            inBuf.write(); inDesc.write()
        }
        outBuf.write(); outDesc.write()
        val newCtx = Sspi.CtxtHandle()
        val attr = IntByReference()
        val rc = Secur32.INSTANCE.InitializeSecurityContext(
            cred, ctx, targetSpn, Sspi.ISC_REQ_CONNECTION, 0, Sspi.SECURITY_NATIVE_DREP,
            inDesc, 0, newCtx, outDesc, attr, Sspi.TimeStamp()
        )
        lastCode = rc
        if (rc != WinError.SEC_E_OK && rc != WinError.SEC_I_CONTINUE_NEEDED)
            throw IllegalStateException("InitializeSecurityContext failed: 0x${Integer.toHexString(rc)}")
        ctx = newCtx
        finished = rc == WinError.SEC_E_OK
        outBuf.read()
        return outBuf.bytes ?: ByteArray(0)
    }

    override fun close() {
        try { ctx?.let { Secur32.INSTANCE.DeleteSecurityContext(it) } } catch (_: Throwable) {}
        try { Secur32.INSTANCE.FreeCredentialsHandle(cred) } catch (_: Throwable) {}
    }
}
