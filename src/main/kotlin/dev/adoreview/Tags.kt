package dev.adoreview

import com.intellij.icons.AllIcons
import com.intellij.ide.BrowserUtil
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.CollectionListModel
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.PopupHandler
import com.intellij.ui.SearchTextField
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import git4idea.branch.GitBrancher
import git4idea.commands.GitCommand
import git4idea.fetch.GitFetchSupport
import git4idea.repo.GitRemote
import git4idea.repo.GitRepository
import git4idea.repo.GitRepositoryChangeListener
import git4idea.repo.GitRepositoryManager
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.event.HierarchyEvent
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.event.DocumentEvent

data class Tag(val name: String, val commit: String, val date: String, val subject: String)

const val TAG_FORMAT = "%(refname:strip=2)%00%(objectname:short)%00%(*objectname:short)%00%(creatordate:short)%00%(subject)"

/** Reads `git tag --format=TAG_FORMAT`. An annotated tag names its commit in the third field. */
fun parseTags(output: String) = output.lineSequence().map { it.split('\u0000') }.filter { it.size == 5 }
    .map { (name, own, target, date, subject) -> Tag(name, target.ifEmpty { own }, date, subject) }.toList()

/** The tags of the repository, highest version first, and a quick way to add one. */
class TagsPanel(private val project: Project, parent: Disposable) : JPanel(BorderLayout()) {
    private val repositories = GitRepositoryManager.getInstance(project).repositories
    private val repositoryBox = ComboBox(repositories.toTypedArray()).apply {
        renderer = com.intellij.ui.dsl.listCellRenderer.textListCellRenderer("") { it.root.name }
        isVisible = repositories.size > 1
    }
    private val repository: GitRepository? get() = repositoryBox.selectedItem as GitRepository?
    private val remote: GitRemote?
        get() = repository?.remotes?.let { all -> all.firstOrNull { it.name == "origin" } ?: all.firstOrNull() }
    private val repo: RepoRef?
        get() {
            val collection = AdoSettings.get().state.collectionUrl
            return repository?.remotes?.flatMap { it.urls }?.firstNotNullOfOrNull { GitRemotes.parse(it, collection) }
        }

    private var tags = emptyList<Tag>()
    private val model = CollectionListModel<Tag>()
    private val list = JBList(model)
    private val search = SearchTextField(false)

