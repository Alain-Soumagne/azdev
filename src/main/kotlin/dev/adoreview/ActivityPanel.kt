package dev.adoreview

import com.intellij.icons.AllIcons
import com.intellij.ide.BrowserUtil
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.project.DumbAwareToggleAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.CollectionListModel
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.DoubleClickListener
import com.intellij.ui.PopupHandler
import com.intellij.ui.SearchTextField
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import git4idea.config.GitConfigUtil
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.event.HierarchyEvent
import java.awt.event.MouseEvent
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.SwingUtilities
import javax.swing.event.DocumentEvent

private sealed interface ActivityRow
private data class DayRow(val day: LocalDate, val commits: Int, val comments: Int) : ActivityRow
private data class ItemRow(val item: Activity) : ActivityRow

/** My commits and comments of the last weeks, in the projects ticked on the left: the raw material of a timesheet. */
class ActivityPanel(private val project: Project) : JPanel(BorderLayout()) {
    private val model = CollectionListModel<ActivityRow>()
    private val list = JBList(model)
    private val projects = com.intellij.ui.CheckBoxList<String>()
    private val reloadTimer = javax.swing.Timer(700) { load() }.apply { isRepeats = false }
    private val weeksBox = ComboBox(arrayOf(1, 2, 3, 4))
    private val search = SearchTextField(false)
    private var all: List<Activity> = emptyList()
    private var shown: List<Activity> = emptyList()
    private var loaded = false
    private var filling = false
    private var prepared = false
    private var request = 0
    private val kinds = mutableSetOf(ActivityKind.COMMIT, ActivityKind.COMMENT)

    private val copyDay: AnAction = action("Copy Day for Timesheet", AllIcons.Actions.Copy, { selectedDay() != null }) {
        val day = selectedDay() ?: return@action
        copy(activityText(shown.filter { it.day() == day }))
        notify(project, "${dayLabel(day)} copied.")
    }

