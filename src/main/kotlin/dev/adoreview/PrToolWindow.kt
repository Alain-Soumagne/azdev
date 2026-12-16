package dev.adoreview

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.*
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.*
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.content.ContentFactory
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import javax.swing.*

class PrToolWindowFactory : ToolWindowFactory, DumbAware {
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val panel = PrPanel(project)
        toolWindow.contentManager.addContent(ContentFactory.getInstance().createContent(panel, "", false))
        panel.refresh()
    }
}

private class PrPanel(private val project: Project) : SimpleToolWindowPanel(true, true) {
    private val prModel = CollectionListModel<PullRequest>()
    private val prList = JBList(prModel)
    private val fileModel = CollectionListModel<Change>()
    private val fileList = JBList(fileModel)
    private val threadModel = CollectionListModel<CommentThread>()
    private val threadList = JBList(threadModel)
    private val header = JBLabel()
    private var repositories = emptyMap<RepoRef, git4idea.repo.GitRepository>()
    private var review: Review? = null
    private var stopListening: (() -> Unit)? = null
    private var requested = 0

    init {
        prList.cellRenderer = renderer<PullRequest> { pr ->
            append("!${pr.id}  ", SimpleTextAttributes.GRAYED_ATTRIBUTES)
            append(pr.title)
            if (pr.isDraft) append("  [draft]", SimpleTextAttributes.GRAYED_ATTRIBUTES)
            append("   ${pr.author} · ${pr.sourceBranch} → ${pr.targetBranch}", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
            if (repositories.size > 1) append("   ${pr.repo}", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
        }
        fileList.cellRenderer = renderer<Change> { change ->
            icon = com.intellij.openapi.fileTypes.FileTypeManager.getInstance()
                .getFileTypeByFileName(change.path.substringAfterLast('/')).icon
            append(change.path.substringAfterLast('/'))
            append("  ${change.type}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
            val open = review?.threadsOf(change)?.count { !it.isResolved } ?: 0
            if (open > 0) append("  $open open", SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
            append("   ${change.path.substringBeforeLast('/')}", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
        }
        threadList.cellRenderer = renderer<CommentThread> { t ->
            icon = if (t.isResolved) AllIcons.General.InspectionsOK else AllIcons.General.Balloon
            val first = t.comments.first()
            append("${first.author}: ")
            append(first.content.lineSequence().first().take(120))
            val replies = t.comments.size - 1
            if (replies > 0) append("  (+$replies)", SimpleTextAttributes.GRAYED_ATTRIBUTES)
            val where = t.filePath?.let { it.substringAfterLast('/') + (t.anchor?.let { a -> ":${a.startLine}" } ?: "") } ?: "general"
            append("   $where · ${t.status}", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
        }

        prList.addListSelectionListener { if (!it.valueIsAdjusting) select(prList.selectedValue) }
        onActivate(fileList) { fileList.selectedValue?.let { c -> review?.let { r -> openDiff(project, r, c) } } }
        onActivate(threadList) { threadList.selectedValue?.let { t -> review?.let { r -> ThreadDialog(project, r, t).show() } } }
        PopupHandler.installPopupMenu(fileList, DefaultActionGroup(
            action("Show Diff", AllIcons.Actions.Diff) { fileList.selectedValue?.let { c -> review?.let { r -> openDiff(project, r, c) } } },
            action("Open Local File", AllIcons.Actions.EditSource) { fileList.selectedValue?.let { openLocal(it.path, 1) } },
            action("Comment on File", AllIcons.General.Balloon) { commentFile() }
        ), "AdoReview.Files")
        PopupHandler.installPopupMenu(threadList, DefaultActionGroup(
            action("Open Discussion", AllIcons.General.Balloon) { threadList.selectedValue?.let { t -> review?.let { r -> ThreadDialog(project, r, t).show() } } },
            action("Open Local File", AllIcons.Actions.EditSource) {
                threadList.selectedValue?.let { t -> t.filePath?.let { openLocal(it, t.anchor?.startLine ?: 1) } }
            }
        ), "AdoReview.Threads")

        val details = JPanel(BorderLayout()).apply {
            add(JPanel(BorderLayout()).apply {
                header.border = JBUI.Borders.empty(4, 8)
                add(header, BorderLayout.CENTER)
                add(toolbar(this@PrPanel,
                    action("Add General Comment", AllIcons.General.Add) { commentGeneral() },
                    voteGroup()
                ), BorderLayout.SOUTH)
            }, BorderLayout.NORTH)
            add(JBTabbedPane().apply {
                addTab("Files", JBScrollPane(fileList))
                addTab("Discussions", JBScrollPane(threadList))
            }, BorderLayout.CENTER)
        }
        setContent(OnePixelSplitter(false, 0.45f).apply {
            firstComponent = JBScrollPane(prList)
            secondComponent = details
        })
        toolbar = toolbar(this,
            action("Refresh", AllIcons.Actions.Refresh) { refresh() },
            action("Create Pull Request", AllIcons.General.Add) { createPr() },
            action("Settings", AllIcons.General.Settings) {
                ShowSettingsUtil.getInstance().showSettingsDialog(project, AdoConfigurable::class.java)
                refresh()
            }
        )
        fileList.emptyText.text = "Select a pull request"
        threadList.emptyText.text = "No discussion"
    }

    fun refresh() {
        prList.emptyText.text = "Loading..."
        val selected = prList.selectedValue?.let { it.repo to it.id }
        prModel.removeAll()
        background(project, "Loading pull requests", {
            val found = GitRemotes.detect(project)
            val api = if (found.isEmpty()) null else AdoApi.current()
            val all = mutableListOf<PullRequest>()
            val errors = mutableListOf<String>()
            for (repo in found.keys) {
                try { all += api!!.activePullRequests(repo) }
                catch (e: Exception) { errors += "$repo: ${e.message}" }
            }
            Triple(found, all.sortedByDescending { it.id }, errors)
        }, failed = { prList.emptyText.text = "Loading failed, see the notification" }) { (found, all, errors) ->
            repositories = found
            prModel.replaceAll(all)
            prList.emptyText.text = when {
                found.isEmpty() -> "No Azure DevOps remote (.../_git/...) found. If the project just opened, press Refresh."
                errors.isNotEmpty() -> "Loading failed, see the notification"
                else -> "No active pull request in ${found.keys.joinToString()}"
            }
            errors.forEach { notify(project, it, com.intellij.notification.NotificationType.ERROR) }
            val index = all.indexOfFirst { selected == it.repo to it.id }
            if (index >= 0) prList.selectedIndex = index else select(null)
        }
    }

    private fun select(pr: PullRequest?) {
        stopListening?.invoke()
        review = null
        fileModel.removeAll()
        threadModel.removeAll()
        header.text = ""
        val request = ++requested
        if (pr == null) return
        header.text = "Loading !${pr.id}..."
        background(
            project, "Loading pull request ${pr.id}", { Review.load(project, pr) },
            failed = { if (request == requested) header.text = "Loading !${pr.id} failed, see the notification" },
        ) { loaded ->
            if (request != requested) return@background // another pull request was selected meanwhile
            review = loaded
            stopListening = loaded.onChange { showThreads(loaded) }
            fileModel.replaceAll(loaded.changes.sortedBy { it.path })
            showThreads(loaded)
            val votes = pr.reviewers.joinToString { (name, vote) -> "${escape(name)}: ${voteLabel(vote)}" }
            header.text = "<html><b>!${pr.id} ${escape(pr.title)}</b><br>${escape(pr.description).take(600).replace("\n", "<br>")}" +
                    (if (votes.isEmpty()) "" else "<br><i>$votes</i>") + "</html>"
        }
    }

    private fun showThreads(r: Review) {
        threadModel.replaceAll(r.threads.sortedWith(compareBy<CommentThread> { it.isResolved }.thenBy { it.filePath ?: "" }))
        fileList.repaint()
    }

    private fun commentGeneral() {
        val r = review ?: return
        val text = askText(project, "Comment on the pull request") ?: return
        r.update("Posting comment") { createThread(r.pr, text) }
    }

    private fun commentFile() {
        val r = review ?: return
        val change = fileList.selectedValue ?: return
        val text = askText(project, "Comment on ${change.path}") ?: return
        r.update("Posting comment") { createThread(r.pr, text, r.iteration, change) }
    }

    private fun voteGroup(): DefaultActionGroup {
        val group = DefaultActionGroup("Vote", true)
        group.templatePresentation.icon = AllIcons.Actions.Checked
        listOf(10, 5, -5, -10, 0).forEach { vote ->
            group.add(action(if (vote == 0) "Reset vote" else voteLabel(vote), null) {
                val pr = review?.pr ?: return@action
                background(project, "Voting", { AdoApi.current().vote(pr, vote) }) {
                    notify(project, "Vote saved on !${pr.id}: ${voteLabel(vote)}")
                    refresh()
                }
            })
        }
        return group
    }

    private fun createPr() {
        background(project, "Loading branches", {
            val found = GitRemotes.detect(project)
            val entry = prList.selectedValue?.repo?.let { r -> found[r]?.let { r to it } }
                ?: found.entries.firstOrNull()?.toPair()
                ?: throw AdoException("No Azure DevOps remote found in this project.")
            val api = AdoApi.current()
            Triple(entry, api.branches(entry.first), api.defaultBranch(entry.first))
        }) { (entry, branches, default) ->
            val (repo, local) = entry
            val dialog = CreatePrDialog(project, repo, branches, local.currentBranchName, default)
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
                refresh()
            }
        }
    }

    /** Opens the file of the open project, which may be on another branch than the pull request. */
    private fun openLocal(path: String, line: Int) {
        val repository = review?.pr?.repo?.let { repositories[it] } ?: return
        val file = LocalFileSystem.getInstance().refreshAndFindFileByPath(repository.root.path + path)
        if (file == null) notify(project, "$path does not exist in the local branch.")
        else OpenFileDescriptor(project, file, (line - 1).coerceAtLeast(0), 0).navigate(true)
    }

    private fun voteLabel(vote: Int) = when (vote) {
        10 -> "Approved"
        5 -> "Approved with suggestions"
        -5 -> "Waiting for author"
        -10 -> "Rejected"
        else -> "No vote"
    }

    private fun escape(s: String) = com.intellij.openapi.util.text.StringUtil.escapeXmlEntities(s)

    private fun <T> renderer(paint: ColoredListCellRenderer<T>.(T) -> Unit) = object : ColoredListCellRenderer<T>() {
        override fun customizeCellRenderer(list: JList<out T>, value: T, index: Int, selected: Boolean, hasFocus: Boolean) = paint(value)
    }

    private fun onActivate(list: JList<*>, run: () -> Unit) {
        object : DoubleClickListener() {
            override fun onDoubleClick(event: MouseEvent): Boolean { run(); return true }
        }.installOn(list)
        list.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) { if (e.keyCode == KeyEvent.VK_ENTER) run() }
        })
    }

    private fun action(text: String, icon: Icon?, run: () -> Unit): AnAction =
        object : DumbAwareAction(text, null, icon) {
            override fun actionPerformed(e: AnActionEvent) = run()
        }

    private fun toolbar(target: JComponent, vararg actions: AnAction): JComponent {
        val bar = ActionManager.getInstance().createActionToolbar("AdoReview", DefaultActionGroup(*actions), true)
        bar.targetComponent = target
        return bar.component
    }
}