    init {
        search.textEditor.emptyText.text = "Filter tags"
        search.preferredSize = Dimension(JBUI.scale(240), search.preferredSize.height)
        search.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = filter()
        })
        list.cellRenderer = object : ColoredListCellRenderer<Tag>() {
            override fun customizeCellRenderer(l: JList<out Tag>, tag: Tag, index: Int, selected: Boolean, hasFocus: Boolean) {
                icon = AllIcons.Nodes.Tag
                ipad = JBUI.insets(3, 4)
                append(tag.name, SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                append("   ${tag.commit}  ${tag.date}   ", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                append(tag.subject)
            }
        }
        PopupHandler.installPopupMenu(list, DefaultActionGroup(
            action("Push to Server", AllIcons.Vcs.Push, ::selected) { push() },
            action("Checkout", AllIcons.Actions.CheckOut, ::selected) { checkout() },
            action("Copy Name", AllIcons.Actions.Copy, ::selected) { list.selectedValue?.let { copy(it.name) } },
            action("Open in TFS", AllIcons.General.Web, ::selected) {
                val here = repo
                val tag = list.selectedValue
                if (here != null && tag != null) BrowserUtil.browse(WebLinks.current().tag(here, tag.name))
            },
            action("Delete Local Tag", AllIcons.General.Remove, ::selected) { delete() },
            action("Delete on Server...", AllIcons.General.Remove, ::selected) { deleteOnServer() },
        ), "AdoReview.Tags")

        val actions = toolbar(this,
            action("New Tag...", AllIcons.General.Add) { create() },
            action("Push to Server", AllIcons.Vcs.Push, ::selected) { push() },
            action("Fetch All Remotes", AllIcons.Actions.CheckOut) { fetch() },
            action("Reload", AllIcons.Actions.Refresh) { load() },
        )
        add(JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(3, 8)
            add(row(repositoryBox, search), BorderLayout.WEST)
            add(actions, BorderLayout.EAST)
        }, BorderLayout.NORTH)
        add(JBScrollPane(list).apply { border = JBUI.Borders.empty() }, BorderLayout.CENTER)

        repositoryBox.addActionListener { load() }
        project.messageBus.connect(parent).subscribe(GitRepository.GIT_REPO_CHANGE, GitRepositoryChangeListener {
            ApplicationManager.getApplication().invokeLater({ if (isShowing) load() }, project.disposed)
        })
        // Tags made elsewhere do not always notify: read them again each time the tab is shown.
        addHierarchyListener { if (it.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L && isShowing) load() }
    }

    private fun selected() = list.selectedValue != null

    /** The tag to show once the list is read again, typically the one just created. */
    private var reveal: String? = null

    private fun load() {
        val current = repository ?: run { list.emptyText.text = "No Git repository in this project"; return }
        background(project, "Loading tags", {
            parseTags(git(project, current, GitCommand.TAG, "--list", "--sort=-version:refname", "--format=$TAG_FORMAT"))
        }) { loaded ->
            if (current != repository) return@background
            tags = loaded
            filter()
            reveal?.let { name -> model.items.firstOrNull { it.name == name }?.let { list.setSelectedValue(it, true) } }
            reveal = null
        }
    }

    private fun filter() {
        val words = search.text.trim()
        val keep = list.selectedValue?.name
        model.replaceAll(tags.filter { it.name.contains(words, true) || it.subject.contains(words, true) })
        list.selectedIndex = model.items.indexOfFirst { it.name == keep }
        list.emptyText.text = if (tags.isEmpty()) "No tag yet" else "No matching tag"
    }

    private fun create() {
        val current = repository ?: return
        val target = remote
        val refs = listOfNotNull("HEAD", current.currentBranchName) +
                current.branches.localBranches.map { it.name }.sorted() +
                current.branches.remoteBranches.map { it.name }.sorted()
        val dialog = NewTagDialog(project, refs.distinct(), target?.name)
        if (!dialog.showAndGet()) return
        val name = dialog.tagName
        val parameters = if (dialog.message.isEmpty()) listOf(name, dialog.ref)
        else listOf("-a", name, "-m", dialog.message, dialog.ref)
        var pushNext = dialog.push && target != null
        search.text = ""
        reveal = name
        runGit(project, current, "Creating tag $name", GitCommand.TAG, parameters) {
            // Push only a tag that now exists.
            if (pushNext) {
                pushNext = false
                background(project, "Reading tag $name", { git(project, current, GitCommand.TAG, "--list", name) }) {
                    if (it.trim() == name) push(current, target!!, name) else load()
                }
            } else {
                load()
            }
        }
    }

    private fun push(current: GitRepository, target: GitRemote, name: String) =
        runGit(project, current, "Pushing tag $name", GitCommand.PUSH, listOf(target.name, "refs/tags/$name"), target) { load() }

    private fun push() {
        val current = repository ?: return
        val target = remote ?: return
        val tag = list.selectedValue ?: return
        if (confirm("Push Tag", "Push tag ${tag.name} to ${target.name}?")) push(current, target, tag.name)
    }

    private fun checkout() {
        val current = repository ?: return
        val tag = list.selectedValue ?: return
        GitBrancher.getInstance(project).checkout("refs/tags/${tag.name}", true, listOf(current), Runnable { load() })
    }

    private fun delete() {
        val current = repository ?: return
        val tag = list.selectedValue ?: return
        if (confirm("Delete Tag", "Delete the local tag ${tag.name}? The server keeps its copy.")) {
            runGit(project, current, "Deleting tag ${tag.name}", GitCommand.TAG, listOf("-d", tag.name)) { load() }
        }
    }

    private fun deleteOnServer() {
        val current = repository ?: return
        val target = remote ?: return
        val tag = list.selectedValue ?: return
        if (confirm("Delete Tag on Server", "Delete tag ${tag.name} on ${target.name}, for everyone?")) {
            runGit(project, current, "Deleting tag ${tag.name}", GitCommand.PUSH,
                listOf(target.name, "--delete", "refs/tags/${tag.name}"), target) { load() }
        }
    }

    private fun fetch() {
        val current = repository ?: return
        background(project, "Fetching", {
            GitFetchSupport.fetchSupport(project).fetchAllRemotes(listOf(current)).throwExceptionIfFailed()
        }) { load() }
    }

    private fun confirm(title: String, question: String) =
        Messages.showYesNoDialog(project, question, title, null) == Messages.YES
}

private class NewTagDialog(project: Project, refs: List<String>, private val remote: String?) : DialogWrapper(project) {
    private val nameField = JBTextField(30)
    private val refBox = ComboBox(refs.toTypedArray()).apply { isEditable = true }
    private val messageField = JBTextField()
    private val pushBox = JBCheckBox("Push to $remote").apply { isVisible = remote != null }

    val tagName get() = nameField.text.trim()
    val ref get() = (refBox.editor.item?.toString() ?: "").trim().ifEmpty { "HEAD" }
    val message get() = messageField.text.trim()
    val push get() = remote != null && pushBox.isSelected

    init {
        title = "New Tag"
        setOKButtonText("Create")
        init()
    }

    override fun createCenterPanel(): JComponent = FormBuilder.createFormBuilder()
        .addLabeledComponent("Name:", nameField)
        .addLabeledComponent("On branch or commit:", refBox)
        .addLabeledComponent("Message (optional):", messageField)
        .addComponent(pushBox)
        .panel

    override fun getPreferredFocusedComponent() = nameField

    override fun doValidate(): ValidationInfo? = when {
        tagName.isEmpty() -> ValidationInfo("Enter a name", nameField)
        tagName.startsWith("-") || tagName.any { it.isWhitespace() } -> ValidationInfo("No space, no leading dash", nameField)
        ref.startsWith("-") -> ValidationInfo("Not a branch or commit", refBox)
        else -> null
    }
}
