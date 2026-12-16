package dev.adoreview

import com.intellij.ide.BrowserUtil
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.EditorFontType
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.HTMLEditorKitBuilder
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.Component
import javax.swing.JComponent
import javax.swing.JEditorPane
import javax.swing.event.HyperlinkEvent

/** A comment as components to stack in a vertical box: formatted text, and code in its own boxes. */
fun markdownViews(text: String): List<JComponent> = markdownBlocks(text).flatMap { block ->
    when (block) {
        is MdBlock.Html -> listOf(JEditorPane().apply {
            editorKit = HTMLEditorKitBuilder().build()
            this.text = "<html><body>${block.html}</body></html>"
            isEditable = false
            isOpaque = false
            alignmentX = Component.LEFT_ALIGNMENT
            border = JBUI.Borders.emptyTop(2)
            addHyperlinkListener {
                if (it.eventType == HyperlinkEvent.EventType.ACTIVATED) BrowserUtil.browse(it.description)
            }
        })
        is MdBlock.Code -> listOfNotNull(
            if (block.language != "suggestion") null else JBLabel("Suggested change").apply {
                foreground = UIUtil.getContextHelpForeground()
                font = JBUI.Fonts.smallFont()
                border = JBUI.Borders.emptyTop(4)
            },
            JBTextArea(block.code).apply {
                isEditable = false
                lineWrap = true
                font = EditorColorsManager.getInstance().globalScheme.getFont(EditorFontType.PLAIN)
                background = EditorColorsManager.getInstance().globalScheme.defaultBackground
                foreground = EditorColorsManager.getInstance().globalScheme.defaultForeground
                alignmentX = Component.LEFT_ALIGNMENT
                border = JBUI.Borders.empty(4, 6)
            },
        )
    }
}
