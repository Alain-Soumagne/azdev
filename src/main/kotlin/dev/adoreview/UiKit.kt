package dev.adoreview

import javax.swing.event.PopupMenuListener
import javax.swing.event.PopupMenuEvent
import com.intellij.ui.components.ActionLink
import com.intellij.ide.IdeEventQueue
import com.intellij.util.IconUtil
import com.intellij.openapi.util.IconLoader
import javax.swing.Icon
import java.awt.FontMetrics
import com.intellij.ide.BrowserUtil
import com.intellij.openapi.actionSystem.*
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.*
import java.awt.datatransfer.StringSelection
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import javax.swing.*

object Palette {
    val green = JBColor(Color(0x1F883D), Color(0x3FB950))
    val red = JBColor(Color(0xCF222E), Color(0xF85149))
    val amber = JBColor(Color(0x9A6700), Color(0xD29922))
    val blue = JBColor(Color(0x0969DA), Color(0x58A6FF))
    val purple = JBColor(Color(0x8250DF), Color(0xBC8CFF))
    val grey = JBColor(Color(0x6E7781), Color(0x8B949E))

    private val avatars = listOf(0x3B82F6, 0x8B5CF6, 0xEC4899, 0xF97316, 0x14B8A6, 0x22C55E, 0x6366F1, 0xEF4444)
    fun of(name: String) = Color(avatars[Math.floorMod(name.hashCode(), avatars.size)])

    /** A translucent version of [color], for chip backgrounds. */
    fun tint(color: Color) = Color(color.red, color.green, color.blue, 38)

    fun vote(vote: Int): Color = when (vote) {
        10, 5 -> green
        -5 -> amber
        -10 -> red
        else -> grey
    }
}

fun voteLabel(vote: Int) = when (vote) {
    10 -> "Approved"
    5 -> "Approved with suggestions"
    -5 -> "Waiting for author"
    -10 -> "Rejected"
    else -> "No vote"
}

fun initials(name: String) = name.split(' ', '.', '\\', '_', '-').filter { it.isNotEmpty() }
    .let { p -> if (p.size > 1) "${p.first()[0]}${p.last()[0]}" else p.firstOrNull()?.take(2).orEmpty() }.uppercase()

/** "3 h ago" from a server date such as 2026-01-31T10:00:00.000Z. */
fun ago(date: String, now: Instant = Instant.now()): String {
    val then = runCatching { OffsetDateTime.parse(date).toInstant() }.getOrNull() ?: return ""
    val minutes = Duration.between(then, now).toMinutes()
    return when {
        minutes < 1 -> "just now"
        minutes < 60 -> "$minutes min ago"
        minutes < 48 * 60 -> "${minutes / 60} h ago"
        else -> "${minutes / 1440} d ago"
    }
}

fun Graphics.smooth(): Graphics2D = (create() as Graphics2D).apply {
    setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
    setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)
    com.intellij.util.ui.GraphicsUtil.applyRenderingHints(this)
}

/** A round picture with initials, with an optional dot showing a vote. */
fun paintAvatar(g: Graphics2D, name: String, x: Int, y: Int, size: Int, vote: Int? = null) {
    g.color = Palette.of(name)
    g.fillOval(x, y, size, size)
    g.color = Color.WHITE
    g.font = JBUI.Fonts.label().deriveFont(Font.BOLD, size * 0.4f)
    val text = initials(name)
    val metrics = g.fontMetrics
    g.drawString(text, x + (size - metrics.stringWidth(text)) / 2, y + (size - metrics.height) / 2 + metrics.ascent)
    if (vote != null && vote != 0) {
        val dot = size / 2
        g.color = UIUtil.getListBackground()
        g.fillOval(x + size - dot, y + size - dot, dot + 2, dot + 2)
        g.color = Palette.vote(vote)
        g.fillOval(x + size - dot + 1, y + size - dot + 1, dot, dot)
    }
}

