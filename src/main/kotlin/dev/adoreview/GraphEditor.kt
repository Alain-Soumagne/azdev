package dev.adoreview

import com.intellij.diff.DiffContentFactory
import com.intellij.diff.DiffManager
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.icons.AllIcons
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
}

fun openGraph(project: Project) {
    val manager = FileEditorManager.getInstance(project)
    val file = manager.openFiles.firstOrNull { it is GraphFile } ?: GraphFile()
    manager.openFile(file, true)
}

class GraphEditorProvider : FileEditorProvider, DumbAware {
    override fun accept(project: Project, file: VirtualFile) = file is GraphFile
    override fun createEditor(project: Project, file: VirtualFile): FileEditor = GraphEditor(project, file)
    override fun getEditorTypeId() = "adoreview.graph"
    override fun getPolicy() = FileEditorPolicy.HIDE_DEFAULT_EDITOR
}

private class GraphEditor(project: Project, private val file: VirtualFile) : UserDataHolderBase(), FileEditor {
    private val panel = GraphPanel(project)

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
}

private fun git(project: Project, repository: GitRepository, command: GitCommand, vararg parameters: String): String {
    val handler = GitLineHandler(project, repository.root, command)
    handler.addParameters(*parameters)
    handler.setSilent(true)
    handler.setStdoutSuppressed(true)
    return Git.getInstance().runCommand(handler).getOutputOrThrow()
}

private data class Loaded(val commits: List<Commit>, val rows: List<GraphRow>)

private data class FileChange(val status: String, val path: String, val originalPath: String)

private val LANES = listOf(0x3B82F6, 0xF97316, 0x22C55E, 0xA855F7, 0xEC4899, 0x14B8A6, 0xEAB308, 0xEF4444)
private fun laneColor(index: Int) = Color(LANES[index % LANES.size])
private const val MESSAGE_WIDTH = 360
private val DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault())

private class GraphPanel(private val project: Project) : JPanel(BorderLayout()) {
    private val inbox = Inbox.get(project)
    private var data = Loaded(emptyList(), emptyList())
    private var limit = PAGE
    private var requested = 0

