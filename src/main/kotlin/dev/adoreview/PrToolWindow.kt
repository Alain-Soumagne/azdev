package dev.adoreview

import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.wm.ex.ToolWindowEx
import com.intellij.openapi.application.ApplicationManager
import com.intellij.ide.util.PropertiesComponent
import com.intellij.icons.AllIcons
import com.intellij.ide.BrowserUtil
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.CollectionListModel
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.PopupHandler
import com.intellij.ui.SearchTextField
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.content.ContentFactory
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Dimension
import javax.swing.*
import javax.swing.event.DocumentEvent

class PrToolWindowFactory : ToolWindowFactory, DumbAware {
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val panel = PrPanel(project)
        listOf("Pull Requests" to panel, "Work Items" to WorkItemsPanel(project), "Pipelines" to PipelinesPanel(project),
            "Tags" to TagsPanel(project, toolWindow.disposable))
            .forEach { (name, view) ->
                val content = ContentFactory.getInstance().createContent(view, name, false)
                content.isCloseable = false
                toolWindow.contentManager.addContent(content)
            }
        Inbox.get(project).refresh()
        // The default height of a bottom tool window is too small for a review: enlarge it, once.
        val properties = PropertiesComponent.getInstance()
        if (toolWindow is ToolWindowEx && !properties.getBoolean(TALLER)) {
            properties.setValue(TALLER, true)
            ApplicationManager.getApplication().invokeLater { toolWindow.stretchHeight(JBUI.scale(180)) }
        }
    }
}

private const val TALLER = "adoreview.toolWindow.taller"

private enum class Filter(val label: String, val closedStatus: String? = null) {
    ALL("All"), TO_REVIEW("To review"), MINE("Mine"), DRAFTS("Drafts"), COMPLETED("Completed", "completed"), ABANDONED("Abandoned", "abandoned");

    fun accepts(item: InboxItem, me: String) = when (this) {
        ALL -> true
        TO_REVIEW -> item.section == Section.TO_REVIEW
        MINE -> item.pr.authorId == me
        DRAFTS -> item.pr.isDraft
            COMPLETED, ABANDONED -> true
    }
}

private class PrPanel(private val project: Project) : JPanel(BorderLayout()) {
    private val inbox = Inbox.get(project)
    private val model = CollectionListModel<InboxItem>()
    private val list = prList(model) { inbox.repositories.size > 1 }
    private val search = SearchTextField(false)
    private val detail = PrDetail(project) { closed.clear(); inbox.refresh() }
    /** Completed and abandoned pull requests, loaded when their filter is first chosen. */
    private val closed = mutableMapOf<Filter, List<InboxItem>>()
    private val loadingClosed = mutableSetOf<Filter>()
    private var filter = Filter.ALL
    private val chips = Filter.values().associateWith { f -> Chip(f.label, Palette.blue) { filter = f; refreshList() } }
    private var selectedKey: Pair<RepoRef, Int>? = null
    private var filtering = false

