package dev.adoreview

import com.intellij.icons.AllIcons
import com.intellij.ide.BrowserUtil
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.*
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBPanelWithEmptyText
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.*
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.*

private const val PIPELINES = 3

/** The right side of the tool window: one pull request. */
class PrDetail(private val project: Project, private val refreshInbox: () -> Unit) : JPanel(CardLayout()) {
    private val empty = JBPanelWithEmptyText().withEmptyText("Select a pull request")
    private var pr: PullRequest? = null
    private var review: Review? = null
    private var stopListening: (() -> Unit)? = null
    private var requested = 0
    private val reviews = mutableMapOf<Pair<RepoRef, Int>, Review>()
    private var sinceMyReview = false

    private val title = JBLabel().apply { font = JBUI.Fonts.label(15f).asBold(); minimumSize = Dimension(0, 0) }
    private val meta = JPanel().apply { layout = BoxLayout(this, BoxLayout.X_AXIS); isOpaque = false }
    private val people = Reviewers()
    private val vote = JButton("Vote", AllIcons.General.ArrowDown)
    private val checkout = JButton("Checkout", AllIcons.Actions.CheckOut)
    private val finish = JButton("Complete", AllIcons.General.ArrowDown)
    private val addPeople = ActionLink("Reviewers") {}
    private var blockers: List<String> = emptyList()
    private val approvalChip = Chip()
    private val readyChip = Chip()
    private val status = JPanel().apply { layout = BoxLayout(this, BoxLayout.X_AXIS); isOpaque = false }
    private var myVote = 0
    private val builds = Column()

    private val draftLabel = JBLabel()
    private val draftBar = JPanel(BorderLayout()).apply {
        background = Palette.tint(Palette.amber)
        isOpaque = true
        border = JBUI.Borders.empty(3, 10)
        add(draftLabel, BorderLayout.WEST)
        add(row(
            ActionLink("Publish all") { review?.publish() },
            ActionLink("Discard") { review?.let { r -> r.drafts.toList().forEach(r::removeDraft) } },
            gap = 14,
        ), BorderLayout.EAST)
        isVisible = false
    }

    private val fileModel = CollectionListModel<Change>()
    private val fileList = JBList(fileModel)
    private val progress = JBLabel().apply { foreground = UIUtil.getContextHelpForeground() }
    private val sinceBox = JBCheckBox("Only changes since my review")
    private val threadModel = CollectionListModel<CommentThread>()
    private val threadList = JBList(threadModel)
    private val openOnly = JBCheckBox("Open only")
    private val overview = Overview()
    private val tabs = JBTabbedPane()

    init {
        add(empty, "empty")
        add(content(), "content")
        setUpFiles()
        setUpThreads()
        vote.addActionListener {
            popup(vote, 0, vote.height, *listOf(10, 5, -5, -10, 0).map { v ->
                action(if (v == 0) "Reset vote" else voteLabel(v), AllIcons.Actions.Checked.takeIf { v != 0 && v == myVote }) { castVote(v) }
            }.toTypedArray())
        }
        checkout.addActionListener { pr?.let { checkoutBranch(project, it.repo, it.sourceBranch) } }
        finish.addActionListener {
            val r = review ?: return@addActionListener
            popup(finish, 0, finish.height, *finishActions(project, r, blockers) { closed ->
                if (closed) close()
                refreshInbox()
            })
        }
        addPeople.addActionListener {
            val p = review?.pr ?: return@addActionListener
            popup(addPeople, 0, addPeople.height, *reviewerActions(project, p) { refreshInbox() })
        }
        sinceBox.addActionListener { sinceMyReview = sinceBox.isSelected; reload() }
        openOnly.addActionListener { review?.let(::showThreads) }
    }

