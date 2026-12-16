package dev.adoreview

import com.intellij.icons.AllIcons
import com.intellij.ide.BrowserUtil
import com.intellij.openapi.editor.colors.EditorFontType
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.ui.CollectionListModel
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JList
import javax.swing.JPanel

private const val LOG_LINES = 5000

/** Stages, jobs and tasks in run order, each with its depth. Server bookkeeping records are left out. */
fun timelineRows(records: List<TimelineRecord>): List<Pair<Int, TimelineRecord>> {
    val shown = setOf("Stage", "Job", "Task")
    val children = records.groupBy { it.parentId }
    val ids = records.map { it.id }.toSet()
    val rows = mutableListOf<Pair<Int, TimelineRecord>>()
    fun walk(record: TimelineRecord, depth: Int) {
        val visible = record.type in shown
        if (visible) rows += depth to record
        children[record.id].orEmpty().sortedBy { it.order }.forEach { walk(it, if (visible) depth + 1 else depth) }
    }
    records.filter { it.parentId !in ids }.sortedBy { it.order }.forEach { walk(it, 0) }
    return rows
}

/** Latest runs of the project: their steps, logs, tests and what waits for an approval. */
class PipelinesPanel(private val project: Project) : ProjectPanel(project) {
    private val builds = CollectionListModel<Build>()
    private val buildList = JBList(builds)
    private val releases = CollectionListModel<ReleaseApproval>()
    private val releaseList = JBList(releases)
    private val steps = CollectionListModel<Pair<Int, TimelineRecord>>()
    private val stepList = JBList(steps)
    private val log = area()
    private val tests = area()
    private val tabs = JBTabbedPane()
    private val title = JBLabel("Select a run").apply { border = JBUI.Borders.empty(4, 8) }
    private val approve = JButton("Approve...", AllIcons.Actions.Checked)
    private val reject = JButton("Reject...", AllIcons.Actions.Cancel)
    private val releaseBox = JPanel(BorderLayout())
    private var approvals: List<TimelineRecord> = emptyList()
    private var request = 0

