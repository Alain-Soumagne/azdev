package dev.adoreview

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.event.ActionEvent
import javax.swing.*

fun CommentThread.render(): String = comments.joinToString("\n\n") {
    "${it.author}  ${it.date.take(16).replace('T', ' ')}\n${it.content}"
}

/** One discussion: history, reply box, resolve or reactivate. */
class ThreadDialog(private val project: Project, private val review: Review, private val thread: CommentThread) :
    DialogWrapper(project) {

    private val reply = JBTextArea(4, 70).apply { lineWrap = true; wrapStyleWord = true }

    init {
        title = "Discussion (${thread.status})"
        init()
    }

    override fun createCenterPanel(): JComponent {
        val history = JBTextArea(thread.render(), 14, 70).apply {
            isEditable = false; lineWrap = true; wrapStyleWord = true; caretPosition = 0
        }
        return JPanel(BorderLayout(0, JBUI.scale(8))).apply {
            add(JBScrollPane(history), BorderLayout.CENTER)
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
