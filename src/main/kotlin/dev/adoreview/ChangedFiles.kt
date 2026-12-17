package dev.adoreview

import com.intellij.execution.runners.ExecutionUtil
import com.intellij.icons.AllIcons
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.DumbAwareToggleAction
import com.intellij.ui.*
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.tree.TreeUtil
import java.awt.CardLayout
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.*
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath

private const val TREE_KEY = "adoreview.files.tree"
private const val TO_REVIEW_KEY = "adoreview.files.toReview"

/** The kind of a change, as its letter in the list shows it. */
enum class ChangeKind(private val mark: String, val label: String) {
    ADDED("A", "Added"), MODIFIED("M", "Modified"), DELETED("D", "Deleted"), RENAMED("R", "Renamed");

    companion object {
        fun of(change: Change) = changeMark(change.type).first.let { letter -> entries.first { it.mark == letter } }
    }
}

/** The files of a pull request, as a flat list or as a folder tree. Both allow selecting several entries. */
class ChangedFiles(private val review: () -> Review?) : JPanel(CardLayout()) {
    private val model = CollectionListModel<Change>()
    private val list = JBList(model)
    private val treeModel = DefaultTreeModel(DefaultMutableTreeNode())
    private val tree = Tree(treeModel)
    private var all: List<Change> = emptyList()
    private var changes: List<Change> = emptyList() // those the filters let through
    private var toReviewOnly = PropertiesComponent.getInstance().getBoolean(TO_REVIEW_KEY, false)
    private val hidden = mutableSetOf<ChangeKind>()

    /** Told when the user changes a filter. */
    var onFilter: () -> Unit = {}

    /** How many files are listed, out of all those of the pull request. */
    val shownCount get() = changes.size
    private var asTree = PropertiesComponent.getInstance().getBoolean(TREE_KEY, false)

    val treeToggle = object : DumbAwareToggleAction("Show as Tree", null, AllIcons.Actions.GroupByPackage) {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
        override fun isSelected(e: AnActionEvent) = asTree
        override fun setSelected(e: AnActionEvent, state: Boolean) = switchTo(state)
    }

    val toReviewToggle = object : DumbAwareToggleAction("Show Only Files to Review", null, AllIcons.Actions.ToggleVisibility) {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
        override fun isSelected(e: AnActionEvent) = toReviewOnly
        override fun setSelected(e: AnActionEvent, state: Boolean) {
            toReviewOnly = state
            PropertiesComponent.getInstance().setValue(TO_REVIEW_KEY, state)
            filtersChanged()
        }
    }

    /** One checkbox per kind of change the pull request has. */
    val kindToggles = ChangeKind.entries.map { kind ->
        object : DumbAwareToggleAction(kind.label) {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
            override fun update(e: AnActionEvent) {
                super.update(e)
                val count = all.count { ChangeKind.of(it) == kind }
                e.presentation.setText("${kind.label} ($count)", false)
                e.presentation.isVisible = count > 0
            }
            override fun isSelected(e: AnActionEvent) = kind !in hidden
            override fun setSelected(e: AnActionEvent, state: Boolean) {
                if (state) hidden.remove(kind) else hidden.add(kind)
                filtersChanged()
            }
        }
    }

    val kindFilter = object : DefaultActionGroup(kindToggles) {
        init {
            templatePresentation.text = "Filter by Change Type"
            templatePresentation.icon = AllIcons.General.Filter
            templatePresentation.isPopupGroup = true
        }

        override fun getActionUpdateThread() = ActionUpdateThread.EDT
        override fun update(e: AnActionEvent) {
            // A dot tells that some files are hidden.
            e.presentation.icon = if (hidden.isEmpty()) AllIcons.General.Filter
            else ExecutionUtil.getLiveIndicator(AllIcons.General.Filter)
        }
    }

