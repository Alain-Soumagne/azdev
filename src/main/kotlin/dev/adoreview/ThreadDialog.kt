package dev.adoreview

import com.intellij.openapi.ui.Messages
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Rectangle
import java.awt.event.ActionEvent
import javax.swing.*

/** One discussion: history, reply box, resolve or reactivate. */
class ThreadDialog(private val project: Project, private val review: Review, private val thread: CommentThread) :
    DialogWrapper(project) {

    private val reply = JBTextArea(4, 70).apply { lineWrap = true; wrapStyleWord = true }

    init {
        title = "Discussion (${statusLabel(thread.status)})"
        init()
    }

    override fun createCenterPanel(): JComponent {
        val history = VerticalBox().apply {
            thread.comments.forEach { comment ->
                add(JBLabel("${comment.author}  ${ago(comment.date)}").apply {
                    font = JBUI.Fonts.label().asBold()
                    border = JBUI.Borders.emptyTop(8)
                })
                markdownViews(showMentions(comment.content, review.people())).forEach { add(it) }
            }
        }
        return JPanel(BorderLayout(0, JBUI.scale(8))).apply {
            add(JBScrollPane(history).apply {
                preferredSize = JBUI.size(640, 300)
                horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
            }, BorderLayout.CENTER)
            add(JPanel(BorderLayout()).apply {
                add(JLabel("Reply:"), BorderLayout.NORTH)
                add(JBScrollPane(reply), BorderLayout.CENTER)
            }, BorderLayout.SOUTH)
        }
    }

    override fun getPreferredFocusedComponent() = reply

    private var sending = false
    private var replied = false
    private val actions = mutableListOf<Action>()

    private fun setSending(value: Boolean) {
        sending = value
        reply.isEditable = !value
        (actions + cancelAction).forEach { it.isEnabled = !value }
    }

    /** The dialog stays open, with the text, until the server accepted it. */
    private fun send(title: String, action: AdoApi.() -> Unit) {
        setSending(true)
        review.update(title, done = { if (!isDisposed) close(OK_EXIT_CODE) }, failed = { setSending(false) }, action = action)
    }

    private fun typed() = storeMentions(reply.text.trim(), review.people())

    override fun createActions(): Array<Action> {
        actions += object : DialogWrapperAction("Reply") {
            override fun doAction(e: ActionEvent?) {
                val text = typed()
                if (text.isEmpty()) return
                send("Replying") { reply(review.pr, thread, text) }
            }
        }
        actions += object : DialogWrapperAction(if (thread.isResolved) "Reactivate" else "Resolve") {
            override fun doAction(e: ActionEvent?) {
                val text = typed()
                val status = if (thread.isResolved) "active" else "fixed"
                send("Updating discussion") {
                    // Trying again after the status failed must not post the reply twice.
                    if (text.isNotEmpty() && !replied) {
                        reply(review.pr, thread, text)
                        replied = true
                    }
                    setStatus(review.pr, thread, status)
                }
            }
        }
        cancelAction.putValue(Action.NAME, "Close")
        return (actions + cancelAction).toTypedArray()
    }

    override fun doCancelAction() {
        if (sending) return
        if (reply.text.isNotBlank() && !replied && Messages.showYesNoDialog(project, "Discard the text you typed?",
                "Unsaved Reply", "Discard", "Keep Writing", Messages.getWarningIcon()) != Messages.YES) return
        super.doCancelAction()
    }
}

/** Components stacked at the width of the scroll pane, so that their text wraps. */
private class VerticalBox : JPanel(), Scrollable {
    init {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        border = JBUI.Borders.empty(0, 8, 8, 8)
    }

    override fun getPreferredScrollableViewportSize() = preferredSize
    override fun getScrollableUnitIncrement(visible: Rectangle, orientation: Int, direction: Int) = JBUI.scale(20)
    override fun getScrollableBlockIncrement(visible: Rectangle, orientation: Int, direction: Int) = visible.height
    override fun getScrollableTracksViewportWidth() = true
    override fun getScrollableTracksViewportHeight() = false
}