    private fun content(): JComponent {
        val more = toolbar(this,
            action("Comment on the Pull Request", AllIcons.General.Balloon) { commentGeneral() },
            action("Mark as Reviewed", AllIcons.Actions.SetDefault) { markReviewed() },
            action("Copy Pull Request Link", AllIcons.Actions.Copy) {
                pr?.let { copy(WebLinks.current().pullRequest(it.repo, it.id)) }
            },
        )
        val head = JPanel(BorderLayout(JBUI.scale(8), JBUI.scale(4))).apply {
            border = JBUI.Borders.empty(6, 10, 4, 10)
            add(title, BorderLayout.NORTH)
            add(JPanel(BorderLayout(0, JBUI.scale(4))).apply {
                add(meta, BorderLayout.NORTH)
                add(status, BorderLayout.SOUTH)
            }, BorderLayout.CENTER)
            add(JPanel(BorderLayout()).apply {
                add(row(vote, finish, checkout, more, gap = 4), BorderLayout.WEST)
                add(row(people, addPeople), BorderLayout.EAST)
            }, BorderLayout.SOUTH)
        }
        return JPanel(BorderLayout()).apply {
            add(JPanel(BorderLayout()).apply {
                add(head, BorderLayout.CENTER)
                add(draftBar, BorderLayout.SOUTH)
            }, BorderLayout.NORTH)
            add(tabs.apply {
                addTab("Files", JPanel(BorderLayout()).apply {
                    add(JPanel(BorderLayout()).apply {
                        border = JBUI.Borders.empty(2, 10)
                        add(progress, BorderLayout.WEST)
                        add(sinceBox, BorderLayout.EAST)
                    }, BorderLayout.NORTH)
                    add(JBScrollPane(fileList).apply { border = JBUI.Borders.empty() }, BorderLayout.CENTER)
                })
                addTab("Discussions", JPanel(BorderLayout()).apply {
                    add(JPanel(BorderLayout()).apply {
                        border = JBUI.Borders.empty(2, 10)
                        add(openOnly, BorderLayout.EAST)
                    }, BorderLayout.NORTH)
                    add(JBScrollPane(threadList).apply { border = JBUI.Borders.empty() }, BorderLayout.CENTER)
                })
                addTab("Overview", JBScrollPane(overview).apply {
                    border = JBUI.Borders.empty()
                    horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
                })
                addTab("Pipelines", JBScrollPane(builds).apply { border = JBUI.Borders.empty() })
            }, BorderLayout.CENTER)
        }
    }

    fun show(selected: PullRequest) {
        if (pr?.repo != selected.repo || pr?.id != selected.id) {
            sinceMyReview = false
            tabs.selectedIndex = 0
        }
        pr = selected
        reload()
    }

    /** The inbox has a newer version of the shown pull request: reload only if something moved. */
    fun update(latest: PullRequest) {
        val current = pr ?: return
        if (current == latest || current.repo != latest.repo || current.id != latest.id) return
        pr = latest
        reload()
    }

    private fun close() {
        requested++
        stopListening?.invoke()
        review = null
        pr = null
        (layout as CardLayout).show(this, "empty")
    }

    fun reload() {
        val selected = pr ?: return
        val request = ++requested
        (layout as CardLayout).show(this, "content")
        header(selected)
        if (review?.pr?.let { it.repo == selected.repo && it.id == selected.id } != true) {
            stopListening?.invoke()
            review = null
            fileModel.removeAll()
            threadModel.removeAll()
            overview.clear()
            builds.clear()
            tabs.setTitleAt(PIPELINES, "Pipelines")
            readyChip.isVisible = false
            draftBar.isVisible = false
            progress.text = "Loading..."
            sinceBox.isVisible = false
        }
        background(project, "Loading pull request ${selected.id}", { Review.load(project, selected, sinceMyReview) },
            failed = { if (request == requested) progress.text = "Loading failed, see the notification" }) { loaded ->
            if (request != requested) return@background // another pull request was selected meanwhile
            stopListening?.invoke()
            val key = loaded.pr.repo to loaded.pr.id
            val known = reviews[key]
            // One object per pull request, as long as it shows the same code.
            val current = if (known != null && known.sameContent(loaded)) known.also { it.absorb(loaded) } else loaded
            reviews[key] = current
            review = current
            stopListening = current.onChange { showReview(current) }
            refreshTabs(project, current)
            sinceBox.isVisible = current.reviewedBefore != null
            sinceBox.isSelected = current.since != null
            val keep = fileList.selectedValue?.path
            fileModel.replaceAll(current.changes.sortedBy { it.path })
            fileModel.items.indexOfFirst { it.path == keep }.takeIf { it >= 0 }?.let { fileList.selectedIndex = it }
            showReview(current)
            overview.load(current)
        }
    }