    init {
        search.preferredSize = Dimension(JBUI.scale(200), search.preferredSize.height)
        search.maximumSize = search.preferredSize
        search.textEditor.emptyText.text = "Search title, author, branch, #id"
        search.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = refreshList()
        })

        val actions = toolbar(this,
            action("Branch Graph", AllIcons.Vcs.Branch) { openGraph(project) },
            tfsMenu({ list.selectedValue?.pr }) { list.selectedValue?.pr?.repo ?: inbox.repositories.keys.firstOrNull() },
            action("Create Pull Request", AllIcons.General.Add) { createPullRequest(project, list.selectedValue?.pr?.repo) },
            action("Refresh", AllIcons.Actions.Refresh) { closed.clear(); inbox.refresh(); detail.reload() },
            action("Settings", AllIcons.General.Settings) {
                ShowSettingsUtil.getInstance().showSettingsDialog(project, AdoConfigurable::class.java)
                inbox.refresh()
            },
        )
        val top = JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(3, 8)
            add(row(*chips.values.toTypedArray(), search), BorderLayout.WEST)
            add(actions, BorderLayout.EAST)
        }

        list.addListSelectionListener {
            if (it.valueIsAdjusting || filtering) return@addListSelectionListener
            list.selectedValue?.let { item ->
                selectedKey = item.pr.repo to item.pr.id
                detail.show(item.pr)
            }
        }
        // The menu acts on the selection: a right click selects the pull request under the pointer first.
        list.addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mousePressed(e: java.awt.event.MouseEvent) {
                val index = list.locationToIndex(e.point)
                if (javax.swing.SwingUtilities.isRightMouseButton(e) && index >= 0) list.selectedIndex = index
            }
        })
        PopupHandler.installPopupMenu(list, com.intellij.openapi.actionSystem.DefaultActionGroup(*listActions()), "AdoReview.List")

        add(top, BorderLayout.NORTH)
        add(OnePixelSplitter(false, "adoreview.inbox.width", 0.4f).apply {
            firstComponent = JBScrollPane(list).apply { border = JBUI.Borders.empty() }
            secondComponent = detail
        }, BorderLayout.CENTER)

        inbox.onChange { refreshList() }
        inbox.onShow = { pr ->
            filter = Filter.ALL
            search.text = ""
            selectedKey = pr.repo to pr.id
            refreshList()
            detail.show(pr)
        }
        refreshList()
    }

    private fun loadClosed(f: Filter, status: String) {
        val repositories = inbox.repositories.keys.toList()
        if (repositories.isEmpty() || !loadingClosed.add(f)) return
        fun done(items: List<InboxItem>) {
            loadingClosed -= f
            closed[f] = items
            refreshList()
        }
        val section = if (f == Filter.COMPLETED) Section.COMPLETED else Section.ABANDONED
        background(project, "Loading $status pull requests", {
            val api = AdoApi.current()
            repositories.flatMap { api.closedPullRequests(it, status) }.sortedByDescending { it.id }
        }, failed = { done(emptyList()) }) { prs -> done(prs.map { InboxItem(it, section, -1, false, emptyList()) }) }
    }

    private fun listActions(): Array<AnAction> {
        fun selected() = list.selectedValue?.pr
        return arrayOf(
            *webActions { selected()?.let { WebLinks.current().pullRequest(it.repo, it.id) } },
            action("Compare Branches in TFS", AllIcons.Actions.Diff) {
                selected()?.let { BrowserUtil.browse(WebLinks.current().compare(it.repo, it.targetBranch, it.sourceBranch)) }
            },
            action("Show in Branch Graph", AllIcons.Vcs.Branch) { selected()?.let { openGraph(project, it) } },
            action("Checkout Source Branch", AllIcons.Actions.CheckOut) {
                selected()?.let { checkoutBranch(project, it.repo, it.sourceBranch) }
            },
        )
    }

    private fun refreshList() {
        val status = filter.closedStatus
        if (status != null && filter !in closed) loadClosed(filter, status)
        val all = if (status == null) inbox.items else closed[filter].orEmpty()
        chips.forEach { (f, chip) ->
            chip.text = if (f.closedStatus == null) "${f.label}  ${inbox.items.count { f.accepts(it, inbox.me.id) }}"
            else closed[f]?.let { "${f.label}  ${it.size}" } ?: f.label
            chip.selected = f == filter
        }
        val words = search.text.trim().lowercase()
        val shown = all.filter { filter.accepts(it, inbox.me.id) }.filter {
            words.isEmpty() || "#${it.pr.id} ${it.pr.title} ${it.pr.author} ${it.pr.sourceBranch} ${it.pr.targetBranch}"
                .lowercase().contains(words)
        }
        filtering = true
        model.replaceAll(shown)
        val index = shown.indexOfFirst { selectedKey == it.pr.repo to it.pr.id }
        if (index >= 0) list.selectedIndex = index else list.clearSelection()
        filtering = false
        list.emptyText.text = when {
            status != null && filter !in closed -> "Loading..."
            status != null && all.isEmpty() -> "No $status pull request"
            inbox.loading && all.isEmpty() -> "Loading..."
            inbox.problem != null && all.isEmpty() -> "Loading failed: ${inbox.problem}"
            inbox.repositories.isEmpty() -> "No Azure DevOps remote (.../_git/...) found. If the project just opened, press Refresh."
            all.isEmpty() -> "No active pull request"
            else -> "No pull request matches this filter"
        }
        all.firstOrNull { selectedKey == it.pr.repo to it.pr.id }?.let { detail.update(it.pr) }
    }
}

/** Asks for the details of a new pull request; [sourceBranch] is preselected, else the checked out branch. */
fun createPullRequest(project: Project, preferred: RepoRef?, sourceBranch: String? = null, done: () -> Unit = {}) {
    background(project, "Loading branches", {
        val found = GitRemotes.detect(project)
        val entry = preferred?.let { r -> found[r]?.let { r to it } }
            ?: found.entries.firstOrNull()?.toPair()
            ?: throw AdoException("No Azure DevOps remote found in this project.")
        val api = AdoApi.current()
        val template = findTemplate(java.io.File(entry.second.root.path))
        Triple(entry, api.branches(entry.first), api.defaultBranch(entry.first) to template)
    }) { (entry, branches, defaults) ->
        val (default, template) = defaults
        val (repo, local) = entry
        val dialog = CreatePrDialog(project, repo, branches, sourceBranch ?: local.currentBranchName, default, template)
        if (!dialog.showAndGet()) return@background
        val source = dialog.source.selectedItem as String
        val target = dialog.target.selectedItem as String
        val title = dialog.titleField.text.trim()
        val description = dialog.description.text
        val draft = dialog.draft.isSelected
        background(project, "Creating pull request", {
            AdoApi.current().createPullRequest(repo, source, target, title, description, draft)
        }) { id ->
            notify(project, "Pull request !$id created.")
            Inbox.get(project).refresh()
            done()
        }
    }
}

/** New pull requests and replies are announced without opening the tool window first. */
class StartTracking : ProjectActivity {
    override suspend fun execute(project: Project) {
        ApplicationManager.getApplication().invokeLater({ Inbox.get(project).refresh(quiet = true) }, project.disposed)
    }
}
