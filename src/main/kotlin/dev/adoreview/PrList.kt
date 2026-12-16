package dev.adoreview

import com.intellij.ui.components.JBList
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.*
import javax.swing.*

/** One pull request of the inbox, painted as a card with its section title above the first one. */
class PrCard(private val showRepo: () -> Boolean) : JComponent(), ListCellRenderer<InboxItem> {
    private lateinit var item: InboxItem
    private var header: String? = null
    private var selected = false
    private var focused = false

    override fun getListCellRendererComponent(
        list: JList<out InboxItem>, value: InboxItem, index: Int, isSelected: Boolean, cellHasFocus: Boolean
    ): Component {
        item = value
        selected = isSelected
        focused = list.hasFocus()
        val previous = if (index > 0) list.model.getElementAt(index - 1).section else null
        header = value.section.title.takeIf { previous != value.section }
        return this
    }

    override fun getPreferredSize() = Dimension(JBUI.scale(200), JBUI.scale(if (header == null) 50 else 72))

    override fun paintComponent(graphics: Graphics) {
        val g = graphics.smooth()
        val pad = JBUI.scale(10)
        g.color = UIUtil.getListBackground()
        g.fillRect(0, 0, width, height)
        var top = 0
        header?.let {
            top = JBUI.scale(22)
            g.font = JBUI.Fonts.smallFont().deriveFont(Font.BOLD)
            g.color = Palette.grey
            g.drawString(it.uppercase(), pad, top - JBUI.scale(6))
        }
        val cardHeight = height - top
        if (selected) {
            g.color = UIUtil.getListSelectionBackground(focused)
            g.fillRoundRect(JBUI.scale(4), top + 1, width - JBUI.scale(8), cardHeight - 2, JBUI.scale(10), JBUI.scale(10))
        }
        val pr = item.pr
        val strong = if (selected) UIUtil.getListSelectionForeground(focused) else UIUtil.getListForeground()
        val soft = if (selected) strong else Palette.grey
        val avatar = JBUI.scale(28)
        paintAvatar(g, pr.author, pad, top + (cardHeight - avatar) / 2, avatar)
        val left = pad + avatar + JBUI.scale(10)
        val line1 = top + JBUI.scale(16)
        val line2 = top + JBUI.scale(35)

        // Right side, from the edge: reviewers, then status chips.
        var right = width - pad
        val dot = JBUI.scale(18)
        pr.reviewers.take(4).asReversed().forEach {
            right -= dot
            paintAvatar(g, it.name, right, line1 - dot / 2 - JBUI.scale(1), dot, it.vote)
            right -= JBUI.scale(3)
        }
        var chips = width - pad
        fun chip(text: String, color: Color) {
            chips -= chipWidth(this, text)
            paintChip(g, text, color, chips, line2)
            chips -= JBUI.scale(4)
        }
        if (item.ready) chip("\u2713 ready", Palette.green)
        if (item.openThreads > 0) chip("${item.openThreads} open", Palette.amber)
        if (pr.hasConflicts) chip("conflicts", Palette.red)
        if (item.updated) chip("updated", Palette.blue)
        if (pr.isDraft) chip("draft", Palette.grey)
        if (pr.reviewers.any { it.vote == -10 }) chip("rejected", Palette.red)
        else if (pr.reviewers.any { it.vote == -5 }) chip("waiting", Palette.amber)
        else if (pr.reviewers.any { it.vote >= 5 }) chip("approved", Palette.green)

        g.font = JBUI.Fonts.label().deriveFont(Font.BOLD)
        g.color = strong
        g.drawString(fit(g, pr.title, right - left - JBUI.scale(8)), left, line1 + JBUI.scale(4))
        g.font = JBUI.Fonts.smallFont()
        g.color = soft
        val meta = "#${pr.id} · ${pr.author} · ${ago(pr.created)} · ${pr.sourceBranch} → ${pr.targetBranch}" +
                if (showRepo()) " · ${pr.repo.repo}" else ""
        g.drawString(fit(g, meta, chips - left - JBUI.scale(8)), left, line2 + JBUI.scale(4))
        g.dispose()
    }
}

fun prList(model: ListModel<InboxItem>, showRepo: () -> Boolean) = JBList(model).apply {
    cellRenderer = PrCard(showRepo)
    selectionMode = ListSelectionModel.SINGLE_SELECTION
}
