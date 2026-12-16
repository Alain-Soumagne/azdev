package dev.adoreview

import javax.swing.ScrollPaneConstants
import javax.swing.Icon
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.Disposable
import com.intellij.diff.DiffContentFactory
import git4idea.repo.GitRemote
import com.intellij.openapi.wm.ex.ToolWindowManagerListener
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.actionSystem.Separator
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.diff.DiffManager
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.icons.AllIcons
import com.intellij.ide.util.PropertiesComponent
import com.intellij.ide.BrowserUtil
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.LightVirtualFile
import com.intellij.ui.*
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import git4idea.branch.GitBrancher
import git4idea.commands.Git
import git4idea.commands.GitCommand
import git4idea.commands.GitLineHandler
import git4idea.fetch.GitFetchSupport
import git4idea.repo.GitRepository
import java.awt.*
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.geom.Path2D
import java.beans.PropertyChangeListener
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.swing.*
import javax.swing.event.DocumentEvent
import javax.swing.table.AbstractTableModel
import javax.swing.table.TableCellRenderer

private const val PAGE = 400

class GraphFile : LightVirtualFile("Branch Graph") {
    init { isWritable = false }

    /** The pull request the graph is limited to, or null for every branch. */
    var focus: PullRequest? = null
    var onFocus: () -> Unit = {}
}

/** The left stripe button: it opens the graph in the editor area, where there is room for it. */
class GraphToolWindowFactory : ToolWindowFactory, DumbAware {
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {}
}

class GraphToolWindowListener(private val project: Project) : ToolWindowManagerListener {
    override fun toolWindowShown(toolWindow: ToolWindow) {
        if (toolWindow.id != "Branch Graph") return
        ApplicationManager.getApplication().invokeLater({
            toolWindow.hide()
            openGraph(project)
        }, project.disposed)
    }
}

fun openGraph(project: Project, focus: PullRequest? = null) {
    val manager = FileEditorManager.getInstance(project)
    val file = manager.openFiles.firstOrNull { it is GraphFile } ?: GraphFile()
    (file as GraphFile).focus = focus
    manager.openFile(file, true)
    file.onFocus()
}

class GraphEditorProvider : FileEditorProvider, DumbAware {
    override fun accept(project: Project, file: VirtualFile) = file is GraphFile
    override fun createEditor(project: Project, file: VirtualFile): FileEditor = GraphEditor(project, file)
    override fun getEditorTypeId() = "adoreview.graph"
    override fun getPolicy() = FileEditorPolicy.HIDE_DEFAULT_EDITOR
}

private class GraphEditor(project: Project, private val file: VirtualFile) : UserDataHolderBase(), FileEditor {
    private val panel = GraphPanel(project, file as GraphFile, this)

    override fun getComponent(): JComponent = panel
    override fun getPreferredFocusedComponent(): JComponent = panel.table
    override fun getName() = "Branch graph"
    override fun getFile() = file
    override fun setState(state: FileEditorState) {}
    override fun isModified() = false
    override fun isValid() = true
    override fun addPropertyChangeListener(listener: PropertyChangeListener) {}
    override fun removePropertyChangeListener(listener: PropertyChangeListener) {}
    override fun dispose() {}

    init {
        // Whatever changes the repository, from this graph or elsewhere, shows at once.
        val later = Timer(300) { panel.load() }.apply { isRepeats = false }
        onRepositoriesChanged(project, this) { later.restart() }
    }
}

fun git(project: Project, repository: GitRepository, command: GitCommand, vararg parameters: String): String {
    val handler = GitLineHandler(project, repository.root, command)
    handler.addParameters(*parameters)
    handler.setSilent(true)
    handler.setStdoutSuppressed(true)
    return Git.getInstance().runCommand(handler).getOutputOrThrow()
}

/** Runs a Git command that changes the repository; [done] is called whether it succeeds or not. */
fun runGit(
    project: Project, repository: GitRepository, title: String, command: GitCommand, parameters: List<String>,
    remote: GitRemote? = null, done: () -> Unit,
) {
    FileDocumentManager.getInstance().saveAllDocuments()
    background(project, title, {
        val handler = GitLineHandler(project, repository.root, command)
        remote?.let { handler.setUrls(it.urls) }
        handler.addParameters(parameters)
        val result = Git.getInstance().runCommand(handler)
        // Also after a failure: a conflict leaves files to resolve.
        repository.update()
        VfsUtil.markDirtyAndRefresh(false, true, true, repository.root)
        if (!result.success()) throw AdoException(result.errorOutputAsJoinedString)
    }, { done() }) { done() }
}

