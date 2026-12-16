package dev.adoreview

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.event.HierarchyEvent
import javax.swing.JPanel

/** A tab about one team project of the clone. It loads the first time it is shown. */
abstract class ProjectPanel(private val project: Project) : JPanel(BorderLayout()) {
    private val projects = ComboBox<String>()
    private var loaded = false
    private var filling = false
    val selectedProject get() = projects.selectedItem as String? ?: ""

    init {
        projects.isVisible = false
        projects.addActionListener { if (!filling && selectedProject.isNotEmpty()) load(selectedProject) }
        addHierarchyListener {
            if (it.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L && isShowing && !loaded) refresh()
        }
    }

    abstract fun load(name: String)

    abstract fun problem(message: String)

    fun refresh() {
        background(project, "Reading Git remotes", { GitRemotes.detect(project).keys.map { it.project }.distinct() }) { names ->
            loaded = names.isNotEmpty()
            if (names.isEmpty()) {
                problem("No Azure DevOps remote (.../_git/...) found. If the project just opened, press Refresh.")
                return@background
            }
            val keep = selectedProject
            filling = true
            projects.removeAllItems()
            names.forEach(projects::addItem)
            projects.selectedItem = keep.takeIf { it in names } ?: names.first()
            projects.isVisible = names.size > 1
            filling = false
            load(selectedProject)
        }
    }

    /** The project chooser on the left, the actions on the right. */
    protected fun top(vararg actions: AnAction): JPanel = JPanel(BorderLayout()).apply {
        border = JBUI.Borders.empty(3, 8)
        add(projects, BorderLayout.WEST)
        add(toolbar(this, *actions, action("Refresh", AllIcons.Actions.Refresh) { refresh() }), BorderLayout.EAST)
    }
}
