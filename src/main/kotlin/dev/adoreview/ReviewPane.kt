package dev.adoreview

import com.intellij.icons.AllIcons
import com.intellij.ide.BrowserUtil
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.components.ActionLink
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.CommonShortcuts
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.LogicalPosition
import com.intellij.openapi.editor.colors.EditorColors
import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.editor.markup.GutterIconRenderer
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.WrapLayout
import java.awt.*
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.*
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.text.Document
import javax.swing.text.JTextComponent
import javax.swing.text.PlainDocument

private const val SHOWN_KEY = "adoreview.comments.shown"
private val OPEN_COLOR = JBColor(Color(0xE0A100), Color(0xF2C14E))
private val DONE_COLOR = JBColor.GRAY

/**
 * The comments column of one file diff, and the marks of the commented lines in its two editors.
 * Cards sit next to their lines and follow the scrolling of the code.
 */
class ReviewPane(private val project: Project, private val review: Review, private val change: Change) : Disposable {

    private class Card(val anchor: Anchor?, val thread: CommentThread?, val panel: JPanel, val draft: Draft? = null)

    private val canvas = JPanel(null)
    private var editors: List<Editor> = emptyList()
    private var cards: List<Card> = emptyList()
    private val marks = mutableListOf<Pair<Editor, RangeHighlighter>>()
    private var selected: Int? = null
    private var draft: Anchor? = null
    private var sending = false
    private var draftText: Document = newDocument()
    private var draftField: JBTextArea? = null
    private val replies = mutableMapOf<Int, Document>()
    private var editing: Int? = null
    private var editText: Document = newDocument()
    private var scrollTo: Int? = null

    val component = JPanel(BorderLayout()).apply {
        add(JBLabel("Comments").apply { border = JBUI.Borders.empty(6, 10) }, BorderLayout.NORTH)
        add(canvas, BorderLayout.CENTER)
        minimumSize = Dimension(JBUI.scale(220), 0)
    }

    /** What the user asked for in this tab; null follows the saved choice and hides an empty column. */
    private var asked: Boolean? = null

    /** Whether the column was hidden when the comment being written was started. */
    private var wasHidden = false

    var shown: Boolean
        get() = component.isVisible
        set(value) {
            PropertiesComponent.getInstance().setValue(SHOWN_KEY, value, true)
            asked = value
            render()
        }

    private fun applyVisibility() {
        val visible = draft != null || asked
            ?: (PropertiesComponent.getInstance().getBoolean(SHOWN_KEY, true) &&
                    (threads().isNotEmpty() || review.draftsOf(change).isNotEmpty()))
        if (component.isVisible == visible) return
        component.isVisible = visible
        component.parent?.revalidate()
    }

    /** The unpublished comment being rewritten: it stays stored until the new version is saved. */
    private var replacing: Draft? = null
    private var editOriginal = ""

    private fun Document.all() = getText(0, length)

    private fun draftDirty(): Boolean {
        val original = replacing?.let { showMentions(it.text, review.people()) }.orEmpty()
        return draftText.all().isNotBlank() && draftText.all().trim() != original.trim()
    }

    private fun editDirty() = editing != null && editText.all() != editOriginal

    /** A comment, reply or correction typed here and not saved yet. */
    fun hasUnsentText() = draftDirty() || editDirty() || replies.values.any { it.all().isNotBlank() }

    private fun confirmDiscard() = Messages.showYesNoDialog(project, "Discard the text you typed?", "Unsaved Comment",
        "Discard", "Keep Writing", Messages.getWarningIcon()) == Messages.YES

    private fun cancelDraft() {
        if (draftDirty() && !confirmDiscard()) return
        endDraft()
        render()
    }

    /** The comment being written is added or cancelled. */
    private fun endDraft() {
        replacing = null
        draft = null
        draftText = newDocument()
        if (wasHidden && AdoSettings.get().state.recloseComments) asked = false
        else if (wasHidden) asked = true
        wasHidden = false
    }