    private fun header(p: PullRequest) {
        title.text = p.title
        title.toolTipText = p.title
        meta.removeAll()
        val links = WebLinks.current()
        val parts = mutableListOf<Component>(
            JBLabel("#${p.id} by ${p.author} · ${ago(p.created)}").apply { foreground = UIUtil.getContextHelpForeground() },
            Chip(p.sourceBranch, Palette.blue) { BrowserUtil.browse(links.branch(p.repo, p.sourceBranch)) }
                .apply { toolTipText = "Open the branch in TFS" },
            JBLabel("→"),
            Chip(p.targetBranch, Palette.purple) { BrowserUtil.browse(links.branch(p.repo, p.targetBranch)) }
                .apply { toolTipText = "Open the branch in TFS" },
        )
        meta.add(row(*parts.toTypedArray()))
        meta.revalidate()
        meta.repaint()
        val states = mutableListOf<Component>(approvalChip, readyChip)
        if (p.status != "active") states += Chip(p.status.replaceFirstChar(Char::uppercase), Palette.grey)
        if (p.isDraft) states += Chip("Draft", Palette.grey)
        if (p.hasConflicts) states += Chip("Merge conflicts", Palette.red)
        if (p.autoCompleteBy.isNotEmpty()) states += Chip("Auto-complete", Palette.green)
        status.removeAll()
        status.add(row(*states.toTypedArray()))
        status.revalidate()
        status.repaint()
        people.show(p.reviewers)
        showActions(p)
        showApproval(p.reviewers, p.reviewers.firstOrNull { it.id == Inbox.get(project).me.id }?.vote ?: 0)
    }

    /** Where the approval stands, apart from the vote button. */
    private fun showApproval(reviewers: List<Reviewer>, mine: Int) {
        myVote = mine
        val me = Inbox.get(project).me.id
        val votes = reviewers.filter { it.id != me }.map { it.vote to it.name } + (mine to "You")
        val approved = votes.count { it.first > 0 }
        val overall = when {
            votes.any { it.first == -10 } -> -10
            votes.any { it.first == -5 } -> -5
            approved > 0 -> 10
            else -> 0
        }
        val label = when (overall) {
            0 -> "No approval yet"
            10 -> "Approved by $approved"
            else -> voteLabel(overall)
        }
        approvalChip.text = label + when {
            mine == 0 -> ""
            mine == overall -> " (you)"
            else -> " \u00b7 you: ${voteLabel(mine).lowercase()}"
        }
        approvalChip.color = Palette.vote(overall)
        approvalChip.toolTipText = votes.filter { it.first != 0 }
            .joinToString("<br>", "<html>", "</html>") { StringUtil.escapeXmlEntities("${it.second}: ${voteLabel(it.first)}") }
            .takeIf { votes.any { it.first != 0 } }
        approvalChip.parent?.revalidate()
        approvalChip.repaint()
    }

    /** A closed pull request has nothing left to vote on or complete. */
    private fun showActions(p: PullRequest) {
        val active = p.status == "active"
        vote.isVisible = active
        finish.isVisible = active
        addPeople.isVisible = active
    }

    private fun showReadiness(p: PullRequest, known: Boolean) {
        readyChip.isVisible = known && p.status == "active"
        readyChip.text = if (blockers.isEmpty()) "\u2713 Ready to merge" else "Not ready \u00b7 ${blockers.size}"
        readyChip.color = if (blockers.isEmpty()) Palette.green else Palette.amber
        readyChip.toolTipText = if (blockers.isEmpty()) "Every required TFS condition is met"
        else blockers.joinToString("<br>", "<html>", "</html>") { StringUtil.escapeXmlEntities(it) }
        readyChip.parent?.revalidate()
        readyChip.repaint()
    }

    private fun showReview(r: Review) {
        fileList.repaint()
        val viewed = r.changes.count(r::isViewed)
        progress.text = "$viewed of ${r.changes.size} files viewed" + if (r.since != null) " (since your review)" else ""
        showThreads(r)
        draftBar.isVisible = r.drafts.isNotEmpty()
        draftLabel.text = "${r.drafts.size} comment(s) waiting to be published"
        revalidate()
        repaint()
    }

    private fun showThreads(r: Review) {
        val shown = r.threads.filter { !openOnly.isSelected || !it.isResolved }
            .sortedWith(compareBy<CommentThread> { it.isResolved }.thenBy { it.filePath ?: "" }.thenBy { it.anchor?.startLine })
        threadModel.replaceAll(shown)
        tabs.setTitleAt(0, "Files  ${r.changes.size}")
        val open = r.threads.count { !it.isResolved }
        tabs.setTitleAt(1, if (r.threads.isEmpty()) "Discussions" else "Discussions  $open/${r.threads.size}")
    }