private data class Loaded(val commits: List<Commit>, val rows: List<GraphRow>)

private data class FileChange(val status: String, val path: String, val originalPath: String)

private val LANES = listOf(0x3B82F6, 0xF97316, 0x22C55E, 0xA855F7, 0xEC4899, 0x14B8A6, 0xEAB308, 0xEF4444)
private fun laneColor(index: Int) = Color(LANES[index % LANES.size])
private const val MESSAGE_WIDTH = 360
private const val COLUMN_WIDTH = "adoreview.graph.column."
private val DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault())

private class GraphPanel(private val project: Project, private val file: GraphFile, parent: Disposable) : JPanel(BorderLayout()) {
    private val inbox = Inbox.get(project)
    private var data = Loaded(emptyList(), emptyList())
    private var limit = PAGE
    private var requested = 0
    private var graphWidth = 70

    private val repositoryBox = ComboBox<GitRepository>().apply {
        renderer = com.intellij.ui.dsl.listCellRenderer.textListCellRenderer("") { it.root.name }
        showRepositories(project)
    }
    private val repository: GitRepository? get() = repositoryBox.selectedItem as GitRepository?
    private val repo: RepoRef?
        get() = repository?.let { r ->
            val collection = AdoSettings.get().state.collectionUrl
            r.remotes.flatMap { it.urls }.firstNotNullOfOrNull { GitRemotes.parse(it, collection) }
        }

    private val model = object : AbstractTableModel() {
        override fun getRowCount() = data.commits.size
        override fun getColumnCount() = 5
        override fun getColumnName(column: Int) = listOf("Graph", "Commit message", "Author", "Date", "Hash")[column]
        override fun getValueAt(row: Int, column: Int): Any = data.commits[row].let {
            when (column) {
                2 -> it.author
                3 -> DATE.format(Instant.ofEpochSecond(it.time))
                4 -> it.hash.take(8)
                else -> it
            }
        }
    }
    val table = JBTable(model)
    private val search = SearchTextField(false)
    private val focusChip = Chip(color = Palette.blue) { file.focus = null; load() }.apply {
        toolTipText = "Show all branches again"
    }
    private val refModel = CollectionListModel<Pair<Ref, String>>()
    private val refList = object : JBList<Pair<Ref, String>>(refModel) {
        override fun getScrollableTracksViewportWidth() = true
        override fun getToolTipText(event: MouseEvent): String? =
            locationToIndex(event.point).takeIf { it >= 0 }?.let { model.getElementAt(it).first.name }
    }
    private val details = JBTextArea().apply {
        isEditable = false
        lineWrap = true
        wrapStyleWord = true
        border = JBUI.Borders.empty(8)
    }
    private val fileModel = CollectionListModel<FileChange>()
    private val fileList = JBList(fileModel)