    init {
        weeksBox.selectedItem = 2
        weeksBox.renderer = com.intellij.ui.dsl.listCellRenderer.textListCellRenderer("") { "Last $it week${if (it == 1) "" else "s"}" }
        search.textEditor.emptyText.text = "Search"
        search.preferredSize = Dimension(JBUI.scale(180), search.preferredSize.height)
        search.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = filter()
        })
        projects.addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mousePressed(e: MouseEvent) = popup(e)
            override fun mouseReleased(e: MouseEvent) = popup(e)
            private fun popup(e: MouseEvent) {
                if (!e.isPopupTrigger) return
                val index = projects.locationToIndex(e.point).takeIf { it >= 0 } ?: return
                val name = projects.getItemAt(index) ?: return
                val pin = pinned().any { it.equals(name, true) }
                val menu = com.intellij.openapi.ui.popup.JBPopupFactory.getInstance().createActionGroupPopup(null,
                    DefaultActionGroup(action(if (pin) "Unpin" else "Pin to Top", AllIcons.General.Pin_tab) { togglePin(name) }),
                    com.intellij.ide.DataManager.getInstance().getDataContext(projects),
                    com.intellij.openapi.ui.popup.JBPopupFactory.ActionSelectionAid.SPEEDSEARCH, false)
                menu.show(com.intellij.ui.awt.RelativePoint(e))
            }
        })
        projects.setCheckBoxListListener { _, _ -> if (!filling) { saveSelection(); reloadTimer.restart() } }
        weeksBox.addActionListener { if (loaded) load() }

        list.emptyText.text = "Loading..."
        list.cellRenderer = object : ColoredListCellRenderer<ActivityRow>() {
            override fun customizeCellRenderer(l: JList<out ActivityRow>, row: ActivityRow, index: Int, selected: Boolean, hasFocus: Boolean) {
                border = JBUI.Borders.empty(3, 8)
                when (row) {
                    is DayRow -> {
                        append(dayLabel(row.day), SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                        val parts = listOfNotNull(
                            row.commits.takeIf { it > 0 }?.let { "$it commit${if (it > 1) "s" else ""}" },
                            row.comments.takeIf { it > 0 }?.let { "$it comment${if (it > 1) "s" else ""}" },
                        )
                        append("   ${parts.joinToString(" · ")}", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
                    }
                    is ItemRow -> {
                        val item = row.item
                        icon = if (item.kind == ActivityKind.COMMIT) AllIcons.Vcs.CommitNode else AllIcons.General.Balloon
                        append("${hourLabel(item)}  ", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                        append("${item.repo}  ", SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD,
                            if (item.kind == ActivityKind.COMMIT) Palette.blue else Palette.purple))
                        append(item.text)
                        append("   ${item.reference}", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
                        border = JBUI.Borders.empty(3, 24, 3, 8)
                    }
                }
            }
        }
        val menu = DefaultActionGroup(
            action("Open in TFS", AllIcons.General.Web, { selectedItem() != null }) { open() },
            action("Copy Line", AllIcons.Actions.Copy, { selectedItem() != null }) { selectedItem()?.let { copy(activityText(listOf(it))) } },
            copyDay,
        )
        PopupHandler.installPopupMenu(list, menu, "AdoReview.Activity")
        object : DoubleClickListener() {
            override fun onDoubleClick(event: MouseEvent): Boolean = open()
        }.installOn(list)
        // A right-click outside the selection moves it first.
        list.addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                if (!SwingUtilities.isRightMouseButton(e)) return
                val index = list.locationToIndex(e.point)
                if (index >= 0 && !list.isSelectedIndex(index)) list.selectedIndex = index
            }
        })

        val bar = JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(3, 8)
            add(row(weeksBox, search), BorderLayout.WEST)
            add(toolbar(this@ActivityPanel, kindToggle(ActivityKind.COMMIT), kindToggle(ActivityKind.COMMENT),
                copyDay, action("Copy as CSV", AllIcons.FileTypes.Text, { shown.isNotEmpty() }) { copy(activityCsv(shown)) },
                action("Refresh", AllIcons.Actions.Refresh) { load() }), BorderLayout.EAST)
        }
        add(bar, BorderLayout.NORTH)
        val side = JPanel(BorderLayout()).apply {
            add(com.intellij.ui.components.JBLabel("Projects").apply {
                foreground = com.intellij.util.ui.UIUtil.getContextHelpForeground(); border = JBUI.Borders.empty(6, 8, 4, 8)
            }, BorderLayout.NORTH)
            add(JBScrollPane(projects).apply { border = JBUI.Borders.empty() }, BorderLayout.CENTER)
        }
        add(com.intellij.ui.OnePixelSplitter(false, "adoreview.activity.side", 0.22f).apply {
            firstComponent = side
            secondComponent = JBScrollPane(list).apply { border = JBUI.Borders.empty() }
        }, BorderLayout.CENTER)
        addHierarchyListener {
            if (it.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L && isShowing && !loaded) prepare()
        }
    }

    private fun kindToggle(kind: ActivityKind): AnAction = object : DumbAwareToggleAction(
        if (kind == ActivityKind.COMMIT) "Show Commits" else "Show Comments", null,
        if (kind == ActivityKind.COMMIT) AllIcons.Vcs.CommitNode else AllIcons.General.Balloon,
    ) {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
        override fun update(e: AnActionEvent) {
            super.update(e)
            val count = all.count { it.kind == kind }
            e.presentation.text = (if (kind == ActivityKind.COMMIT) "Show Commits" else "Show Comments") + " ($count)"
        }
        override fun isSelected(e: AnActionEvent) = kind in kinds
        override fun setSelected(e: AnActionEvent, state: Boolean) {
            if (state) kinds += kind else kinds -= kind
            filter()
        }
    }

    private fun selectedItem(): Activity? = (list.selectedValue as? ItemRow)?.item

    private fun selectedDay(): LocalDate? = when (val row = list.selectedValue) {
        is DayRow -> row.day
        is ItemRow -> row.item.day()
        else -> null
    }

    private fun open(): Boolean {
        val item = selectedItem() ?: return false
        BrowserUtil.browse(item.url)
        return true
    }

    /** Lists the server's projects once, ticks the saved ones (the open project by default), then loads. */
    private fun prepare() {
        loaded = true
        list.emptyText.text = "Loading..."
        background(project, "Listing projects", {
            val own = GitRemotes.detect(project).keys.map { it.project }.distinct()
            own to AdoApi.current().repositories().map { it.project }.distinct()
        }, failed = { list.emptyText.text = "Loading failed, see the notification"; loaded = false }) { (own, onServer) ->
            ownNames = own
            serverNames = (own + onServer).distinctBy { it.lowercase() }
            val saved = AdoSettings.get().state.activityProjects.map { it.lowercase() }
            fillProjects((saved.ifEmpty { own.map { it.lowercase() } }).toSet())
            prepared = true
            load()
        }
    }

    private var ownNames: List<String> = emptyList()
    private var serverNames: List<String> = emptyList()

    private fun pinned() = AdoSettings.get().state.pinnedProjects

    /** Pinned projects first, then the open project, then the others; [ticked] are lower-case names. */
    private fun fillProjects(ticked: Set<String>) {
        fun isPinned(n: String) = pinned().any { it.equals(n, true) }
        fun isOwn(n: String) = ownNames.any { it.equals(n, true) }
        val ordered = serverNames.sortedWith(compareBy({ if (isPinned(it)) 0 else if (isOwn(it)) 1 else 2 }, { it.lowercase() }))
        filling = true
        projects.clear()
        ordered.forEach { n ->
            val text = (if (isPinned(n)) "\u2605 " else "") + n + if (isOwn(n)) "  (open project)" else ""
            projects.addItem(n, text, n.lowercase() in ticked)
        }
        filling = false
    }

    private fun togglePin(name: String) {
        val state = AdoSettings.get().state
        if (!state.pinnedProjects.removeIf { it.equals(name, true) }) state.pinnedProjects.add(name)
        fillProjects(ticked().map { it.lowercase() }.toSet())
    }

    private fun ticked(): List<String> = (0 until projects.itemsCount).mapNotNull { i ->
        projects.getItemAt(i)?.takeIf { projects.isItemSelected(i) }
    }

    private fun saveSelection() {
        AdoSettings.get().state.activityProjects = ticked().toMutableList()
    }

    private fun load() {
        if (!prepared) return
        loaded = true
        val id = ++request
        val chosen = ticked()
        val since = Instant.now().minus(Duration.ofDays(7L * (weeksBox.selectedItem as Int)))
        all = emptyList()
        model.removeAll()
        if (chosen.isEmpty()) {
            list.emptyText.text = "Tick at least one project on the left"
            return
        }
        list.emptyText.text = "Loading..."
        com.intellij.openapi.diagnostic.Logger.getInstance("dev.adoreview.Activity").info("My activity: loading ${chosen.size} projects since $since")
        val setStatus = { text: String ->
            com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater {
                if (id == request && model.isEmpty) list.emptyText.text = "Loading: $text"
            }
        }
        background(project, "Loading my activity", {
            val identities = localIdentities()
            val api = AdoApi.current()
            val (workers, closer) = AdoApi.parallel(6)
            try {
                api.myActivity(identities, since, workers = workers, projects = chosen) { text ->
                    com.intellij.openapi.progress.ProgressManager.getInstance().progressIndicator?.text = text
                    setStatus(text)
                }
            } finally {
                closer.close()
            }
        }, failed = { if (id == request) list.emptyText.text = "Loading failed, see the notification" }) { result ->
            if (id != request) return@background
            all = result.items
            if (result.failures > 0) notify(project,
                "My activity: ${result.failures} repositor${if (result.failures > 1) "ies or pull requests" else "y or pull request"} could not be read, the list may be incomplete.",
                com.intellij.notification.NotificationType.WARNING)
            filter()
        }
    }

    /** The names and addresses my local Git configurations commit with. */
    private fun localIdentities(): List<String> = GitRemotes.detect(project).values.distinct().flatMap { repository ->
        listOf(GitConfigUtil.USER_EMAIL, GitConfigUtil.USER_NAME).mapNotNull {
            runCatching { GitConfigUtil.getValue(project, repository.root, it) }.getOrNull()?.takeIf(String::isNotBlank)
        }
    }

    private fun filter() {
        val words = search.text.trim().lowercase().split(' ').filter { it.isNotEmpty() }
        shown = all.filter {
            it.kind in kinds &&
                    words.all { w -> w in "${it.repo} ${it.reference} ${it.text}".lowercase() }
        }
        val rows = mutableListOf<ActivityRow>()
        for ((day, items) in shown.groupBy { it.day() }.toSortedMap(compareByDescending { it })) {
            rows += DayRow(day, items.count { it.kind == ActivityKind.COMMIT }, items.count { it.kind == ActivityKind.COMMENT })
            items.forEach { rows += ItemRow(it) }
        }
        model.replaceAll(rows)
        list.emptyText.text = if (all.isEmpty()) "No commit or comment of yours in this period, in the chosen repositories" else "Nothing matches the filters"
    }
}
