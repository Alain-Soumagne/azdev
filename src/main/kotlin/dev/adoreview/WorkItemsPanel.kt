package dev.adoreview

import com.intellij.icons.AllIcons
import com.intellij.ide.BrowserUtil
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.vcs.changes.ChangeListManager
import com.intellij.ui.CollectionListModel
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.PopupHandler
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import git4idea.branch.GitBrancher
import java.awt.BorderLayout
import javax.swing.JList

/** My open work items, with the shortcuts that start work on one. */
class WorkItemsPanel(private val project: Project) : ProjectPanel(project) {
    private val model = CollectionListModel<WorkItem>()
    private val list = JBList(model)

    init {
        val actions = arrayOf<AnAction>(
            action("Create Branch from Work Item", AllIcons.Vcs.Branch, ::hasSelection, ::createBranch),
            action("Use as Commit Message", AllIcons.Actions.Commit, ::hasSelection, ::useAsMessage),
            action("Link to a Pull Request...", AllIcons.General.InheritedMethod, ::hasSelection, ::link),
            action("Open in TFS", AllIcons.General.Web, ::hasSelection, ::open),
        )
        list.cellRenderer = object : ColoredListCellRenderer<WorkItem>() {
            override fun customizeCellRenderer(l: JList<out WorkItem>, w: WorkItem, index: Int, selected: Boolean, hasFocus: Boolean) {
                append("${w.type}  ", SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, Palette.purple))
                append("#${w.id}  ", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                append(w.title)
                append("   ${w.state}", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
                border = JBUI.Borders.empty(3, 8)
            }
        }
        PopupHandler.installPopupMenu(list, DefaultActionGroup(*actions), "AdoReview.WorkItems")
        add(top(*actions), BorderLayout.NORTH)
        add(JBScrollPane(list).apply { border = JBUI.Borders.empty() }, BorderLayout.CENTER)
    }

    private fun hasSelection() = list.selectedValue != null

    override fun load(name: String) {
        model.removeAll()
        list.emptyText.text = "Loading..."
        background(project, "Loading my work items", { AdoApi.current().myWorkItems(name) },
            failed = { list.emptyText.text = "Loading failed, see the notification" }) {
            if (name != selectedProject) return@background
            model.replaceAll(it)
            list.emptyText.text = "No open work item assigned to you"
        }
    }

    override fun problem(message: String) {
        list.emptyText.text = message
    }

    private fun createBranch() {
        val item = list.selectedValue ?: return
        val repository = GitRemotes.detect(project).entries.firstOrNull { it.key.project == selectedProject }?.value ?: return
        val name = Messages.showInputDialog(project, "New branch, from ${repository.currentBranchName ?: "the current commit"}:",
            "Start Work on #${item.id}", null, branchNameFor(item), null)?.trim()
        if (name.isNullOrEmpty()) return
        GitBrancher.getInstance(project).checkoutNewBranch(name, listOf(repository))
        useAsMessage()
    }

    private fun useAsMessage() {
        val message = commitMessageFor(list.selectedValue ?: return)
        val changes = ChangeListManager.getInstance(project)
        changes.editComment(changes.defaultChangeList.name, message)
        copy(message)
        notify(project, "Commit message ready (also copied): $message")
    }

    private fun link() {
        val item = list.selectedValue ?: return
        val pulls = Inbox.get(project).items.map { it.pr }.filter { it.repo.project == selectedProject }
        if (pulls.isEmpty()) {
            notify(project, "No active pull request in $selectedProject.")
            return
        }
        JBPopupFactory.getInstance().createPopupChooserBuilder(pulls.map { "!${it.id}  ${it.title}" })
            .setTitle("Link #${item.id} to")
            .setItemChosenCallback { chosen ->
                val pr = pulls.first { "!${it.id}  ${it.title}" == chosen }
                background(project, "Linking work item", { AdoApi.current().linkWorkItem(pr, item.id) }) {
                    notify(project, "#${item.id} linked to !${pr.id}.")
                }
            }
            .createPopup().showInCenterOf(this)
    }

    private fun open() {
        val item = list.selectedValue ?: return
        val repo = GitRemotes.detect(project).keys.firstOrNull { it.project == selectedProject } ?: return
        BrowserUtil.browse(WebLinks.current().workItem(repo, item.id))
    }
}
