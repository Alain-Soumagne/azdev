package dev.adoreview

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
        title = "Discussion (${thread.status})"
        init()
    }

    override fun createCenterPanel(): JComponent {
        val history = VerticalBox().apply {
            thread.comments.forEach { comment ->
                add(JBLabel("${comment.author}  ${comment.date.take(16).replace('T', ' ')}").apply {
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

    override fun createActions(): Array<Action> {
        val send = object : DialogWrapperAction("Reply") {
            override fun doAction(e: ActionEvent?) {
                val text = reply.text.trim()
                if (text.isEmpty()) return
                review.update("Replying") { reply(review.pr, thread, text) }
                close(OK_EXIT_CODE)
            }
        }
        val toggle = object : DialogWrapperAction(if (thread.isResolved) "Reactivate" else "Resolve") {
            override fun doAction(e: ActionEvent?) {
                val text = reply.text.trim()
                val status = if (thread.isResolved) "active" else "fixed"
                review.update("Updating discussion") {
                    if (text.isNotEmpty()) reply(review.pr, thread, text)
                    setStatus(review.pr, thread, status)
                }
                close(OK_EXIT_CODE)
            }
        }
        cancelAction.putValue(Action.NAME, "Close")
        return arrayOf(send, toggle, cancelAction)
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
