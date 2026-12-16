package dev.adoreview

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.ui.DialogPanel
import com.intellij.ui.components.JBPasswordField
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.dsl.builder.*
import javax.swing.JButton

class AdoConfigurable : BoundConfigurable("Azure DevOps Server") {
    private val s = AdoSettings.get()
    private val passwordField = JBPasswordField()
    private val output = JBTextArea(16, 80).apply { isEditable = false }
    private lateinit var modeCombo: com.intellij.openapi.ui.ComboBox<AuthMode>
    private lateinit var urlField: javax.swing.JTextField
    private lateinit var userField: javax.swing.JTextField

    /** Read off the UI thread; null until it arrives. */
    private var storedPassword: String? = null

    private fun loadPassword() {
        storedPassword = null
        passwordField.text = ""
        ApplicationManager.getApplication().executeOnPooledThread {
            val password = s.password
            ApplicationManager.getApplication().invokeLater({
                storedPassword = password
                if (passwordField.password.isEmpty()) passwordField.text = password
            }, ModalityState.any())
        }
    }

    private fun passwordModified(): Boolean {
        val typed = String(passwordField.password)
        // Not read yet: an empty field must not erase what is stored.
        return storedPassword?.let { typed != it } ?: typed.isNotEmpty()
    }

    private fun savePassword() {
        if (!passwordModified()) return
        val typed = String(passwordField.password)
        storedPassword = typed
        ApplicationManager.getApplication().executeOnPooledThread {
            s.password = typed
            AdoApi.reset()
        }
    }

    override fun apply() {
        super.apply()
        AdoApi.reset()
    }

    override fun createPanel(): DialogPanel = panel {
        row("Collection URL:") {
            urlField = textField().columns(COLUMNS_LARGE)
                .bindText(s.state::collectionUrl)
                .comment("Example: https://server/tfs/DefaultCollection").component
        }
        row("Authentication:") {
            modeCombo = comboBox(AuthMode.values().toList())
                .bindItem({ s.mode }, { s.state.authMode = (it ?: AuthMode.WINDOWS_SSO).name })
                .component
        }
        row("User name:") {
            userField = textField().bindText(s.state::userName).comment("DOMAIN\\user, only for authentication with user name and password").component
        }
        row("Password:") {
            cell(passwordField).columns(COLUMNS_MEDIUM)
                .onReset(::loadPassword)
                .onApply(::savePassword)
                .onIsModified(::passwordModified)
        }
        row("Refresh every:") {
            spinner(0..60).bindIntValue(s.state::refreshMinutes).gap(RightGap.SMALL)
            label("minutes (0 turns automatic refresh and notifications off)")
        }
        row {
            checkBox("Hide the comments column again after adding a comment, if it was hidden")
                .bindSelected(s.state::recloseComments)
        }
        row {
            val btn = JButton("Test connection")
            btn.addActionListener {
                val url = urlField.text
                val mode = modeCombo.selectedItem as AuthMode
                val user = userField.text
                val pwd = String(passwordField.password)
                output.text = "Testing..."
                btn.isEnabled = false
                val modality = ModalityState.stateForComponent(btn)
                ApplicationManager.getApplication().executeOnPooledThread {
                    val r = AdoClient.test(url, mode, user, pwd)
                    ApplicationManager.getApplication().invokeLater({
                        output.text = r.report
                        output.caretPosition = 0
                        btn.isEnabled = true
                    }, modality)
                }
            }
            cell(btn)
        }
        row { cell(JBScrollPane(output)).align(Align.FILL).comment("Copy this report when reporting a problem (it contains no password).") }
            .resizableRow()
    }
}