    init {
        val actions = arrayOf(
            action("Run Again", AllIcons.Actions.Execute, ::hasBuild) { change("Run Again", "Queue a new run of %s?") { runAgain(it) } },
            action("Retry Failed Jobs", AllIcons.Actions.Restart, { buildList.selectedValue?.result in setOf("failed", "partiallySucceeded") }) {
                change("Retry Failed Jobs", "Retry what failed in %s?") { retryFailed(it) }
            },
            action("Cancel Run", AllIcons.Actions.Suspend, { buildList.selectedValue?.status in setOf("inProgress", "notStarted") }) {
                change("Cancel Run", "Cancel %s?") { cancelRun(it) }
            },
            action("Open in TFS", AllIcons.General.Web, ::hasBuild) {
                buildList.selectedValue?.let { BrowserUtil.browse(WebLinks.current().build(RepoRef(selectedProject, ""), it.id)) }
            },
        )
        buildList.cellRenderer = object : ColoredListCellRenderer<Build>() {
            override fun customizeCellRenderer(l: JList<out Build>, b: Build, index: Int, selected: Boolean, hasFocus: Boolean) {
                icon = stateIcon(b.state)
                append(b.pipeline, SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                append("  ${b.number}")
                append("   ${b.branch.removePrefix("refs/heads/").removePrefix("refs/")} · ${b.requestedFor} · ${ago(b.time)}",
                    SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
                border = JBUI.Borders.empty(3, 6)
            }
        }
        stepList.cellRenderer = object : ColoredListCellRenderer<Pair<Int, TimelineRecord>>() {
            override fun customizeCellRenderer(
                l: JList<out Pair<Int, TimelineRecord>>, row: Pair<Int, TimelineRecord>, index: Int, selected: Boolean, hasFocus: Boolean,
            ) {
                val (depth, record) = row
                icon = stateIcon(record.status)
                append(record.name, if (depth == 0) SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES else SimpleTextAttributes.REGULAR_ATTRIBUTES)
                border = JBUI.Borders.emptyLeft(8 + 16 * depth)
            }
        }
        releaseList.cellRenderer = object : ColoredListCellRenderer<ReleaseApproval>() {
            override fun customizeCellRenderer(l: JList<out ReleaseApproval>, a: ReleaseApproval, index: Int, selected: Boolean, hasFocus: Boolean) {
                icon = AllIcons.General.Warning
                append("${a.release}  →  ${a.stage}")
                append("   waiting for ${a.approver}", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
                border = JBUI.Borders.empty(2, 6)
            }
        }
        buildList.addListSelectionListener { if (!it.valueIsAdjusting) buildList.selectedValue?.let(::showBuild) }
        stepList.addListSelectionListener { if (!it.valueIsAdjusting) stepList.selectedValue?.let { row -> showLog(row.second) } }
        approve.addActionListener { answer(true) }
        reject.addActionListener { answer(false) }
        approve.isVisible = false
        reject.isVisible = false
        stepList.emptyText.text = "No step"
        buildList.emptyText.text = "Loading..."

        releaseBox.add(JBLabel("RELEASES WAITING FOR APPROVAL").apply {
            font = JBUI.Fonts.smallFont().asBold()
            foreground = Palette.amber
            border = JBUI.Borders.empty(4, 8)
        }, BorderLayout.NORTH)
        releaseBox.add(releaseList, BorderLayout.CENTER)
        releaseBox.add(row(
            JButton("Approve...").apply { addActionListener { answerRelease(true) } },
            JButton("Reject...").apply { addActionListener { answerRelease(false) } },
        ), BorderLayout.SOUTH)
        releaseBox.isVisible = false

        tabs.addTab("Log", JBScrollPane(log))
        tabs.addTab("Tests", JBScrollPane(tests))

        val left = JPanel(BorderLayout()).apply {
            add(releaseBox, BorderLayout.NORTH)
            add(JBScrollPane(buildList).apply { border = JBUI.Borders.empty() }, BorderLayout.CENTER)
        }
        val head = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.X_AXIS)
            add(title)
            add(approve)
            add(reject)
        }
        val right = JPanel(BorderLayout()).apply {
            add(head, BorderLayout.NORTH)
            add(OnePixelSplitter(false, "adoreview.pipeline.steps", 0.35f).apply {
                firstComponent = JBScrollPane(stepList).apply { border = JBUI.Borders.empty() }
                secondComponent = tabs
            }, BorderLayout.CENTER)
        }
        add(top(*actions), BorderLayout.NORTH)
        add(OnePixelSplitter(false, "adoreview.pipeline.runs", 0.35f).apply {
            firstComponent = left
            secondComponent = right
        }, BorderLayout.CENTER)
    }

    private fun area() = JBTextArea().apply {
        isEditable = false
        font = EditorColorsManager.getInstance().globalScheme.getFont(EditorFontType.PLAIN)
        border = JBUI.Borders.empty(6, 8)
    }

    private fun stateIcon(state: String) = when (state) {
        "succeeded" -> AllIcons.General.InspectionsOK
        "failed" -> AllIcons.General.Error
        "partiallySucceeded", "succeededWithIssues" -> AllIcons.General.Warning
        "inProgress" -> AllIcons.Actions.Execute
        "canceled", "cancelling", "skipped", "abandoned" -> AllIcons.Actions.Cancel
        else -> AllIcons.Vcs.History
    }

    private fun hasBuild() = buildList.selectedValue != null

    override fun problem(message: String) {
        buildList.emptyText.text = message
    }

    override fun load(name: String) {
        val keep = buildList.selectedValue?.id
        buildList.emptyText.text = "Loading..."
        background(project, "Loading pipeline runs", {
            val api = AdoApi.current()
            // Classic releases are not enabled everywhere: their absence is not an error.
            api.recentBuilds(name) to runCatching { api.releaseApprovals(name) }.getOrDefault(emptyList())
        }, failed = { buildList.emptyText.text = "Loading failed, see the notification" }) { (runs, waiting) ->
            if (name != selectedProject) return@background
            builds.replaceAll(runs)
            buildList.emptyText.text = "No pipeline run"
            releases.replaceAll(waiting)
            releaseBox.isVisible = waiting.isNotEmpty()
            val index = runs.indexOfFirst { it.id == keep }
            if (index >= 0) buildList.selectedIndex = index else clearDetail()
        }
    }

    private fun clearDetail() {
        request++
        title.text = "Select a run"
        steps.removeAll()
        log.text = ""
        tests.text = ""
        approvals = emptyList()
        approve.isVisible = false
        reject.isVisible = false
    }

    private fun showBuild(build: Build) {
        clearDetail()
        val mine = request
        val name = selectedProject
        title.text = "${build.pipeline} ${build.number}: ${build.state}"
        tabs.setTitleAt(1, "Tests")
        background(project, "Loading run ${build.number}", {
            val api = AdoApi.current()
            api.timeline(name, build.id) to runCatching { api.testSummary(name, build.id) }
        }) { (records, summary) ->
            if (mine != request) return@background
            val rows = timelineRows(records)
            steps.replaceAll(rows)
            approvals = pendingApprovals(records)
            approve.isVisible = approvals.isNotEmpty()
            reject.isVisible = approvals.isNotEmpty()
            if (approvals.isNotEmpty()) title.text = "${build.pipeline} ${build.number}: waiting for approval"
            summary.onSuccess { found ->
                tabs.setTitleAt(1, if (found.total == 0) "Tests" else "Tests  ${found.passed}/${found.total}")
                tests.text = when {
                    found.total == 0 -> "No test result for this run."
                    found.failed.isEmpty() -> "${found.passed} of ${found.total} tests passed."
                    else -> found.failed.joinToString("\n\n") { "✗ ${it.name}\n${it.error}" }
                }
            }.onFailure { tests.text = "Tests not available: ${it.message}" }
            tests.caretPosition = 0
            // Go straight to what failed.
            val failed = rows.indexOfFirst { it.second.type == "Task" && it.second.result == "failed" }
            if (failed >= 0) {
                stepList.selectedIndex = failed
                stepList.ensureIndexIsVisible(failed)
            }
        }
    }

    private fun showLog(record: TimelineRecord) {
        val build = buildList.selectedValue ?: return
        val name = selectedProject
        val mine = request
        tabs.selectedIndex = 0
        if (record.logId == 0) {
            log.text = "No log for this step yet."
            return
        }
        log.text = "Loading..."
        background(project, "Loading log", { AdoApi.current().buildLog(name, build.id, record.logId) },
            failed = { log.text = "Loading failed, see the notification" }) { text ->
            if (mine != request || stepList.selectedValue?.second?.id != record.id) return@background
            val lines = text.split('\n')
            log.text = if (lines.size <= LOG_LINES) text
            else "... ${lines.size - LOG_LINES} earlier lines: open in TFS\n" + lines.takeLast(LOG_LINES).joinToString("\n")
            log.caretPosition = log.document.length
        }
    }

    private fun change(title: String, question: String, write: AdoApi.(Build) -> Unit) {
        val build = buildList.selectedValue ?: return
        val name = "${build.pipeline} ${build.number}"
        if (Messages.showYesNoDialog(project, question.format(name), title, null) != Messages.YES) return
        val target = build.copy(project = build.project.ifEmpty { selectedProject })
        background(project, title, { AdoApi.current().write(target) }) {
            notify(project, "$title: done for $name.")
            refresh()
        }
    }

    /** The comment window is also the confirmation: cancelling it sends nothing. */
    private fun comment(approve: Boolean, what: String): String? = Messages.showInputDialog(
        project, "Comment (optional):", "${if (approve) "Approve" else "Reject"} $what?", null, "", null,
    )

    private fun answer(approve: Boolean) {
        val build = buildList.selectedValue ?: return
        val name = selectedProject
        val waiting = approvals.toList()
        if (waiting.isEmpty()) return
        val text = comment(approve, "${build.pipeline} ${build.number}") ?: return
        background(project, "Answering approval", {
            val api = AdoApi.current()
            waiting.forEach { api.answerApproval(name, it.id, approve, text) }
        }) {
            notify(project, if (approve) "Deployment approved." else "Deployment rejected.")
            refresh()
        }
    }

    private fun answerRelease(approve: Boolean) {
        val waiting = releaseList.selectedValue ?: run {
            notify(project, "Select a release first.")
            return
        }
        val name = selectedProject
        val text = comment(approve, "${waiting.release} → ${waiting.stage}") ?: return
        background(project, "Answering approval", { AdoApi.current().answerReleaseApproval(name, waiting.id, approve, text) }) {
            notify(project, if (approve) "Release approved." else "Release rejected.")
            refresh()
        }
    }
}
