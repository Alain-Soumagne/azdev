package dev.adoreview

import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.Credentials
import com.intellij.credentialStore.generateServiceName
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service

enum class AuthMode(val label: String) {
    WINDOWS_SSO("Windows single sign-on (current Windows user)"),
    NTLM_CREDENTIALS("Windows authentication with user name and password");

    override fun toString() = label
}

@Service(Service.Level.APP)
@State(name = "AdoReviewSettings", storages = [Storage("adoReview.xml")])
class AdoSettings : PersistentStateComponent<AdoSettings.State> {
    class State {
        var collectionUrl: String = ""
        var authMode: String = AuthMode.WINDOWS_SSO.name
        var userName: String = ""
        var refreshMinutes: Int = 3
        var recloseComments: Boolean = true
        /** Projects searched by My Activity; empty means the open project only. */
        var activityProjects: MutableList<String> = mutableListOf()
        /** Favourite projects, listed first in My Activity. */
        var pinnedProjects: MutableList<String> = mutableListOf()
    }

    private var state = State()
    override fun getState() = state
    override fun loadState(s: State) { state = s }

    val mode get() = AuthMode.values().firstOrNull { it.name == state.authMode } ?: AuthMode.WINDOWS_SSO

    var password: String
        get() = PasswordSafe.instance.getPassword(attrs()) ?: ""
        set(v) = PasswordSafe.instance.set(attrs(), if (v.isEmpty()) null else Credentials(state.userName, v))

    private fun attrs() = CredentialAttributes(generateServiceName("AzureDevOpsServerReview", "ntlm"))

    companion object {
        fun get(): AdoSettings = service()
    }
}
