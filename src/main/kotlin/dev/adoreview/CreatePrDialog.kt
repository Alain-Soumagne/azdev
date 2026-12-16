package dev.adoreview

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.*
import javax.swing.JComponent
import java.io.File

private const val DESCRIPTION_LIMIT = 4000

/** The pull request template of the repository, from the places Azure DevOps reads it. */
fun findTemplate(root: File): String? = sequenceOf(".azuredevops", ".vsts", "docs", "")
    .mapNotNull { folder ->
        val directory = if (folder.isEmpty()) root else root.listFiles()?.firstOrNull { it.isDirectory && it.name.equals(folder, true) }
        directory?.listFiles()?.firstOrNull {
            it.isFile && it.name.lowercase() in setOf("pull_request_template.md", "pull_request_template.txt")
        }
    }
    .firstOrNull()?.readText()?.take(DESCRIPTION_LIMIT)

class CreatePrDialog(
    project: Project, private val repo: RepoRef, branches: List<String>, current: String?, default: String,
    template: String? = null,
) : DialogWrapper(project) {
    val source = ComboBox(branches.toTypedArray()).apply { selectedItem = current?.takeIf { it in branches } ?: branches.firstOrNull() }
    val target = ComboBox(branches.toTypedArray()).apply { selectedItem = default.takeIf { it in branches } }
    val titleField = JBTextField(50)
    val description = JBTextArea(8, 50).apply { lineWrap = true; wrapStyleWord = true; text = template.orEmpty(); caretPosition = 0 }
    val draft = JBCheckBox("Create as draft")

    init {
        title = "Create Pull Request in $repo"
        setOKButtonText("Create")
        init()
    }

    override fun createCenterPanel(): JComponent = panel {
        row("Source branch:") { cell(source) }.rowComment("Only branches already pushed to the server are listed.")
        row("Target branch:") { cell(target) }
        row("Title:") { cell(titleField).align(AlignX.FILL) }
        row("Description:") { cell(JBScrollPane(description)).align(AlignX.FILL) }
        row { cell(draft) }
    }

    override fun getPreferredFocusedComponent() = titleField

    override fun doValidate(): ValidationInfo? = when {
        titleField.text.isBlank() -> ValidationInfo("Enter a title", titleField)
        source.selectedItem == null || target.selectedItem == null -> ValidationInfo("Choose both branches", target)
        source.selectedItem == target.selectedItem -> ValidationInfo("Source and target must differ", target)
        description.text.length > DESCRIPTION_LIMIT -> ValidationInfo("The server limits descriptions to $DESCRIPTION_LIMIT characters", description)
        else -> null
    }
}