    private val repositories = git4idea.repo.GitRepositoryManager.getInstance(project).repositories
    private val repositoryBox = ComboBox(repositories.toTypedArray()).apply {
        renderer = com.intellij.ui.dsl.listCellRenderer.textListCellRenderer("") { it.root.name }
        isVisible = repositories.size > 1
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
    private val refModel = CollectionListModel<Pair<Ref, Int>>()
    private val refList = JBList(refModel)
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
            add(row(repositoryBox, search), BorderLayout.WEST)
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
            firstComponent = JBScrollPane(refList)
            secondComponent = center
        }, BorderLayout.CENTER)

        repositoryBox.addActionListener { load() }
        inbox.onChange { table.repaint() }
        load()
    }

    private fun load() {
        val current = repository
        if (current == null) {
            table.emptyText.text = "No Git repository in this project"
            return
        }
        val request = ++requested
        val selected = data.commits.getOrNull(table.selectedRow)?.hash
        table.emptyText.text = "Loading..."
        background(project, "Loading the branch graph", {
            val commits = parseLog(git(project, current, GitCommand.LOG, "--branches", "--remotes", "--tags", "HEAD",
                "--topo-order", "--decorate=full", "--max-count=$limit", "--format=%H%x1f%P%x1f%an%x1f%at%x1f%D%x1f%s%x1e"))
            Loaded(commits, layoutGraph(commits))
        }) { loaded ->
            if (request != requested) return@background
            data = loaded
            model.fireTableDataChanged()
            val lanes = (loaded.rows.maxOfOrNull { row -> row.edges.maxOfOrNull { maxOf(it.from, it.to) } ?: 0 } ?: 0) + 1
            fixWidth(0, lanes.coerceIn(3, 14) * 18 + 16)
            fitColumns()
            val order = mapOf(RefKind.LOCAL to 0, RefKind.REMOTE to 1, RefKind.TAG to 2)
            refModel.replaceAll(loaded.commits.flatMapIndexed { i, c -> c.refs.filter { it.kind != RefKind.HEAD }.map { it to i } }
                .sortedWith(compareBy<Pair<Ref, Int>> { order[it.first.kind] }.thenBy { it.first.name.lowercase() }))
            select(loaded.commits.indexOfFirst { it.hash == selected }.coerceAtLeast(0))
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

    private fun fixWidth(column: Int, width: Int) = table.columnModel.getColumn(column).run {
        maxWidth = JBUI.scale(width)
        minWidth = JBUI.scale(width)
        preferredWidth = JBUI.scale(width)
    }

    /** The message comes first: hash, then date, then author make room for it. */
    private fun fitColumns() {
        var free = table.width - table.columnModel.getColumn(0).width - JBUI.scale(MESSAGE_WIDTH)
        listOf(2 to 120, 3 to 130, 4 to 80).forEach { (column, width) ->
            free -= JBUI.scale(width)
            fixWidth(column, if (free >= 0) width else 0)
        }
    }

    private fun setUpTable() {
        table.rowHeight = JBUI.scale(28)
        table.setShowGrid(false)
        table.intercellSpacing = Dimension(0, 0)
        table.selectionModel.selectionMode = ListSelectionModel.SINGLE_SELECTION
        table.tableHeader.reorderingAllowed = false
        table.autoResizeMode = JTable.AUTO_RESIZE_SUBSEQUENT_COLUMNS
        fixWidth(0, 70)
        table.columnModel.getColumn(1).preferredWidth = JBUI.scale(800)
        fitColumns()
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
        val links = WebLinks.current()
        val brancher = GitBrancher.getInstance(project)
        val actions = mutableListOf(*webActions("Commit ") { here?.let { links.commit(it, commit.hash) } })
        actions += action("Copy Commit Hash", AllIcons.Actions.Copy) { copy(commit.hash) }
        for (ref in commit.refs.filter { it.kind == RefKind.LOCAL || it.kind == RefKind.REMOTE }) {
            val name = if (ref.kind == RefKind.REMOTE) ref.name.substringAfter('/') else ref.name
            actions += action("Checkout $name", AllIcons.Actions.CheckOut) {
                val remote = here
                if (ref.kind == RefKind.REMOTE && remote != null) checkoutBranch(project, remote, name, ::load)
                else brancher.checkout(name, false, listOf(current), Runnable { load() })
            }
            if (here != null) actions += action("Open Branch $name in TFS", AllIcons.General.Web) {
                BrowserUtil.browse(links.branch(here, name))
            }
        }
        pullRequestsAt(commit).forEach { pr ->
            actions += action("Open Pull Request !${pr.id} in TFS", AllIcons.Vcs.Merge) {
                BrowserUtil.browse(links.pullRequest(pr.repo, pr.id))
            }
        }
        actions += action("New Branch from Here...", AllIcons.General.Add) {
            val name = Messages.showInputDialog(project, "Branch name:", "New Branch from ${commit.hash.take(8)}", null)?.trim()
            if (!name.isNullOrEmpty()) {
                brancher.checkoutNewBranchStartingFrom(name, commit.hash, listOf(current), Runnable { load() })
            }
        }
        popup(table, x, y, *actions.toTypedArray())
    }

    private fun setUpSide() {
        refList.cellRenderer = object : ColoredListCellRenderer<Pair<Ref, Int>>() {
            override fun customizeCellRenderer(list: JList<out Pair<Ref, Int>>, value: Pair<Ref, Int>, index: Int, selected: Boolean, hasFocus: Boolean) {
                val ref = value.first
                icon = when (ref.kind) {
                    RefKind.TAG -> AllIcons.Nodes.Tag
                    RefKind.REMOTE -> AllIcons.General.Web
                    else -> AllIcons.Vcs.Branch
                }
                val current = ref.kind == RefKind.LOCAL && ref.name == repository?.currentBranchName
                append(ref.name, if (current) SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES else SimpleTextAttributes.REGULAR_ATTRIBUTES)
            }
        }
        refList.emptyText.text = "No branch"
        ListSpeedSearch.installOn(refList) { it.first.name }
        refList.addListSelectionListener { if (!it.valueIsAdjusting) refList.selectedValue?.let { v -> select(v.second) } }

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
            fun chip(text: String, chipColor: Color) {
                x += paintChip(g, text, chipColor, x, height / 2) + JBUI.scale(4)
            }
            pullRequestsAt(commit).forEach { chip("PR !${it.id}", Palette.green) }
            // A local branch and its remote at the same commit share one label.
            val local = commit.refs.filter { it.kind == RefKind.LOCAL }.map { it.name }
            val head = repository?.currentBranchName
            commit.refs.filter { it.kind == RefKind.LOCAL }.forEach { chip(if (it.name == head) "✓ ${it.name}" else it.name, color) }
            commit.refs.filter { it.kind == RefKind.REMOTE && it.name.substringAfter('/') !in local }.forEach { chip(it.name, color) }
            commit.refs.filter { it.kind == RefKind.TAG }.forEach { chip("⌂ ${it.name}", Palette.grey) }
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