    init {
        setUpTable()
        setUpSide()
        val actions = toolbar(this,
            action("Fetch All Remotes", AllIcons.Actions.CheckOut) { fetch() },
            action("Reload", AllIcons.Actions.Refresh) { load() },
            action("Load Older Commits", AllIcons.General.ArrowDown) { limit += PAGE; load() },
            tfsMenu { repo },
        )
        search.textEditor.emptyText.text = "Find message, author or hash, then Enter"
        search.preferredSize = Dimension(JBUI.scale(300), search.preferredSize.height)
        search.textEditor.addActionListener { find() }
        search.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = table.repaint()
        })
        add(JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(3, 8)
            add(row(repositoryBox, search, focusChip), BorderLayout.WEST)
            add(actions, BorderLayout.EAST)
        }, BorderLayout.NORTH)

        val bottom = OnePixelSplitter(false, "adoreview.graph.details", 0.55f).apply {
            firstComponent = JBScrollPane(details)
            secondComponent = JBScrollPane(fileList)
        }
        val center = OnePixelSplitter(true, "adoreview.graph.bottom", 0.74f).apply {
            firstComponent = JBScrollPane(table).apply { border = JBUI.Borders.empty() }
            secondComponent = bottom
        }
        add(OnePixelSplitter(false, "adoreview.graph.side", 0.2f).apply {
            firstComponent = JBScrollPane(refList).apply {
                horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
            }
            secondComponent = center
        }, BorderLayout.CENTER)

        repositoryBox.addActionListener { load() }
        val stop = inbox.onChange { table.repaint() }
        Disposer.register(parent) { stop() }
        file.onFocus = ::applyFocus
        applyFocus()
    }

    /** Selects the repository of the focused pull request, then reloads. */
    private fun applyFocus() {
        repositoryBox.showRepositories(project)
        file.focus?.let { pr ->
            GitRemotes.detect(project)[pr.repo]?.let { repositoryBox.selectedItem = it }
            data = Loaded(emptyList(), emptyList())
            model.fireTableDataChanged()
        }
        load()
    }

    fun load() {
        repositoryBox.showRepositories(project)
        val current = repository
        // Another repository was picked: the focused pull request does not apply there.
        if (file.focus != null && file.focus?.repo != repo) file.focus = null
        val focus = file.focus
        focusChip.isVisible = focus != null
        focus?.let { focusChip.text = "PR #${it.id}: ${it.sourceBranch} → ${it.targetBranch}  ✕" }
        val remote = current?.remotes?.firstOrNull { r ->
            r.urls.any { GitRemotes.parse(it, AdoSettings.get().state.collectionUrl) == focus?.repo }
        }?.name
        if (current == null) {
            table.emptyText.text = "No Git repository in this project"
            return
        }
        val request = ++requested
        val selected = data.commits.getOrNull(table.selectedRow)?.hash
        table.emptyText.text = "Loading..."
        background(project, "Loading the branch graph", {
            // Every branch and tag, also those older than the commits shown.
            fun readRefs() = parseRefs(git(project, current, GitCommand.FOR_EACH_REF, "--format=$REF_FORMAT",
                "refs/heads", "refs/remotes", "refs/tags"))
            var refs = readRefs()
            var revisions = listOf("--branches", "--remotes", "--tags", "HEAD")
            if (focus != null) {
                fun has(branch: String) = refs.any { it.first == Ref(RefKind.REMOTE, "$remote/$branch") }
                if (!has(focus.sourceBranch)) {
                    GitFetchSupport.fetchSupport(project).fetchAllRemotes(listOf(current)).throwExceptionIfFailed()
                    refs = readRefs()
                }
                check(has(focus.sourceBranch)) { "Branch ${focus.sourceBranch} no longer exists on the server" }
                revisions = listOf(focus.sourceBranch, focus.targetBranch).filter(::has).map { "refs/remotes/$remote/$it" }
            }
            val commits = parseLog(git(project, current, GitCommand.LOG, *revisions.toTypedArray(),
                "--topo-order", "--decorate=full", "--max-count=$limit", "--format=%H%x1f%P%x1f%an%x1f%at%x1f%D%x1f%s%x1e"))
            Loaded(commits, layoutGraph(commits)) to refs
        }) { (loaded, refs) ->
            if (request != requested) return@background
            data = loaded
            model.fireTableDataChanged()
            val lanes = (loaded.rows.maxOfOrNull { row -> row.edges.maxOfOrNull { maxOf(it.from, it.to) } ?: 0 } ?: 0) + 1
            graphWidth = lanes.coerceIn(3, 14) * 18 + 16
            fitColumns()
            refModel.replaceAll(refs)
            select(loaded.commits.indexOfFirst { it.hash == selected }.coerceAtLeast(0))
            sought?.let(::reveal)
        }
    }

    /** A commit older than those shown: load more until it appears. */
    private var sought: String? = null

    private fun reveal(hash: String) {
        val row = data.commits.indexOfFirst { it.hash == hash }
        // A branch or tag outside the focused pull request: show everything again to reach it.
        if (row < 0 && file.focus != null) {
            file.focus = null
            sought = hash
            load()
            return
        }
        sought = hash.takeIf { row < 0 && data.commits.size >= limit }
        if (row >= 0) select(row) else if (sought != null) {
            limit *= 2
            load()
        }
    }

    private fun fetch() {
        val current = repository ?: return
        background(project, "Fetching", {
            GitFetchSupport.fetchSupport(project).fetchAllRemotes(listOf(current)).throwExceptionIfFailed()
        }) { load() }
    }

    private fun select(row: Int) {
        if (row !in data.commits.indices) return
        table.setRowSelectionInterval(row, row)
        table.scrollRectToVisible(table.getCellRect(row, 0, true))
    }

    private fun matches(c: Commit, words: String) =
        c.subject.contains(words, true) || c.author.contains(words, true) || c.hash.startsWith(words, true) ||
                c.refs.any { it.name.contains(words, true) }

    private fun find() {
        val words = search.text.trim()
        if (words.isEmpty() || data.commits.isEmpty()) return
        val size = data.commits.size
        val from = table.selectedRow + 1
        (0 until size).map { (from + it) % size }.firstOrNull { matches(data.commits[it], words) }?.let(::select)
    }

    /** The pull request whose source branch ends at this commit. */
    private fun pullRequestsAt(c: Commit): List<PullRequest> {
        val here = repo ?: return emptyList()
        val branches = c.refs.filter { it.kind == RefKind.REMOTE }.map { it.name.substringAfter('/') }
        return inbox.items.map { it.pr }.filter { it.repo == here && it.sourceBranch in branches }
    }

    /** A width chosen by dragging a column, kept for the next time. */
    private fun savedWidth(column: Int) =
        PropertiesComponent.getInstance().getInt("$COLUMN_WIDTH$column", 0).takeIf { it > 0 }?.let { JBUI.scale(it) }

    private fun saveWidths() = (0 until table.columnCount).forEach { column ->
        val width = table.columnModel.getColumn(column).width
        // The message takes what is left, and a hidden column has no width to remember.
        if (column != 1 && width > 0) {
            PropertiesComponent.getInstance().setValue("$COLUMN_WIDTH$column", JBUI.unscale(width), 0)
        }
    }

    private fun setWidth(column: Int, width: Int) = table.columnModel.getColumn(column).run {
        minWidth = 0
        maxWidth = if (width == 0) 0 else Int.MAX_VALUE
        if (width > 0) minWidth = JBUI.scale(40)
        preferredWidth = width
        this.width = width
    }

    /** The message comes first: hash, then date, then author make room for it. */
    private fun fitColumns() {
        val graph = savedWidth(0) ?: JBUI.scale(graphWidth)
        setWidth(0, graph)
        var free = table.width - graph - JBUI.scale(MESSAGE_WIDTH)
        var used = graph
        listOf(2 to 120, 3 to 130, 4 to 80).forEach { (column, default) ->
            val width = savedWidth(column) ?: JBUI.scale(default)
            free -= width
            setWidth(column, if (free >= 0) width else 0)
            if (free >= 0) used += width
        }
        setWidth(1, maxOf(table.width - used, JBUI.scale(120)))
        table.revalidate()
        table.tableHeader.repaint()
    }

    private fun setUpTable() {
        table.rowHeight = JBUI.scale(28)
        table.setShowGrid(false)
        table.intercellSpacing = Dimension(0, 0)
        table.selectionModel.selectionMode = ListSelectionModel.SINGLE_SELECTION
        table.tableHeader.reorderingAllowed = false
        // Dragging the edge of a column trades width with its neighbour only.
        table.autoResizeMode = JTable.AUTO_RESIZE_NEXT_COLUMN
        fitColumns()
        // Compare widths around the gesture: the header does not always say which column is being resized.
        val drag = object : MouseAdapter() {
            private var before = emptyList<Int>()
            private fun widths() = (0 until table.columnCount).map { table.columnModel.getColumn(it).width }
            override fun mousePressed(e: MouseEvent) {
                before = widths()
            }
            override fun mouseReleased(e: MouseEvent) {
                if (widths() != before) saveWidths()
            }
        }
        table.tableHeader.addMouseListener(drag)
        table.addComponentListener(object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent) = fitColumns()
        })
        table.columnModel.getColumn(0).cellRenderer = GraphCell()
        table.columnModel.getColumn(1).cellRenderer = MessageCell()
        table.selectionModel.addListSelectionListener { if (!it.valueIsAdjusting) showCommit() }
        table.addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) = menu(e)
            override fun mouseReleased(e: MouseEvent) = menu(e)
            private fun menu(e: MouseEvent) {
                if (!e.isPopupTrigger) return
                val row = table.rowAtPoint(e.point)
                if (row < 0) return
                table.setRowSelectionInterval(row, row)
                commitMenu(data.commits[row], e.x, e.y)
            }
        })
    }

    private fun commitMenu(commit: Commit, x: Int, y: Int) {
        val current = repository ?: return
        val here = repo
        val brancher = GitBrancher.getInstance(project)
        val repositories = listOf(current)
        val head = current.currentBranchName
        val short = commit.hash.take(8)
        val actions = mutableListOf<AnAction>()
        fun separate() = actions.add(Separator.getInstance())

        for (ref in commit.refs.filter { it.kind != RefKind.HEAD }) {
            actions += DefaultActionGroup(refActions(ref)).apply {
                templatePresentation.text = if (ref.kind == RefKind.TAG) "Tag ${ref.name}" else ref.name
                templatePresentation.icon = if (ref.kind == RefKind.TAG) Icons.Tag else AllIcons.Vcs.Branch
                isPopup = true
            }
        }
        pullRequestsAt(commit).forEach { pr ->
            actions += action("Show Pull Request !${pr.id}", AllIcons.Vcs.Merge) {
                ToolWindowManager.getInstance(project).getToolWindow("Azure PRs")?.activate { inbox.onShow?.invoke(pr) }
            }
        }
        if (actions.isNotEmpty()) separate()

        actions += action("Checkout This Commit", AllIcons.Actions.CheckOut) {
            brancher.checkout(commit.hash, true, repositories, Runnable { load() })
        }
        actions += action("New Branch from Here...", AllIcons.General.Add) {
            ask("Branch name:", "New Branch from $short")?.let {
                brancher.checkoutNewBranchStartingFrom(it, commit.hash, repositories, Runnable { load() })
            }
        }
        actions += action("New Tag Here...", Icons.Tag) {
            ask("Tag name:", "New Tag on $short")?.let { brancher.createNewTag(it, commit.hash, repositories, Runnable { load() }) }
        }
        if (head != null) {
            separate()
            actions += action("Cherry-Pick Commit onto $head", AllIcons.Actions.MoveDown) {
                if (confirm("Cherry-Pick", "Apply commit $short on $head?")) {
                    runGit("Cherry-picking $short", GitCommand.CHERRY_PICK, mainLine(commit) + commit.hash)
                }
            }
            actions += action("Revert Commit", AllIcons.Actions.Rollback) {
                if (confirm("Revert", "Create a commit on $head that undoes $short?")) {
                    runGit("Reverting $short", GitCommand.REVERT, listOf("--no-edit") + mainLine(commit) + commit.hash)
                }
            }
            actions += action("Merge This Commit into $head", AllIcons.Vcs.Merge) {
                if (confirm("Merge", "Merge $short into $head?")) {
                    runGit("Merging $short", GitCommand.MERGE, listOf("--no-edit", commit.hash))
                }
            }
            actions += action("Rebase $head onto This Commit", AllIcons.Vcs.Branch) {
                if (confirm("Rebase", "Rebase $head onto $short? This rewrites its commits.")) {
                    brancher.rebase(repositories, commit.hash)
                }
            }
            actions += DefaultActionGroup(listOf(
                "Soft (keep changes staged)" to "--soft",
                "Mixed (keep changes, unstaged)" to "--mixed",
                "Hard (discard changes)" to "--hard",
            ).map { (label, mode) ->
                action(label) {
                    val warning = if (mode == "--hard") " Uncommitted changes are lost for good." else ""
                    if (confirm("Reset", "Move $head to $short?$warning")) {
                        runGit("Resetting $head", GitCommand.RESET, listOf(mode, commit.hash))
                    }
                }
            }).apply {
                templatePresentation.text = "Reset $head to Here"
                isPopup = true
            }
        }
        separate()
        actions += action("Copy Commit Hash", AllIcons.Actions.Copy) { copy(commit.hash) }
        actions += action("Copy Commit Message", AllIcons.Actions.Copy) { copy(commit.subject) }
        actions += webActions("Commit ") { here?.let { WebLinks.current().commit(it, commit.hash) } }
        popup(table, x, y, *actions.toTypedArray())
    }

    /** What can be done with one branch or tag. */
    private fun refActions(ref: Ref): List<AnAction> {
        val current = repository ?: return emptyList()
        val here = repo
        val brancher = GitBrancher.getInstance(project)
        val repositories = listOf(current)
        val head = current.currentBranchName
        val name = ref.name
        val remote = current.remotes.firstOrNull { it.name == "origin" } ?: current.remotes.firstOrNull()
        val actions = mutableListOf<AnAction>()
        if (ref.kind == RefKind.TAG) {
            actions += action("Checkout Tag", AllIcons.Actions.CheckOut) {
                brancher.checkout("refs/tags/$name", true, repositories, Runnable { load() })
            }
            if (remote != null) actions += action("Push Tag to ${remote.name}", AllIcons.Vcs.Push) {
                if (confirm("Push Tag", "Push tag $name to ${remote.name}?")) {
                    runGit("Pushing tag $name", GitCommand.PUSH, listOf(remote.name, "refs/tags/$name"), remote)
                }
            }
            actions += action("Delete Local Tag", AllIcons.General.Remove) {
                if (confirm("Delete Tag", "Delete the local tag $name?")) brancher.deleteTag(name, repositories)
            }
        } else {
            val local = ref.kind == RefKind.LOCAL
            val branch = if (local) name else name.substringAfter('/')
            val isHead = local && name == head
            if (!isHead) actions += action("Checkout", AllIcons.Actions.CheckOut) {
                if (!local && here != null) checkoutBranch(project, here, branch, ::load)
                else brancher.checkout(name, false, repositories, Runnable { load() })
            }
            if (isHead && remote != null) actions += action("Pull (Fast-Forward Only)", AllIcons.Actions.CheckOut) {
                runGit("Pulling $name", GitCommand.PULL, listOf("--ff-only", remote.name, name), remote)
            }
            if (local && remote != null) actions += action("Push to ${remote.name}", AllIcons.Vcs.Push) {
                if (confirm("Push", "Push $name to ${remote.name}?")) {
                    runGit("Pushing $name", GitCommand.PUSH, listOf("--set-upstream", remote.name, name), remote)
                }
            }
            if (!isHead && head != null) {
                actions += action("Merge into $head", AllIcons.Vcs.Merge) {
                    if (confirm("Merge", "Merge $name into $head?")) {
                        current.branches.findBranchByName(name)?.let { brancher.merge(it, GitBrancher.DeleteOnMergeOption.NOTHING, repositories) }
                    }
                }
                actions += action("Rebase $head onto This Branch", AllIcons.Vcs.Branch) {
                    if (confirm("Rebase", "Rebase $head onto $name? This rewrites its commits.")) brancher.rebase(repositories, name)
                }
                actions += action("Compare with $head", AllIcons.Actions.Diff) { brancher.compare(name, repositories) }
            }
            if (here != null) actions += action("Create Pull Request...", AllIcons.General.Add) {
                createPullRequest(project, here, branch)
            }
            actions += Separator.getInstance()
            if (local) actions += action("Rename...", AllIcons.Actions.Edit) {
                ask("New name:", "Rename $name", name)?.takeIf { it != name }?.let { brancher.renameBranch(name, it, repositories) }
            }
            if (local && !isHead) actions += action("Delete", AllIcons.General.Remove) {
                if (confirm("Delete Branch", "Delete the local branch $name?")) brancher.deleteBranch(name, repositories)
            }
            if (!local) actions += action("Delete on Server...", AllIcons.General.Remove) {
                if (confirm("Delete Remote Branch", "Delete $name on the server, for everyone?")) {
                    brancher.deleteRemoteBranch(name, repositories)
                }
            }
            if (here != null) actions += action("Open Branch in TFS", AllIcons.General.Web) {
                BrowserUtil.browse(WebLinks.current().branch(here, branch))
            }
        }
        actions += action("Copy Name", AllIcons.Actions.Copy) { copy(name) }
        return actions
    }

    /** A merge commit is replayed or undone against the branch it was merged into. */
    private fun mainLine(commit: Commit) = if (commit.parents.size > 1) listOf("-m", "1") else emptyList()

    private fun confirm(title: String, question: String) =
        Messages.showYesNoDialog(project, question, title, null) == Messages.YES

    private fun ask(label: String, title: String, initial: String = "") =
        Messages.showInputDialog(project, label, title, null, initial, null)?.trim()?.takeIf { it.isNotEmpty() }

    private fun runGit(title: String, command: GitCommand, parameters: List<String>, remote: GitRemote? = null) {
        val current = repository ?: return
        runGit(project, current, title, command, parameters, remote) { load() }
    }

    private fun setUpSide() {
        refList.cellRenderer = object : ColoredListCellRenderer<Pair<Ref, String>>() {
            override fun customizeCellRenderer(list: JList<out Pair<Ref, String>>, value: Pair<Ref, String>, index: Int, selected: Boolean, hasFocus: Boolean) {
                val ref = value.first
                icon = when (ref.kind) {
                    RefKind.TAG -> Icons.Tag
                    RefKind.REMOTE -> AllIcons.General.Web
                    else -> AllIcons.Vcs.Branch
                }
                val current = ref.kind == RefKind.LOCAL && ref.name == repository?.currentBranchName
                val metrics = list.getFontMetrics(if (current) list.font.deriveFont(Font.BOLD) else list.font)
                val room = list.width - icon.iconWidth - iconTextGap - JBUI.scale(16)
                append(if (room > 0) fit(metrics, ref.name, room) else ref.name,
                    if (current) SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES else SimpleTextAttributes.REGULAR_ATTRIBUTES)
            }
        }
        refList.emptyText.text = "No branch"
        ListSpeedSearch.installOn(refList) { it.first.name }
        refList.addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) = menu(e)
            override fun mouseReleased(e: MouseEvent) = menu(e)
            private fun menu(e: MouseEvent) {
                if (!e.isPopupTrigger) return
                val index = refList.locationToIndex(e.point)
                if (index < 0) return
                refList.selectedIndex = index
                popup(refList, e.x, e.y, *refActions(refModel.getElementAt(index).first).toTypedArray())
            }
        })
        refList.addListSelectionListener { if (!it.valueIsAdjusting) refList.selectedValue?.let { v -> reveal(v.second) } }

        fileList.cellRenderer = object : ColoredListCellRenderer<FileChange>() {
            override fun customizeCellRenderer(list: JList<out FileChange>, value: FileChange, index: Int, selected: Boolean, hasFocus: Boolean) {
                val name = value.path.substringAfterLast('/')
                icon = FileTypeManager.getInstance().getFileTypeByFileName(name).icon
                val color = when (value.status) {
                    "A" -> Palette.green
                    "D" -> Palette.red
                    "R" -> Palette.purple
                    else -> Palette.blue
                }
                append("${value.status}  ", SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, color))
                append(name)
                append("   ${value.path.substringBeforeLast('/', "")}", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
            }
        }
        fileList.emptyText.text = "Select a commit"
        object : DoubleClickListener() {
            override fun onDoubleClick(event: MouseEvent): Boolean { showFileDiff(); return true }
        }.installOn(fileList)
        PopupHandler.installPopupMenu(fileList, DefaultActionGroup(
            action("Show Diff", AllIcons.Actions.Diff) { showFileDiff() },
            *webActions("File ") {
                val here = repo
                val commit = data.commits.getOrNull(table.selectedRow)
                val file = fileList.selectedValue
                if (here == null || commit == null || file == null) null
                else WebLinks.current().commit(here, commit.hash) + "?path=" + java.net.URLEncoder.encode("/" + file.path, "UTF-8")
            },
        ), "AdoReview.CommitFiles")
    }

    private fun showCommit() {
        val current = repository ?: return
        val commit = data.commits.getOrNull(table.selectedRow) ?: return
        details.text = "${commit.subject}\n\n${commit.hash}\n${commit.author} · ${DATE.format(Instant.ofEpochSecond(commit.time))}"
        fileModel.removeAll()
        background(project, "Loading commit ${commit.hash.take(8)}", {
            val body = git(project, current, GitCommand.SHOW, "--no-patch", "--format=%b", commit.hash).trim()
            // A merge is compared with the branch it was merged into.
            val names = git(project, current, GitCommand.SHOW, "--first-parent", "-m", "--name-status", "-M", "--format=", commit.hash)
            body to names.lineSequence().map { it.split('\t') }.filter { it.size >= 2 }
                .map { FileChange(it[0].take(1), it.last(), it[1]) }.toList()
        }) { (body, files) ->
            if (data.commits.getOrNull(table.selectedRow)?.hash != commit.hash) return@background
            if (body.isNotEmpty()) details.text = "${details.text}\n\n$body"
            details.caretPosition = 0
            fileModel.replaceAll(files)
        }
    }

    private fun showFileDiff() {
        val current = repository ?: return
        val commit = data.commits.getOrNull(table.selectedRow) ?: return
        val change = fileList.selectedValue ?: return
        background(project, "Loading ${change.path}", {
            fun show(revision: String, path: String) = git(project, current, GitCommand.SHOW, "$revision:$path")
            val left = if (change.status == "A" || commit.parents.isEmpty()) "" else show(commit.parents[0], change.originalPath)
            left to if (change.status == "D") "" else show(commit.hash, change.path)
        }) { (left, right) ->
            val type = FileTypeManager.getInstance().getFileTypeByFileName(change.path.substringAfterLast('/'))
            val factory = DiffContentFactory.getInstance()
            DiffManager.getInstance().showDiff(project, SimpleDiffRequest(
                "${change.path} @ ${commit.hash.take(8)}",
                factory.create(project, left, type), factory.create(project, right, type),
                commit.parents.firstOrNull()?.take(8) ?: "-", commit.hash.take(8)
            ))
        }
    }

    /** Lanes and the commit dot with the initials of its author. */
    private inner class GraphCell : JComponent(), TableCellRenderer {
        private var row = 0
        private var selected = false

        override fun getTableCellRendererComponent(
            table: JTable, value: Any?, isSelected: Boolean, hasFocus: Boolean, row: Int, column: Int
        ): Component {
            this.row = row
            selected = isSelected
            return this
        }

        override fun paintComponent(graphics: Graphics) {
            val g = graphics.smooth()
            g.color = if (selected) table.selectionBackground else table.background
            g.fillRect(0, 0, width, height)
            val graph = data.rows.getOrNull(row) ?: return g.dispose()
            val step = JBUI.scale(18)
            fun x(lane: Int) = JBUI.scale(14) + lane * step
            val middle = height / 2.0
            g.stroke = BasicStroke(com.intellij.ui.scale.JBUIScale.scale(2f))
            for (edge in graph.edges) {
                g.color = laneColor(edge.color)
                val y1 = if (edge.top) 0.0 else middle
                val y2 = if (edge.top) middle else height.toDouble()
                val x1 = x(edge.from).toDouble()
                val x2 = x(edge.to).toDouble()
                g.draw(Path2D.Double().apply {
                    moveTo(x1, y1)
                    curveTo(x1, (y1 + y2) / 2, x2, (y1 + y2) / 2, x2, y2)
                })
            }
            val commit = data.commits[row]
            val cx = x(graph.lane)
            if (commit.parents.size > 1) {
                val d = JBUI.scale(9)
                g.color = laneColor(graph.color)
                g.fillOval(cx - d / 2, height / 2 - d / 2, d, d)
            } else {
                val d = JBUI.scale(20)
                g.color = laneColor(graph.color)
                g.fillOval(cx - d / 2 - 2, height / 2 - d / 2 - 2, d + 4, d + 4)
                paintAvatar(g, commit.author, cx - d / 2, height / 2 - d / 2, d)
            }
            g.dispose()
        }
    }

    /** Branch, tag and pull request labels, then the message. */
    private inner class MessageCell : JComponent(), TableCellRenderer {
        private var row = 0
        private var selected = false

        override fun getTableCellRendererComponent(
            table: JTable, value: Any?, isSelected: Boolean, hasFocus: Boolean, row: Int, column: Int
        ): Component {
            this.row = row
            selected = isSelected
            return this
        }

        override fun paintComponent(graphics: Graphics) {
            val g = graphics.smooth()
            g.color = if (selected) table.selectionBackground else table.background
            g.fillRect(0, 0, width, height)
            val commit = data.commits.getOrNull(row) ?: return g.dispose()
            val color = laneColor(data.rows[row].color)
            var x = JBUI.scale(4)
            fun chip(text: String, chipColor: Color, icon: Icon? = null) {
                x += paintChip(g, text, chipColor, x, height / 2, icon) + JBUI.scale(4)
            }
            pullRequestsAt(commit).forEach { chip("PR !${it.id}", Palette.green) }
            // A local branch and its remote at the same commit share one label.
            val local = commit.refs.filter { it.kind == RefKind.LOCAL }.map { it.name }
            val head = repository?.currentBranchName
            commit.refs.filter { it.kind == RefKind.LOCAL }.forEach { chip(if (it.name == head) "✓ ${it.name}" else it.name, color) }
            commit.refs.filter { it.kind == RefKind.REMOTE && it.name.substringAfter('/') !in local }.forEach { chip(it.name, color) }
            commit.refs.filter { it.kind == RefKind.TAG }.forEach { chip(it.name, Palette.grey, Icons.ChipTag) }
            val words = search.text.trim()
            val found = words.isNotEmpty() && matches(commit, words)
            g.font = JBUI.Fonts.label().let { if (found) it.deriveFont(Font.BOLD) else it }
            g.color = when {
                selected -> table.selectionForeground
                found -> Palette.amber
                commit.parents.size > 1 || words.isNotEmpty() -> UIUtil.getContextHelpForeground()
                else -> table.foreground
            }
            val metrics = g.fontMetrics
            x += JBUI.scale(4)
            g.drawString(fit(g, commit.subject, width - x), x, (height - metrics.height) / 2 + metrics.ascent)
            g.dispose()
        }
    }
}