    private fun setUpFiles() {
        fileList.cellRenderer = object : ColoredListCellRenderer<Change>() {
            override fun customizeCellRenderer(list: JList<out Change>, value: Change, index: Int, selected: Boolean, hasFocus: Boolean) {
                val r = review ?: return
                val viewed = r.isViewed(value)
                val name = value.path.substringAfterLast('/')
                icon = if (viewed) AllIcons.Actions.Checked else FileTypeManager.getInstance().getFileTypeByFileName(name).icon
                val (letter, color) = changeMark(value.type)
                append("$letter  ", SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, color))
                append(name, if (viewed) SimpleTextAttributes.GRAYED_ATTRIBUTES else SimpleTextAttributes.REGULAR_ATTRIBUTES)
                val open = r.threadsOf(value).count { !it.isResolved }
                if (open > 0) append("  $open open", SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, Palette.amber))
                val drafts = r.draftsOf(value).size
                if (drafts > 0) append("  $drafts draft", SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, Palette.blue))
                append("   ${value.path.substringBeforeLast('/')}", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
            }
        }
        fileList.emptyText.text = "No file"
        fun selected() = fileList.selectedValue
        fun open() {
            val r = review ?: return
            openDiff(project, r, selected() ?: return)
        }
        fun toggle() {
            val r = review ?: return
            val change = selected() ?: return
            r.setViewed(change, !r.isViewed(change))
            if (r.isViewed(change)) closeIfAllViewed(project, r)
        }
        onActivate(fileList, ::open)
        fileList.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) { if (e.keyCode == KeyEvent.VK_SPACE) toggle() }
        })
        fileList.addMouseListener(object : MouseAdapter() {
            // A click on the icon marks the file as viewed.
            override fun mouseClicked(e: MouseEvent) {
                val index = fileList.locationToIndex(e.point)
                // A double-click opens the file: its second click takes the mark of the first one back.
                if (index >= 0 && e.clickCount <= 2 && e.x < JBUI.scale(26)) toggle()
            }
        })
        PopupHandler.installPopupMenu(fileList, DefaultActionGroup(
            action("Show Diff", AllIcons.Actions.Diff) { open() },
            action("Mark as Viewed or Not (Space)", AllIcons.Actions.Checked) { toggle() },
            action("Open Local File", AllIcons.Actions.EditSource) {
                val p = pr ?: return@action
                selected()?.let { openLocal(project, p.repo, it.path, 1) }
            },
            action("Comment on File", AllIcons.General.Balloon) { commentFile() },
            *webActions {
                val p = pr ?: return@webActions null
                selected()?.let { WebLinks.current().pullRequestFile(p.repo, p.id, it.path) }
            },
        ), "AdoReview.Files")
    }

    private fun setUpThreads() {
        threadList.cellRenderer = object : ColoredListCellRenderer<CommentThread>() {
            override fun customizeCellRenderer(list: JList<out CommentThread>, t: CommentThread, index: Int, selected: Boolean, hasFocus: Boolean) {
                icon = if (t.isResolved) AllIcons.General.InspectionsOK else AllIcons.General.Balloon
                val first = t.comments.first()
                val where = t.filePath?.let { it.substringAfterLast('/') + (t.anchor?.let { a -> ":${a.startLine}" } ?: "") } ?: "General"
                append("$where  ", SimpleTextAttributes.GRAY_ATTRIBUTES)
                append("${first.author}: ", SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                append(showMentions(first.content, review?.people().orEmpty()).lineSequence().first().take(140))
                val replies = t.comments.size - 1
                if (replies > 0) append("   $replies repl${if (replies > 1) "ies" else "y"}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                if (t.isResolved) append("   ${statusLabel(t.status)}", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
            }
        }
        threadList.emptyText.text = "No discussion"
        fun open() {
            val r = review ?: return
            val thread = threadList.selectedValue ?: return
            val change = r.changes.firstOrNull { thread.filePath == it.path || thread.filePath == it.originalPath }
            if (change != null) openDiff(project, r, change, thread.id) else ThreadDialog(project, r, thread).show()
        }
        onActivate(threadList, ::open)
        PopupHandler.installPopupMenu(threadList, DefaultActionGroup(
            action("Open Discussion", AllIcons.General.Balloon) { open() },
            action("Resolve or Reactivate", AllIcons.General.InspectionsOK) {
                val r = review ?: return@action
                threadList.selectedValue?.let { t ->
                    r.update("Updating discussion") { setStatus(r.pr, t, if (t.isResolved) "active" else "fixed") }
                }
            },
            *webActions {
                val p = pr ?: return@webActions null
                threadList.selectedValue?.let { WebLinks.current().discussion(p.repo, p.id, it.id) }
            },
        ), "AdoReview.Threads")
    }

    private fun castVote(value: Int) {
        val r = review ?: return
        background(project, "Voting", { AdoApi.current().vote(r.pr, value) }) {
            if (value != 0) r.markReviewed()
            if (pr?.repo == r.pr.repo && pr?.id == r.pr.id) showApproval(r.pr.reviewers, value)
            notify(project, if (value == 0) "Vote removed on !${r.pr.id}" else "Vote saved on !${r.pr.id}: ${voteLabel(value)}")
            refreshInbox()
        }
    }

    private fun markReviewed() {
        val r = review ?: return
        r.markReviewed()
        notify(project, "!${r.pr.id} marked as reviewed: you will be told when new changes arrive.")
        refreshInbox()
    }

    private fun commentGeneral() {
        val r = review ?: return
        val text = askText(project, "Comment on the pull request") ?: return
        r.update("Posting comment") { createThread(r.pr, storeMentions(text, r.people())) }
    }

    private fun commentFile() {
        val r = review ?: return
        val change = fileList.selectedValue ?: return
        val text = askText(project, "Comment on ${change.path}") ?: return
        r.update("Posting comment") { createThread(r.pr, storeMentions(text, r.people()), r.iteration, change) }
    }

    private fun onActivate(list: JList<*>, run: () -> Unit) {
        object : DoubleClickListener() {
            override fun onDoubleClick(event: MouseEvent): Boolean { run(); return true }
        }.installOn(list)
        list.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) { if (e.keyCode == KeyEvent.VK_ENTER) run() }
        })
    }

    /** Description and linked work items; the builds go to their own tab. */
    private inner class Overview : Column() {
        fun load(r: Review) {
            clear()
            val description = r.pr.description.ifBlank { "No description." }
            markdownViews(showMentions(description, r.people())).forEach {
                it.alignmentX = LEFT_ALIGNMENT
                add(it)
            }
            blockers = readiness(r.pr, emptyList()).filter { it.ok != true && it.blocking }.map { it.label }
            val merge = section("Merge readiness")
            builds.clear()
            val buildList = builds.section("Pipelines")
            val items = section("Work items")
            val links = WebLinks.current()
            background(project, "Loading pipelines and work items", {
                val api = AdoApi.current()
                val found = runCatching {
                    (api.builds(r.pr.repo, r.pr.repoId, "refs/pull/${r.pr.id}/merge", 10) +
                            api.builds(r.pr.repo, r.pr.repoId, r.pr.source, 10)).distinctBy { it.id }
                }
                Triple(found, runCatching { api.workItems(r.pr) }, runCatching { api.policyChecks(r.pr) })
            }) { (found, work, policies) ->
                if (review !== r) return@background
                val checks = readiness(r.pr, policies.getOrDefault(emptyList()))
                blockers = checks.filter { it.ok != true && it.blocking }.map { it.label }
                fill(merge, Result.success(checks), "") { check ->
                    val (word, color) = when (check.ok) {
                        true -> "OK" to Palette.green
                        false -> "Blocked" to Palette.red
                        null -> "Pending" to Palette.amber
                    }
                    row(Chip(word, if (check.blocking || check.ok == true) color else Palette.grey),
                        JBLabel(check.label + if (check.blocking) "" else " (optional)")).apply {
                        alignmentX = LEFT_ALIGNMENT
                        border = JBUI.Borders.empty(2, 0)
                    }
                }
                showReadiness(r.pr, policies.isSuccess)
                policies.onFailure { merge.add(JBLabel("Policies not available: ${it.message}").apply { foreground = Palette.red }) }
                merge.revalidate()
                tabs.setTitleAt(PIPELINES, found.getOrNull()?.takeIf { it.isNotEmpty() }?.let { "Pipelines  ${it.size}" } ?: "Pipelines")
                builds.fill(buildList, found, "No pipeline ran for this pull request") { build ->
                    builds.line(Chip(build.state, buildColor(build.state)), "${build.pipeline}  ${build.number} · ${ago(build.time)}") {
                        links.build(r.pr.repo, build.id)
                    }
                }
                fill(items, work, "No linked work item") { item ->
                    line(Chip(item.type, Palette.purple), "${item.id}  ${item.title} · ${item.state}") {
                        links.workItem(r.pr.repo, item.id)
                    }
                }
            }
        }
    }

    /** A scrollable column of titled lists. */
    private open class Column : JPanel(), Scrollable {
        init {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            border = JBUI.Borders.empty(8, 10)
        }

        fun clear() {
            removeAll()
            revalidate()
            repaint()
        }

        fun section(name: String): JPanel {
            add(Box.createVerticalStrut(JBUI.scale(10)))
            add(JBLabel(name.uppercase()).apply {
                font = JBUI.Fonts.smallFont().asBold()
                foreground = Palette.grey
                alignmentX = LEFT_ALIGNMENT
            })
            return JPanel().apply {
                layout = BoxLayout(this, BoxLayout.Y_AXIS)
                alignmentX = LEFT_ALIGNMENT
                add(JBLabel("Loading..."))
                this@Column.add(this)
            }
        }

        fun <T> fill(panel: JPanel, result: Result<List<T>>, none: String, line: (T) -> JComponent) {
            panel.removeAll()
            result.onSuccess { list ->
                if (list.isEmpty()) panel.add(JBLabel(none).apply { foreground = UIUtil.getContextHelpForeground() })
                list.forEach { panel.add(line(it)) }
            }.onFailure { panel.add(JBLabel("Not available: ${it.message}").apply { foreground = Palette.red }) }
            panel.revalidate()
            panel.repaint()
        }

        fun line(chip: Chip, text: String, url: () -> String) =
            row(chip, ActionLink(text) { BrowserUtil.browse(url()) }).apply {
                alignmentX = LEFT_ALIGNMENT
                border = JBUI.Borders.empty(2, 0)
            }

        override fun getPreferredScrollableViewportSize(): Dimension = preferredSize
        override fun getScrollableUnitIncrement(visible: Rectangle, orientation: Int, direction: Int) = JBUI.scale(20)
        override fun getScrollableBlockIncrement(visible: Rectangle, orientation: Int, direction: Int) = visible.height
        override fun getScrollableTracksViewportWidth() = true
        override fun getScrollableTracksViewportHeight() = false
    }

    /** Reviewer pictures with their vote. */
    private class Reviewers : JComponent() {
        private var reviewers = emptyList<Reviewer>()

        init { ToolTipManager.sharedInstance().registerComponent(this) }

        fun show(list: List<Reviewer>) {
            reviewers = list
            revalidate()
            repaint()
        }

        private val size get() = JBUI.scale(24)
        private val step get() = size + JBUI.scale(4)

        override fun getPreferredSize() = Dimension(reviewers.size * step, size + JBUI.scale(2))

        override fun getToolTipText(e: MouseEvent) = reviewers.getOrNull(e.x / step)
            ?.let { "${it.name}: ${voteLabel(it.vote)}" + if (it.required) " (required)" else "" }

        override fun paintComponent(graphics: Graphics) {
            val g = graphics.smooth()
            reviewers.forEachIndexed { i, r -> paintAvatar(g, r.name, i * step, 0, size, r.vote) }
            g.dispose()
        }
    }
}

fun changeMark(type: String): Pair<String, Color> = type.lowercase().let {
    when {
        "delete" in it -> "D" to Palette.red
        it.startsWith("add") -> "A" to Palette.green
        "rename" in it -> "R" to Palette.purple
        else -> "M" to Palette.blue
    }
}

fun statusLabel(status: String) = when (status) {
    "active" -> "Active"
    "fixed" -> "Resolved"
    "wontFix" -> "Won't fix"
    "closed" -> "Closed"
    "byDesign" -> "By design"
    "pending" -> "Pending"
    else -> status
}

fun buildColor(state: String): Color = when (state) {
    "succeeded" -> Palette.green
    "failed" -> Palette.red
    "partiallySucceeded" -> Palette.amber
    "inProgress" -> Palette.blue
    else -> Palette.grey
}