    init {
        list.cellRenderer = object : ColoredListCellRenderer<Change>() {
            override fun customizeCellRenderer(list: JList<out Change>, value: Change, index: Int, selected: Boolean, hasFocus: Boolean) {
                file(value)
                append("   ${value.path.substringBeforeLast('/')}", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
            }
        }
        tree.cellRenderer = object : ColoredTreeCellRenderer() {
            override fun customizeCellRenderer(tree: JTree, value: Any, selected: Boolean, expanded: Boolean, leaf: Boolean, row: Int, hasFocus: Boolean) {
                when (val item = (value as DefaultMutableTreeNode).userObject) {
                    is Change -> file(item)
                    is Folder -> folder(item)
                }
            }
        }
        tree.isRootVisible = false
        tree.showsRootHandles = true
        add(JBScrollPane(list).apply { border = JBUI.Borders.empty() }, "list")
        add(JBScrollPane(tree).apply { border = JBUI.Borders.empty() }, "tree")
        (layout as CardLayout).show(this, if (asTree) "tree" else "list")
    }

    private fun SimpleColoredComponent.file(change: Change) {
        val r = review() ?: return
        val viewed = r.isViewed(change)
        val name = change.path.substringAfterLast('/')
        icon = if (viewed) AllIcons.Actions.Checked else FileTypeManager.getInstance().getFileTypeByFileName(name).icon
        val (letter, color) = changeMark(change.type)
        append("$letter  ", SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, color))
        append(name, if (viewed) SimpleTextAttributes.GRAYED_ATTRIBUTES else SimpleTextAttributes.REGULAR_ATTRIBUTES)
        val open = r.threadsOf(change).count { !it.isResolved }
        if (open > 0) append("  $open open", SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, Palette.amber))
        val drafts = r.draftsOf(change).size
        if (drafts > 0) append("  $drafts draft", SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, Palette.blue))
    }

    private fun SimpleColoredComponent.folder(folder: Folder) {
        val r = review() ?: return
        val inside = folder.all()
        if (toReviewOnly) {
            icon = AllIcons.Nodes.Folder
            append(folder.name)
            append("   ${inside.size} to review", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
            return
        }
        val viewed = inside.count(r::isViewed)
        val done = viewed == inside.size
        icon = if (done) AllIcons.Actions.Checked else AllIcons.Nodes.Folder
        append(folder.name, if (done) SimpleTextAttributes.GRAYED_ATTRIBUTES else SimpleTextAttributes.REGULAR_ATTRIBUTES)
        append("   $viewed/${inside.size} viewed", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
    }

    fun show(new: List<Change>) {
        all = new.sortedBy { it.path }
        rebuild()
    }

    /** Another pull request has other kinds of changes: show them all again. */
    fun resetKinds() = hidden.clear()

    /** Marks or comment counts moved: same files, new rendering, unless a viewed file has to leave the list. */
    fun refresh() {
        if (filtered() == changes) {
            list.repaint()
            nodes().forEach(treeModel::nodeChanged)
            return
        }
        val index = list.minSelectionIndex
        val row = tree.minSelectionRow
        rebuild()
        // The selected files left the list: go on with the file that took their place.
        if (selected().isNotEmpty() || selectedFolders().isNotEmpty()) return
        if (!asTree) {
            if (index >= 0 && changes.isNotEmpty()) list.selectedIndex = index.coerceAtMost(changes.lastIndex)
        } else if (row >= 0) {
            fun isFile(r: Int) = (tree.getPathForRow(r).lastPathComponent as DefaultMutableTreeNode).userObject is Change
            val rows = 0 until tree.rowCount
            (rows.firstOrNull { it >= row && isFile(it) } ?: rows.lastOrNull(::isFile))?.let { tree.setSelectionRow(it) }
        }
    }

    private fun filtered(): List<Change> {
        val r = review()
        return all.filter { ChangeKind.of(it) !in hidden && !(toReviewOnly && r?.isViewed(it) == true) }
    }

    private fun filtersChanged() {
        rebuild()
        onFilter()
    }

    private fun rebuild() {
        val keep = selected().map { it.path }.toSet()
        val leadFolder = selectedFolders()
        val collapsed = nodes().filter { !it.isLeaf && !tree.isExpanded(TreePath(it.path)) }
            .mapNotNull { (it.userObject as? Folder)?.path }.toSet()
        changes = filtered()
        val empty = when {
            all.isEmpty() -> "No file"
            toReviewOnly && hidden.isEmpty() -> "Nothing left to review"
            else -> "No file matches the filters"
        }
        list.emptyText.text = empty
        tree.emptyText.text = empty
        model.replaceAll(changes)
        treeModel.setRoot(node(fileTree(changes)))
        TreeUtil.expandAll(tree)
        nodes().filter { (it.userObject as? Folder)?.path in collapsed }.toList().asReversed()
            .forEach { tree.collapsePath(TreePath(it.path)) }
        select(keep, leadFolder)
    }

    /** Every selected file, those inside selected folders included. */
    fun selected(): List<Change> =
        if (!asTree) list.selectedValuesList
        else tree.selectionPaths.orEmpty().flatMap { path ->
            when (val item = (path.lastPathComponent as DefaultMutableTreeNode).userObject) {
                is Change -> listOf(item)
                is Folder -> item.all()
                else -> emptyList()
            }
        }.distinct()

    /** The selected file, when the selection is exactly one file. */
    fun single(): Change? = if (selectedFolders().isEmpty()) selected().singleOrNull() else null

    /** Marks every selected file as viewed, or takes the mark back when all of them already have it. */
    fun toggleViewed() {
        val r = review() ?: return
        val targets = selected().ifEmpty { return }
        val viewed = !targets.all(r::isViewed)
        r.setViewed(targets, viewed)
        if (viewed) closeIfAllViewed(r.project, r)
    }

    fun install(open: () -> Unit, menu: ActionGroup) {
        for (component in listOf<JComponent>(list, tree)) {
            component.addKeyListener(object : KeyAdapter() {
                override fun keyPressed(e: KeyEvent) {
                    if (e.keyCode != KeyEvent.VK_SPACE && (e.keyCode != KeyEvent.VK_ENTER || single() == null)) return
                    if (e.keyCode == KeyEvent.VK_SPACE) toggleViewed() else open()
                    e.consume()
                }
            })
            object : DoubleClickListener() {
                override fun onDoubleClick(event: MouseEvent): Boolean {
                    if (toReviewOnly && onIcon(event)) return true // the marked file left: do not open the next one
                    if (single() == null) return false // a folder expands or collapses
                    open()
                    return true
                }
            }.installOn(component)
            component.addMouseListener(object : MouseAdapter() {
                // Added before the popup handler: a right-click outside the selection moves it first.
                override fun mousePressed(e: MouseEvent) {
                    if (SwingUtilities.isRightMouseButton(e) || e.isPopupTrigger) selectUnder(e)
                }

                // A click on the icon marks the file, or the whole folder, as viewed.
                override fun mouseClicked(e: MouseEvent) {
                    if (!SwingUtilities.isLeftMouseButton(e) || e.isShiftDown || e.isControlDown || e.isMetaDown) return
                    // A double-click opens the file: its second click takes the mark of the first one back.
                    // With viewed files hidden, the second click would land on the next file.
                    if (e.clickCount <= (if (toReviewOnly) 1 else 2) && onIcon(e)) toggleViewed()
                }
            })
            PopupHandler.installPopupMenu(component, menu, "AdoReview.Files")
        }
    }

    private fun onIcon(e: MouseEvent): Boolean {
        val bounds = if (e.component === list) {
            list.locationToIndex(e.point).takeIf { it >= 0 }?.let { list.getCellBounds(it, it) }
        } else {
            tree.getPathForLocation(e.x, e.y)?.let(tree::getPathBounds)
        } ?: return false
        return bounds.contains(e.point) && e.x - bounds.x < JBUI.scale(24)
    }

    private fun selectUnder(e: MouseEvent) {
        if (e.component === list) {
            val index = list.locationToIndex(e.point)
            if (index >= 0 && !list.isSelectedIndex(index)) list.selectedIndex = index
        } else {
            val row = tree.getClosestRowForLocation(e.x, e.y)
            if (row >= 0 && !tree.isRowSelected(row)) tree.setSelectionRow(row)
        }
    }

    private fun switchTo(state: Boolean) {
        if (state == asTree) return
        val keep = selected().map { it.path }.toSet()
        asTree = state
        PropertiesComponent.getInstance().setValue(TREE_KEY, state)
        select(keep, emptySet())
        (layout as CardLayout).show(this, if (state) "tree" else "list")
    }

    private fun selectedFolders(): Set<String> = if (!asTree) emptySet() else tree.selectionPaths.orEmpty()
        .mapNotNull { ((it.lastPathComponent as DefaultMutableTreeNode).userObject as? Folder)?.path }.toSet()

    private fun select(files: Set<String>, folders: Set<String>) {
        list.selectedIndices = changes.indices.filter { changes[it].path in files }.toIntArray()
        tree.selectionPaths = nodes().filter {
            when (val item = it.userObject) {
                is Folder -> item.path in folders
                // Files selected through their folder stay that way.
                is Change -> item.path in files && folders.none { folder -> item.path.startsWith("$folder/") }
                else -> false
            }
        }.map { TreePath(it.path) }.toList().toTypedArray()
    }

    private fun node(folder: Folder): DefaultMutableTreeNode = DefaultMutableTreeNode(folder).apply {
        folder.folders.forEach { add(node(it)) }
        folder.files.forEach { add(DefaultMutableTreeNode(it, false)) }
    }

    private fun nodes(): Sequence<DefaultMutableTreeNode> =
        (treeModel.root as DefaultMutableTreeNode).preorderEnumeration().asSequence()
            .filterIsInstance<DefaultMutableTreeNode>().drop(1)
}