    init {
        canvas.addComponentListener(object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent) = layoutCards()
        })
        // The wheel over the column scrolls the code, and the cards with it.
        canvas.addMouseWheelListener { e ->
            val editor = editors.lastOrNull() ?: return@addMouseWheelListener
            val scrolling = editor.scrollingModel
            scrolling.scrollVertically(scrolling.verticalScrollOffset + (e.preciseWheelRotation * editor.lineHeight * 3).toInt())
        }
        val stop = review.onChange(::render)
        Disposer.register(this) { stop() }
        applyVisibility()
    }

    override fun dispose() {}

    fun attach(diffEditors: List<Editor>, viewer: Disposable) {
        editors = diffEditors
        diffEditors.forEach { it.scrollingModel.addVisibleAreaListener({ layoutCards() }, viewer) }
        Disposer.register(viewer) {
            marks.clear()
            editors = emptyList()
        }
        render()
        if (scrollTo != null) javax.swing.Timer(400) { scroll() }.apply { isRepeats = false }.start()
    }

    /** [prefill] is added to the text of the new comment. */
    fun startDraft(anchor: Anchor, prefill: String = "") {
        if (review.since != null && !anchor.rightSide) {
            notify(project, "Comment on the right side, or switch off 'Only changes since my review'.")
            return
        }
        if (draft == null) wasHidden = !component.isVisible
        draft = anchor
        selected = null
        if (prefill.isNotEmpty()) {
            val glue = if (draftText.length == 0) "" else "\n"
            draftText.insertString(draftText.length, glue + prefill + "\n", null)
        }
        render()
        // With quoted code, the caret waits at the end of the last line, inside the block.
        val caret = if (prefill.isEmpty()) -1 else draftText.length - prefill.length - 1 + prefill.lastIndexOf('\n')
        SwingUtilities.invokeLater {
            draftField?.let {
                if (caret in 0..it.document.length) it.caretPosition = caret
                it.requestFocusInWindow()
            }
        }
    }

    private fun select(threadId: Int) {
        selected = threadId
        asked = true
        render()
    }

    /** Selects a discussion and brings its lines into view, once the editors exist. */
    fun show(threadId: Int) {
        scrollTo = threadId
        select(threadId)
        scroll()
    }

    /** Next or previous discussion of the file, in line order. */
    fun step(direction: Int) {
        val all = threads()
        if (all.isEmpty()) return
        val at = all.indexOfFirst { it.id == selected }
        val next = if (at < 0) { if (direction > 0) 0 else all.lastIndex } else Math.floorMod(at + direction, all.size)
        show(all[next].id)
    }

    private fun scroll() {
        val id = scrollTo ?: return
        if (editors.size != 2) return
        scrollTo = null
        val anchor = threads().firstOrNull { it.id == id }?.anchor ?: return
        val editor = editors[if (anchor.rightSide) 1 else 0]
        // Wait for the diff to settle: it scrolls to its first change on its own when it opens.
        SwingUtilities.invokeLater {
            if (editor.isDisposed) return@invokeLater
            editor.scrollingModel.scrollTo(LogicalPosition(anchor.startLine - 1, 0), com.intellij.openapi.editor.ScrollType.CENTER)
        }
    }

    private fun threads() = review.threadsOf(change)
        .sortedWith(compareBy<CommentThread> { it.anchor?.startLine ?: 0 }.thenBy { it.id })

    private fun render() {
        applyVisibility()
        draftField = null
        cards = threads().map { Card(it.anchor, it, threadCard(it)) }.toMutableList().apply {
            fun insert(card: Card) {
                val index = indexOfFirst { (it.anchor?.startLine ?: 0) > (card.anchor?.startLine ?: 0) }
                add(if (index < 0) size else index, card)
            }
            review.draftsOf(change).filterNot { draft != null && it === replacing }.forEach { insert(Card(it.anchor, null, pendingCard(it), it)) }
            draft?.let { insert(Card(it, null, draftCard(it))) }
        }
        canvas.removeAll()
        cards.forEach { canvas.add(it.panel) }
        paintMarks()
        layoutCards()
    }

    private fun layoutCards() {
        if (!component.isVisible || editors.isEmpty() || canvas.width == 0) return
        val gap = JBUI.scale(6)
        val width = canvas.width - 2 * gap
        val heights = cards.map { height(it.panel, width) }
        val tops = cards.map { top(it.anchor) }
        val focus = cards.indexOfFirst {
            if (draft != null) it.thread == null && it.draft == null else it.thread?.id == selected
        }
        placeCards(tops, heights, focus, canvas.height, gap).forEachIndexed { i, y ->
            cards[i].panel.setBounds(gap, y, width, heights[i])
            cards[i].panel.validate()
        }
        canvas.repaint()
    }

    /** Wrapped text only knows its height once it has a width. */
    private fun height(card: JPanel, width: Int): Int {
        val inner = width - card.insets.left - card.insets.right
        card.components.filter { it is JTextComponent || (it as? JPanel)?.layout is WrapLayout }
            .forEach { it.setSize(inner, Short.MAX_VALUE.toInt()) }
        return card.preferredSize.height
    }

    private fun top(anchor: Anchor?): Int {
        if (anchor == null) return 0 // comment on the whole file
        val editor = editors[if (anchor.rightSide) 1 else 0]
        val line = (anchor.startLine - 1).coerceIn(0, (editor.document.lineCount - 1).coerceAtLeast(0))
        val point = editor.logicalPositionToXY(LogicalPosition(line, 0))
        return SwingUtilities.convertPoint(editor.contentComponent, point, canvas).y
    }

    private fun paintMarks() {
        marks.forEach { (editor, mark) -> if (!editor.isDisposed) editor.markupModel.removeHighlighter(mark) }
        marks.clear()
        if (editors.size != 2) return
        threads().forEach { thread -> thread.anchor?.let { mark(it, thread) } }
        review.draftsOf(change).forEach { mark(it.anchor, null) }
        draft?.let { mark(it, null) }
    }

    /** [thread] is null for the comment being written. */
    private fun mark(anchor: Anchor, thread: CommentThread?) {
        val editor = editors[if (anchor.rightSide) 1 else 0]
        if (editor.isDisposed) return
        val document = editor.document
        val first = anchor.startLine - 1
        if (first < 0 || first >= document.lineCount) return
        val last = (anchor.endLine - 1).coerceIn(first, document.lineCount - 1)
        val focused = thread == null || thread.id == selected
        // With the column hidden the code stays clean: only the gutter icon and the stripe mark remain.
        val key: TextAttributesKey? = when {
            !shown -> null
            focused -> EditorColors.TEXT_SEARCH_RESULT_ATTRIBUTES
            thread.isResolved.not() -> EditorColors.SEARCH_RESULT_ATTRIBUTES
            else -> null
        }
        val mark = editor.markupModel.addRangeHighlighter(
            key, document.getLineStartOffset(first), document.getLineEndOffset(last),
            HighlighterLayer.SELECTION - 1, HighlighterTargetArea.LINES_IN_RANGE
        )
        marks += editor to mark
        if (thread == null) return
        mark.setErrorStripeMarkColor(if (thread.isResolved) DONE_COLOR else OPEN_COLOR)
        mark.errorStripeTooltip = thread.comments.first().let { "${it.author}: ${it.content.take(200)}" }
        mark.gutterIconRenderer = object : GutterIconRenderer() {
            override fun getIcon() = if (thread.isResolved) AllIcons.General.InspectionsOK else AllIcons.General.Balloon
            override fun getTooltipText() = thread.comments.first().author +
                    (if (thread.comments.size > 1) " (+${thread.comments.size - 1})" else "") + ": click to show the comment"
            override fun getClickAction() = DumbAwareAction.create { select(thread.id) }
            override fun isNavigateAction() = true
            override fun equals(other: Any?) = other === this
            override fun hashCode() = thread.id
        }
    }

    private fun lines(anchor: Anchor?) = when {
        anchor == null -> "file"
        anchor.startLine == anchor.endLine -> "L${anchor.startLine}"
        else -> "L${anchor.startLine}-${anchor.endLine}"
    } + if (anchor?.rightSide == false) " (left)" else ""

    private fun threadCard(thread: CommentThread): JPanel {
        val focused = draft == null && thread.id == selected
        val card = card(if (focused) OPEN_COLOR else JBColor.border())
        val people = review.people()
        val first = thread.comments.first()
        val status = if (thread.isResolved) " · ${statusLabel(thread.status).lowercase()}" else ""
        card.add(title((if (thread.isResolved) "✓ " else "") + first.author, lines(thread.anchor) + status))
        if (focused || !thread.isResolved) {
            thread.comments.forEachIndexed { i, comment ->
                if (i > 0) {
                    card.add(JSeparator())
                    card.add(title(comment.author, ago(comment.date)))
                }
                if (focused && editing == comment.id) card.addEditor(thread, comment, people)
                else {
                    markdownViews(showMentions(comment.content, people)).forEach(card::add)
                    val suggested = suggestionIn(comment.content)
                    val anchor = thread.anchor
                    if (suggested != null && anchor != null && anchor.rightSide && !thread.isResolved) {
                        card.add(links("Apply suggestion" to { applyToLocal(project, review, change, anchor, suggested) }))
                    }
                    if (focused && comment.authorId == review.me.id) card.add(links(
                        "Edit" to edit@{
                            if (editDirty() && !confirmDiscard()) return@edit
                            editing = comment.id
                            editOriginal = showMentions(comment.content, people)
                            editText = newDocument().apply { insertString(0, editOriginal, null) }
                            render()
                        },
                        "Delete" to {
                            if (Messages.showYesNoDialog(project, "Delete this comment?", "Delete Comment", null) == Messages.YES) {
                                review.update("Deleting comment") { deleteComment(review.pr, thread, comment) }
                            }
                        },
                    ))
                }
            }
        }
        if (focused) {
            val reply = field(replies.getOrPut(thread.id, ::newDocument), 2)
            val send = JButton("Reply")
            val toggle = JButton(if (thread.isResolved) "Reactivate" else "Resolve")
            fun submit(status: String?) {
                val body = storeMentions(reply.text.trim(), people)
                if (body.isEmpty() && status == null) return
                send.isEnabled = false
                toggle.isEnabled = false
                review.update("Updating discussion", done = { replies.remove(thread.id) }, failed = ::render) {
                    if (body.isNotEmpty()) reply(review.pr, thread, body)
                    if (status != null) setStatus(review.pr, thread, status)
                }
            }
            send.addActionListener { submit(null) }
            toggle.addActionListener { submit(if (thread.isResolved) "active" else "fixed") }
            DumbAwareAction.create { submit(null) }.registerCustomShortcutSet(CommonShortcuts.getCtrlEnter(), reply)
            card.add(reply)
            card.add(buttons(send, toggle))
            val url = WebLinks.current().discussion(review.pr.repo, review.pr.id, thread.id)
            card.add(links(
                "@ Mention" to { mention(reply, people) },
                "Insert code" to { insertCode(reply) },
                "Won't fix" to { submit("wontFix") },
                "Close" to { submit("closed") },
                "Open in TFS" to { BrowserUtil.browse(url) },
            ))
        }
        clickable(card) { if (!focused) { draft = null; select(thread.id) } }
        return card
    }

    private fun JPanel.addEditor(thread: CommentThread, comment: Comment, people: List<Person>) {
        val body = field(editText, 3)
        val save = JButton("Save")
        val cancel = JButton("Cancel")
        save.addActionListener {
            val changed = storeMentions(body.text.trim(), people)
            if (changed.isEmpty()) return@addActionListener
            save.isEnabled = false
            review.update("Saving comment", done = { editing = null }, failed = ::render) {
                editComment(review.pr, thread, comment, changed)
            }
        }
        cancel.addActionListener {
            if (editDirty() && !confirmDiscard()) return@addActionListener
            editing = null
            render()
        }
        add(body)
        add(buttons(save, cancel))
    }

    private fun mention(field: JBTextArea, people: List<Person>) {
        if (people.isEmpty()) return
        JBPopupFactory.getInstance().createPopupChooserBuilder(people.map { it.name })
            .setTitle("Mention")
            .setItemChosenCallback { field.insert("@$it ", field.caretPosition); field.requestFocusInWindow() }
            .createPopup().showUnderneathOf(field)
    }

    /** A comment kept on this computer until it is published. */
    private fun pendingCard(pending: Draft): JPanel {
        val card = card(Palette.blue)
        card.add(title("Not published yet", lines(pending.anchor)))
        markdownViews(showMentions(pending.text, review.people())).forEach(card::add)
        card.add(links(
            "Publish now" to { review.publish(listOf(pending)) },
            "Edit" to edit@{
                if (replacing !== pending) {
                    if (draftDirty() && !confirmDiscard()) return@edit
                    draftText = newDocument().apply { insertString(0, showMentions(pending.text, review.people()), null) }
                    replacing = pending
                }
                startDraft(pending.anchor)
            },
            "Delete" to { review.removeDraft(pending) },
        ))
        return card
    }

    /** A row that continues on the next line when the column is too narrow for it. */
    private fun row() = object : JPanel(WrapLayout(FlowLayout.LEFT, 0, 0)) {
        override fun getMaximumSize() = Dimension(Int.MAX_VALUE, preferredSize.height)
    }.apply {
        isOpaque = false
        alignmentX = Component.LEFT_ALIGNMENT
    }

    private fun links(vararg links: Pair<String, () -> Unit>) = row().apply {
        border = JBUI.Borders.emptyTop(3)
        links.forEachIndexed { i, (label, run) ->
            add(ActionLink(label) { run() }.apply {
                font = JBUI.Fonts.smallFont()
                border = JBUI.Borders.empty(0, if (i == 0) 0 else 10, 0, 0)
            })
        }
    }

    private fun draftCard(anchor: Anchor): JPanel {
        val card = card(OPEN_COLOR)
        card.add(title("New comment", lines(anchor)))
        val body = field(draftText, 3)
        draftField = body
        val later = JButton("Add to review")
        val send = JButton("Comment now")
        later.toolTipText = "Keep it here and publish all your comments at once"
        send.isEnabled = !sending
        later.addActionListener {
            val text = storeMentions(body.text.trim(), review.people())
            if (text.isEmpty() || sending) return@addActionListener
            val previous = replacing
            endDraft()
            review.addDraft(change, anchor, text)
            previous?.let(review::removeDraft)
        }
        fun submit() {
            val text = storeMentions(body.text.trim(), review.people())
            if (text.isEmpty() || sending) return
            sending = true
            send.isEnabled = false
            // The text stays in the card until the server accepted it.
            val previous = replacing
            val done = {
                sending = false
                endDraft()
                previous?.let(review::removeDraft)
                Unit
            }
            review.update("Posting comment", done = done, failed = { sending = false; render() }) {
                createThread(review.pr, text, review.iteration, change, anchor)
            }
        }
        send.addActionListener { submit() }
        DumbAwareAction.create { submit() }.registerCustomShortcutSet(CommonShortcuts.getCtrlEnter(), body)
        DumbAwareAction.create { cancelDraft() }.registerCustomShortcutSet(CommonShortcuts.ESCAPE, body)
        card.add(body)
        card.add(buttons(later, send))
        val extra = mutableListOf<Pair<String, () -> Unit>>(
            "@ Mention" to { mention(body, review.people()) },
            "Insert code" to { insertCode(body) })
        if (anchor.rightSide) extra += "Suggest a change" to { suggest(body, anchor) }
        extra += "Cancel" to ::cancelDraft
        card.add(links(*extra.toTypedArray()))
        return card
    }

    /** Puts the commented lines in the comment, ready to be rewritten. */
    private fun suggest(body: JBTextArea, anchor: Anchor) {
        val code = codeAt(anchor) ?: return
        body.append((if (body.text.isEmpty()) "" else "\n") + suggestionBlock(code))
        body.requestFocusInWindow()
    }

    /** The whole lines of [anchor], as shown in the diff. */
    fun codeAt(anchor: Anchor): String? {
        val document = editors.getOrNull(if (anchor.rightSide) 1 else 0)?.document ?: return null
        val first = (anchor.startLine - 1).coerceIn(0, (document.lineCount - 1).coerceAtLeast(0))
        val last = (anchor.endLine - 1).coerceIn(first, (document.lineCount - 1).coerceAtLeast(0))
        return document.charsSequence.substring(document.getLineStartOffset(first), document.getLineEndOffset(last))
    }

    /** Fences the selected text of the field, or opens an empty code block at the caret. */
    private fun insertCode(field: JBTextArea) {
        val selected = field.selectedText.orEmpty()
        val start = field.selectionStart
        val before = if (start == 0 || field.text[start - 1] == '\n') "" else "\n"
        field.replaceSelection(before + codeBlock(selected) + "\n")
        if (selected.isEmpty()) field.caretPosition = start + before.length + 4
        field.requestFocusInWindow()
    }

    private fun card(edge: Color) = JPanel().apply {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        background = UIUtil.getListBackground()
        border = BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(edge), JBUI.Borders.empty(6, 8))
    }

    private fun title(author: String, where: String) = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
        isOpaque = false
        alignmentX = Component.LEFT_ALIGNMENT
        add(JBLabel(author).apply { font = font.deriveFont(Font.BOLD); minimumSize = Dimension(0, 0) }, BorderLayout.CENTER)
        add(JBLabel(where).apply { foreground = UIUtil.getContextHelpForeground() }, BorderLayout.EAST)
        maximumSize = Dimension(Int.MAX_VALUE, preferredSize.height)
    }

    private fun field(document: Document, rows: Int) = JBTextArea(document).apply {
        this.rows = rows
        lineWrap = true
        wrapStyleWord = true
        alignmentX = Component.LEFT_ALIGNMENT
        border = BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(JBColor.border()), JBUI.Borders.empty(4))
        emptyText.text = "Write a comment"
        toolTipText = "Ctrl+Enter to send"
    }

    /** The card grows with its text, however it gets there (typing, paste, dictation). */
    private fun newDocument(): Document = PlainDocument().apply {
        addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent) = SwingUtilities.invokeLater(::layoutCards)
            override fun removeUpdate(e: DocumentEvent) = SwingUtilities.invokeLater(::layoutCards)
            override fun changedUpdate(e: DocumentEvent) {}
        })
    }

    private fun buttons(vararg buttons: JButton) = row().apply {
        border = JBUI.Borders.emptyTop(4)
        buttons.forEach { it.isOpaque = false; add(it) }
    }

    /** A click anywhere on the card, including its text, selects it. */
    private fun clickable(component: Component, run: () -> Unit) {
        if (component is JButton) return
        component.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) = run()
        })
        if (component is Container) component.components.forEach { clickable(it, run) }
    }
}