/** Draws a rounded label at [x], centred on [middle]; returns its width. */
fun paintChip(g: Graphics2D, text: String, color: Color, x: Int, middle: Int, icon: Icon? = null): Int {
    g.font = JBUI.Fonts.smallFont()
    val metrics = g.fontMetrics
    val lead = icon?.let { it.iconWidth + JBUI.scale(3) } ?: 0
    val width = lead + metrics.stringWidth(text) + JBUI.scale(12)
    val height = metrics.height + JBUI.scale(2)
    g.color = Palette.tint(color)
    g.fillRoundRect(x, middle - height / 2, width, height, height, height)
    g.color = color
    icon?.paintIcon(null, g, x + JBUI.scale(5), middle - icon.iconHeight / 2)
    g.drawString(text, x + JBUI.scale(6) + lead, middle - metrics.height / 2 + metrics.ascent)
    return width
}

fun chipWidth(component: Component, text: String) =
    component.getFontMetrics(JBUI.Fonts.smallFont()).stringWidth(text) + JBUI.scale(12)

/** Cuts [text] with an ellipsis so that it fits in [width] with the current font. */
fun fit(g: Graphics, text: String, width: Int): String = fit(g.fontMetrics, text, width)

fun fit(metrics: FontMetrics, text: String, width: Int): String {
    if (metrics.stringWidth(text) <= width) return text
    var end = text.length
    while (end > 0 && metrics.stringWidth(text.substring(0, end) + "…") > width) end--
    return if (end == 0) "" else text.substring(0, end) + "…"
}

/** A small clickable rounded label: filter, branch name, status. */
class Chip(text: String = "", var color: Color = Palette.grey, private val onClick: (() -> Unit)? = null) : JComponent() {
    var text = text
        set(value) {
            field = value
            revalidate()
            repaint()
        }
    var selected = false
        set(value) {
            field = value
            repaint()
        }
    private var hovered = false

    init {
        if (onClick != null) {
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            addMouseListener(object : MouseAdapter() {
                override fun mouseEntered(e: MouseEvent) { hovered = true; repaint() }
                override fun mouseExited(e: MouseEvent) { hovered = false; repaint() }
                override fun mouseReleased(e: MouseEvent) {
                    if (SwingUtilities.isLeftMouseButton(e) && contains(e.point)) onClick.invoke()
                }
            })
        }
    }

    override fun getPreferredSize(): Dimension {
        val metrics = getFontMetrics(JBUI.Fonts.smallFont())
        return Dimension(metrics.stringWidth(text) + JBUI.scale(18), metrics.height + JBUI.scale(8))
    }

    override fun getMinimumSize() = preferredSize
    override fun getMaximumSize() = preferredSize

    override fun paintComponent(graphics: Graphics) {
        val g = graphics.smooth()
        g.color = if (selected) color else Palette.tint(color)
        g.fillRoundRect(0, 0, width, height, height, height)
        if (hovered && !selected) {
            g.color = color
            g.drawRoundRect(0, 0, width - 1, height - 1, height, height)
        }
        g.font = JBUI.Fonts.smallFont()
        g.color = if (selected) Color.WHITE else color
        val metrics = g.fontMetrics
        g.drawString(text, (width - metrics.stringWidth(text)) / 2, (height - metrics.height) / 2 + metrics.ascent)
        g.dispose()
    }
}

/** A row of components that keeps their preferred size and lets the last ones be clipped. */
fun row(vararg components: Component, gap: Int = 6) = JPanel().apply {
    layout = BoxLayout(this, BoxLayout.X_AXIS)
    isOpaque = false
    components.forEachIndexed { i, c ->
        if (i > 0) add(Box.createHorizontalStrut(JBUI.scale(gap)))
        (c as? JComponent)?.alignmentY = Component.CENTER_ALIGNMENT
        add(c)
    }
}

