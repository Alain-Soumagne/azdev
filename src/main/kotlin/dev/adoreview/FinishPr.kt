package dev.adoreview

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.CollectionListModel
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import java.awt.Dimension
import javax.swing.JButton
import javax.swing.JComponent

private val STRATEGIES = linkedMapOf(
    "noFastForward" to "Merge commit (no fast forward)",
    "squash" to "Squash commit",
    "rebase" to "Rebase and fast forward",
    "rebaseMerge" to "Rebase with merge commit",
)

private class CompleteDialog(
    project: Project, private val pr: PullRequest, private val auto: Boolean, blockers: List<String>,
) : DialogWrapper(project) {
    private val strategy = ComboBox(STRATEGIES.keys.toTypedArray()).apply {
        renderer = textListCellRenderer { STRATEGIES[it].orEmpty() }
    }
    private val delete = JBCheckBox("Delete ${pr.sourceBranch} after merging", false)
    private val workItems = JBCheckBox("Complete linked work items", false)
    private val message = JBTextField("Merged PR ${pr.id}: ${pr.title}", 50)
    private val warning = blockers.joinToString("<br>")

    init {
        title = if (auto) "Set Auto-Complete on !${pr.id}" else "Complete !${pr.id}"
        setOKButtonText(if (auto) "Set Auto-Complete" else "Merge into ${pr.targetBranch}")
        init()
    }

    val completion get() = Completion(strategy.selectedItem as String, delete.isSelected, workItems.isSelected, message.text.trim())

    override fun createCenterPanel(): JComponent = panel {
        if (warning.isNotEmpty()) row { text("<b>Not ready yet:</b><br>$warning") }
        row("Merge type:") { cell(strategy) }
        row("Commit message:") { cell(message).align(AlignX.FILL) }
        row { cell(delete) }
        row { cell(workItems) }
        row { comment(if (auto) "The server merges once every required policy passes." else "This cannot be undone.") }
    }
}

/** [present] are already reviewers: adding one again would reset their vote. */
private class AddReviewerDialog(private val project: Project, private val present: Set<String>) : DialogWrapper(project) {
    private val field = JBTextField(30)
    private val model = CollectionListModel<Person>()
    private val list = JBList(model).apply { cellRenderer = textListCellRenderer { it?.name.orEmpty() } }
    private val required = JBCheckBox("Required reviewer")
    val person: Person? get() = list.selectedValue
    val isRequired get() = required.isSelected

    init {
        title = "Add Reviewer"
        setOKButtonText("Add")
        init()
    }

    private fun search() {
        val text = field.text.trim()
        if (text.length < 2) return
        list.emptyText.text = "Searching..."
        model.removeAll()
        background(project, "Searching people", { AdoApi.current().searchPeople(text) },
            failed = { list.emptyText.text = "Search failed, see the notification" }) {
            val others = it.filter { person -> person.id !in present }
            model.replaceAll(others)
            list.emptyText.text = if (it.isEmpty()) "Nobody found" else "Already a reviewer"
            if (others.isNotEmpty()) list.selectedIndex = 0
        }
    }

    override fun createCenterPanel(): JComponent {
        field.addActionListener { search() }
        list.emptyText.text = "Type a name, then Search"
        return panel {
            row {
                cell(field).align(AlignX.FILL).resizableColumn()
                cell(JButton("Search").apply { addActionListener { search() } })
            }
            row { cell(JBScrollPane(list).apply { preferredSize = Dimension(420, 180) }).align(AlignX.FILL) }
            row { cell(required) }
        }
    }

    override fun getPreferredFocusedComponent() = field

    override fun doValidate() = if (person == null) ValidationInfo("Search and choose a person", field) else null
}

/**
 * Everything that changes the state of a pull request. [done] receives true when the pull request
 * left the active list (merged or abandoned).
 */
fun finishActions(
    project: Project, review: Review, blockers: List<String>, done: (closed: Boolean) -> Unit,
): Array<AnAction> {
    val pr = review.pr
    fun run(title: String, message: String, closed: Boolean = false, write: AdoApi.() -> Unit) {
        background(project, title, { AdoApi.current().write() }) {
            notify(project, message)
            done(closed)
        }
    }
    fun confirm(title: String, text: String) =
        Messages.showYesNoDialog(project, text, title, null) == Messages.YES

    val complete = action("Complete...", AllIcons.Vcs.Merge, { !pr.isDraft }) {
        val dialog = CompleteDialog(project, pr, false, blockers)
        if (dialog.showAndGet()) {
            val choice = dialog.completion
            run("Completing !${pr.id}", "Completion of !${pr.id} requested.", closed = true) { complete(pr, choice) }
        }
    }
    val auto = if (pr.autoCompleteBy.isEmpty()) action("Set Auto-Complete...", AllIcons.Actions.Lightning, { !pr.isDraft }) {
        val dialog = CompleteDialog(project, pr, true, blockers)
        if (dialog.showAndGet()) {
            val choice = dialog.completion
            run("Setting auto-complete", "Auto-complete set on !${pr.id}.") { setAutoComplete(pr, choice) }
        }
    } else action("Cancel Auto-Complete", AllIcons.Actions.Suspend) {
        run("Cancelling auto-complete", "Auto-complete cancelled on !${pr.id}.") { cancelAutoComplete(pr) }
    }
    val draft = if (pr.isDraft) action("Publish (Leave Draft)", AllIcons.Actions.Upload) {
        if (confirm("Publish !${pr.id}", "Reviewers will be asked to review it. Publish?")) {
            run("Publishing !${pr.id}", "!${pr.id} is no longer a draft.") { setDraft(pr, false) }
        }
    } else action("Mark as Draft", AllIcons.Actions.Edit) {
        if (confirm("Mark !${pr.id} as Draft", "A draft cannot be completed and votes are reset by the server. Continue?")) {
            run("Marking !${pr.id} as draft", "!${pr.id} is now a draft.") { setDraft(pr, true) }
        }
    }
    val abandon = action("Abandon...", AllIcons.Actions.Cancel) {
        if (confirm("Abandon !${pr.id}", "Close \"${pr.title}\" without merging?")) {
            run("Abandoning !${pr.id}", "!${pr.id} abandoned.", closed = true) { abandon(pr) }
        }
    }
    return arrayOf(complete, auto, draft, abandon)
}

/** "Add" and "Remove" entries for the reviewers. */
fun reviewerActions(project: Project, pr: PullRequest, done: () -> Unit): Array<AnAction> {
    val add = action("Add Reviewer...", AllIcons.General.Add) {
        val dialog = AddReviewerDialog(project, pr.reviewers.map { it.id }.toSet())
        if (!dialog.showAndGet()) return@action
        val person = dialog.person ?: return@action
        val required = dialog.isRequired
        background(project, "Adding reviewer", { AdoApi.current().addReviewer(pr, person.id, required) }) {
            notify(project, "${person.name} added to !${pr.id}.")
            done()
        }
    }
    val remove = pr.reviewers.map { reviewer ->
        action("Remove ${reviewer.name}", AllIcons.General.Remove) {
            if (Messages.showYesNoDialog(project, "Remove ${reviewer.name} from !${pr.id}?", "Remove Reviewer", null) != Messages.YES) {
                return@action
            }
            background(project, "Removing reviewer", { AdoApi.current().removeReviewer(pr, reviewer.id) }) { done() }
        }
    }
    return arrayOf<AnAction>(add) + remove
}