fun action(text: String, icon: Icon? = null, enabled: () -> Boolean = { true }, run: () -> Unit): AnAction =
    object : DumbAwareAction(text, null, icon) {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
        override fun update(e: AnActionEvent) { e.presentation.isEnabled = enabled() }
        override fun actionPerformed(e: AnActionEvent) = run()
    }

fun toolbar(target: JComponent, vararg actions: AnAction): JComponent {
    val bar = ActionManager.getInstance().createActionToolbar("AdoReview", DefaultActionGroup(*actions), true)
    bar.targetComponent = target
    return bar.component.apply { isOpaque = false; border = JBUI.Borders.empty() }
}

fun popup(component: Component, x: Int, y: Int, vararg actions: AnAction) {
    // A click on the button that opened the menu has just closed it: leave it closed.
    val owner = component as? JButton ?: component as? ActionLink
    if (owner?.getClientProperty(CLOSED_BY_OWNER) == true) {
        owner.putClientProperty(CLOSED_BY_OWNER, null)
        return
    }
    val menu = ActionManager.getInstance().createActionPopupMenu("AdoReview", DefaultActionGroup(*actions)).component
    if (owner != null) menu.addPopupMenuListener(object : PopupMenuListener {
        override fun popupMenuWillBecomeVisible(e: PopupMenuEvent) {}
        override fun popupMenuCanceled(e: PopupMenuEvent) {}
        override fun popupMenuWillBecomeInvisible(e: PopupMenuEvent) {
            val click = IdeEventQueue.getInstance().trueCurrentEvent as? MouseEvent ?: return
            if (click.id != MouseEvent.MOUSE_PRESSED || !owner.isShowing) return
            val point = click.locationOnScreen
            SwingUtilities.convertPointFromScreen(point, owner)
            if (owner.contains(point)) owner.putClientProperty(CLOSED_BY_OWNER, true)
        }
    })
    menu.show(component, x, y)
}

private const val CLOSED_BY_OWNER = "adoreview.menu.closedByOwner"

fun copy(text: String) = CopyPasteManager.getInstance().setContents(StringSelection(text))

/** "Open in TFS" and "Copy link" for one page. */
fun webActions(label: String = "", url: () -> String?): Array<AnAction> = arrayOf(
    action("Open ${label}in TFS".replace("  ", " "), com.intellij.icons.AllIcons.General.Web) { url()?.let(BrowserUtil::browse) },
    action("Copy ${label}Link", com.intellij.icons.AllIcons.Actions.Copy) { url()?.let(::copy) },
)

/** Every page of a repository and its project. */
fun tfsMenu(pullRequest: () -> PullRequest? = { null }, repo: () -> RepoRef?): AnAction {
    val group = DefaultActionGroup("Open in TFS", true)
    group.templatePresentation.icon = com.intellij.icons.AllIcons.General.Web
    fun page(text: String, url: WebLinks.(RepoRef) -> String) =
        group.add(action(text) { repo()?.let { BrowserUtil.browse(WebLinks.current().url(it)) } })
    group.add(action("This pull request", enabled = { pullRequest() != null }) {
        pullRequest()?.let { BrowserUtil.browse(WebLinks.current().pullRequest(it.repo, it.id)) }
    })
    page("Pull requests") { pullRequests(it) }
    page("Repository files") { repository(it) }
    page("Branches") { branches(it) }
    page("Commits") { commits(it) }
    group.addSeparator()
    page("Pipelines") { pipelines(it) }
    page("Releases") { releases(it) }
    group.addSeparator()
    page("Work items") { workItems(it) }
    page("Boards") { boards(it) }
    return group
}

object Icons {
    @JvmField val Tag: Icon = IconLoader.getIcon("/icons/tag.svg", Icons::class.java)
    /** Small enough to sit inside a label of the graph. */
    @JvmField val ChipTag: Icon = IconUtil.scale(Tag, null, 0.75f)
}
