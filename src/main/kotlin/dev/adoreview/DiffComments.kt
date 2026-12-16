package dev.adoreview

import com.intellij.openapi.ui.Messages
import com.intellij.diff.DiffContentFactory
import com.intellij.diff.DiffContext
import com.intellij.diff.DiffExtension
import com.intellij.diff.DiffManager
import com.intellij.diff.FrameDiffTool
import com.intellij.diff.requests.DiffRequest
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.diff.tools.simple.SimpleDiffTool
import com.intellij.diff.tools.util.side.TwosideTextDiffViewer
import com.intellij.diff.util.DiffUserDataKeys
import com.intellij.diff.util.DiffUserDataKeysEx
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.PlatformCoreDataKeys
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.CustomShortcutSet
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.DumbAwareToggleAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.LightVirtualFile
import com.intellij.ui.OnePixelSplitter
import java.awt.BorderLayout
import java.beans.PropertyChangeListener
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JPanel

private val PANE = Key.create<ReviewPane>("adoreview.diff.pane")
private val RIGHT_SIDE = Key.create<Boolean>("adoreview.diff.rightSide")
private val PANE_OWNER = Key.create<ReviewEditor>("adoreview.diff.owner")

/** Opens the diff of one file in an editor tab, with the comments column on its right. */
fun openDiff(project: Project, review: Review, change: Change, threadId: Int? = null) {
    val manager = FileEditorManager.getInstance(project)
    val open = manager.openFiles.filterIsInstance<ReviewFile>().filter {
        it.review.pr.repo == review.pr.repo && it.review.pr.id == review.pr.id && it.change.path == change.path
    }
    val (current, stale) = open.partition { it.review === review && it.change == change }
    stale.filterNot(manager::hasUnsentText).forEach(manager::closeFile)
    current.firstOrNull()?.let {
        it.thread = threadId
        manager.openFile(it, true).filterIsInstance<ReviewEditor>().firstOrNull()?.showThread()
        return
    }
    background(project, "Loading ${change.path}", {
        val api = AdoApi.current()
        val type = change.type.lowercase()
        // Since the last review, a file added by the pull request may already have existed then.
        val before = review.since
        val left = when {
            before != null -> runCatching { api.fileContent(review.pr.repo, change.originalPath, before.sourceCommit) }
                .getOrElse { if ("add" in type) "" else throw it }
            type == "add" -> ""
            else -> api.fileContent(review.pr.repo, change.originalPath, review.iteration.baseCommit)
        }
        val right = if ("delete" in type) "" else api.fileContent(review.pr.repo, change.path, review.iteration.sourceCommit)
        left to right
    }) { (left, right) ->
        if (left == null || right == null) {
            notify(project, "${change.path} is a binary file: no diff.")
            return@background
        }
        manager.openFile(ReviewFile(review, change, left, right).also { it.thread = threadId }, true)
    }
}

private fun FileEditorManager.hasUnsentText(file: ReviewFile) =
    getEditors(file).filterIsInstance<ReviewEditor>().any { it.hasUnsentText }

/** After new code arrived, reopens the diffs that still show the old one. */
fun refreshTabs(project: Project, review: Review) {
    val manager = FileEditorManager.getInstance(project)
    var kept = false
    manager.openFiles.filterIsInstance<ReviewFile>()
        .filter { it.review !== review && it.review.pr.repo == review.pr.repo && it.review.pr.id == review.pr.id }
        .forEach { file ->
            if (manager.hasUnsentText(file)) {
                kept = true
                return@forEach
            }
            val selected = file in manager.selectedFiles
            manager.closeFile(file)
            if (selected) review.changes.firstOrNull { it.path == file.change.path }?.let { openDiff(project, review, it) }
        }
    if (kept) notify(project, "!${review.pr.id} changed. Finish your comment, then open the file again to see the new code.")
}

private fun closeTabs(project: Project, pr: PullRequest) {
    val manager = FileEditorManager.getInstance(project)
    manager.openFiles.filterIsInstance<ReviewFile>()
        .filter { it.review.pr.repo == pr.repo && it.review.pr.id == pr.id }
        .forEach(manager::closeFile)
}

/** Once the last file of a pull request is viewed, its diffs close. */
fun closeIfAllViewed(project: Project, review: Review): Boolean {
    if (review.changes.isEmpty() || !review.changes.all(review::isViewed)) return false
    closeTabs(project, review.pr)
    notify(project, "All ${review.changes.size} files of !${review.pr.id} are viewed.")
    return true
}

/** The virtual file behind a review tab. */
class ReviewFile(val review: Review, val change: Change, val left: String, val right: String) :
    LightVirtualFile("PR ${review.pr.id} - ${change.path.substringAfterLast('/')}") {
    /** Discussion to show when the tab opens. */
    var thread: Int? = null

    init { isWritable = false }
}

class ReviewEditorProvider : FileEditorProvider, DumbAware {
    override fun accept(project: Project, file: VirtualFile) = file is ReviewFile
    override fun createEditor(project: Project, file: VirtualFile): FileEditor = ReviewEditor(project, file as ReviewFile)
    override fun getEditorTypeId() = "adoreview.diff"
    // A review of a .md file must not be taken over by the Markdown editor.
    override fun getPolicy() = FileEditorPolicy.HIDE_OTHER_EDITORS
}

private class ReviewEditor(private val project: Project, private val file: ReviewFile) : UserDataHolderBase(), FileEditor {
    private val diffPanel = DiffManager.getInstance().createRequestPanel(project, this, null)
    private val pane = ReviewPane(project, file.review, file.change)
    private val splitter = OnePixelSplitter(false, "adoreview.comments.width", 0.76f)
    private val component = JPanel(BorderLayout())

    init {
        Disposer.register(this, pane)
        val fileType = FileTypeManager.getInstance().getFileTypeByFileName(file.change.path.substringAfterLast('/'))
        val factory = DiffContentFactory.getInstance()
        val request = SimpleDiffRequest(
            "PR ${file.review.pr.id}: ${file.change.path}",
            factory.create(project, file.left, fileType), factory.create(project, file.right, fileType),
            if (file.review.since != null) "Your last review" else file.review.pr.targetBranch, file.review.pr.sourceBranch
        )
        request.putUserData(PANE, pane)
        // Comments are anchored to one side of the file, so always show both sides.
        request.putUserData(DiffUserDataKeysEx.FORCE_DIFF_TOOL, SimpleDiffTool.INSTANCE)
        request.putUserData(DiffUserDataKeys.FORCE_READ_ONLY, true)
        request.putUserData(PANE_OWNER, this)
        // These shortcuts apply to the whole tab and win over the IDE ones there; the keymap can change them.
        fun bound(id: String, action: AnAction) = action.also {
            val keys = ActionManager.getInstance().getAction(id)?.shortcutSet ?: CustomShortcutSet.EMPTY
            it.registerCustomShortcutSet(keys, splitter, this)
        }
        bound("adoreview.AddComment", AddCommentAction())
        bound("adoreview.CommentWithCode", CommentWithCodeAction())
        val review = file.review
        // Context actions appear in the diff toolbar (icon only) and in the right-click menu.
        request.putUserData(DiffUserDataKeys.CONTEXT_ACTIONS, listOf(
            bound("adoreview.PreviousComment", PreviousCommentAction()),
            bound("adoreview.NextComment", NextCommentAction()),
            bound("adoreview.MarkViewed", MarkViewedAction()),
            *webActions("File ") { WebLinks.current().pullRequestFile(review.pr.repo, review.pr.id, file.change.path) },
        ))
        // The toggle sits at the top right, outside the column so that it stays when the column is hidden.
        val toggle = bound("adoreview.ToggleComments", ToggleCommentsAction())
        val bar = ActionManager.getInstance().createActionToolbar("AdoReview.Diff", DefaultActionGroup(toggle), false)
        bar.targetComponent = splitter
        component.add(splitter, BorderLayout.CENTER)
        component.add(bar.component, BorderLayout.EAST)
        diffPanel.setRequest(request)
        splitter.firstComponent = diffPanel.component
        splitter.secondComponent = pane.component
        showThread()
    }

    fun showThread() {
        file.thread?.let(pane::show)
        file.thread = null
    }

    fun step(direction: Int) = pane.step(direction)

    val hasUnsentText get() = pane.hasUnsentText()

    var commentsShown: Boolean
        get() = pane.shown
        set(value) { pane.shown = value }

    fun viewedAndNext() {
        val review = file.review
        val change = file.change
        if (pane.hasUnsentText() && Messages.showYesNoDialog(project,
                "You have an unsent comment on this file. It is lost if you leave it.", "Mark Viewed and Next",
                "Leave Anyway", "Keep Writing", Messages.getWarningIcon()) != Messages.YES) return
        review.setViewed(change, true)
        if (closeIfAllViewed(project, review)) return
        val files = review.changes.sortedBy { it.path }
        val at = files.indexOfFirst { it.path == change.path }
        val next = (files.drop(at + 1) + files.take(at + 1)).firstOrNull { !review.isViewed(it) } ?: return
        openDiff(project, review, next)
        FileEditorManager.getInstance(project).closeFile(file)
    }

    override fun getComponent(): JComponent = component
    override fun getPreferredFocusedComponent() = diffPanel.preferredFocusedComponent
    override fun getName() = "Pull request diff"
    override fun getFile(): VirtualFile = file
    override fun setState(state: FileEditorState) {}
    override fun isModified() = false
    override fun isValid() = true
    override fun addPropertyChangeListener(listener: PropertyChangeListener) {}
    override fun removePropertyChangeListener(listener: PropertyChangeListener) {}
    override fun dispose() {}
}

/** Connects the editors of this plugin's diffs to their comments column. */
class CommentDiffExtension : DiffExtension() {
    override fun onViewerCreated(viewer: FrameDiffTool.DiffViewer, context: DiffContext, request: DiffRequest) {
        val pane = request.getUserData(PANE) ?: return
        val owner = request.getUserData(PANE_OWNER)
        val diff = viewer as? TwosideTextDiffViewer ?: return
        diff.editors.forEachIndexed { index, editor ->
            editor.putUserData(RIGHT_SIDE, index == 1)
            editor.putUserData(PANE, pane)
            editor.putUserData(PANE_OWNER, owner)
        }
        pane.attach(diff.editors, viewer)
    }
}

private fun diffOf(e: AnActionEvent): ReviewEditor? =
    e.getData(CommonDataKeys.EDITOR)?.getUserData(PANE_OWNER)
        ?: e.getData(PlatformCoreDataKeys.FILE_EDITOR) as? ReviewEditor

/** An action on the file diff of a pull request, disabled everywhere else so its shortcut stays free. */
abstract class ReviewDiffAction(text: String, icon: Icon) : DumbAwareAction(text, null, icon) {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT
    override fun update(e: AnActionEvent) { e.presentation.isEnabled = diffOf(e) != null }
    override fun actionPerformed(e: AnActionEvent) { diffOf(e)?.let(::perform) }
    protected abstract fun perform(editor: Any)
}

class MarkViewedAction : ReviewDiffAction("Mark as Viewed and Open Next File", AllIcons.Actions.Checked) {
    override fun perform(editor: Any) = (editor as ReviewEditor).viewedAndNext()
}

class PreviousCommentAction : ReviewDiffAction("Previous Comment", AllIcons.Actions.PreviousOccurence) {
    override fun perform(editor: Any) = (editor as ReviewEditor).step(-1)
}

class NextCommentAction : ReviewDiffAction("Next Comment", AllIcons.Actions.NextOccurence) {
    override fun perform(editor: Any) = (editor as ReviewEditor).step(1)
}

class ToggleCommentsAction : DumbAwareToggleAction("Show or Hide Comments", null, AllIcons.Actions.PreviewDetails) {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT
    override fun update(e: AnActionEvent) {
        super.update(e)
        e.presentation.isEnabled = diffOf(e) != null
    }
    override fun isSelected(e: AnActionEvent) = diffOf(e)?.commentsShown == true
    override fun setSelected(e: AnActionEvent, state: Boolean) { diffOf(e)?.commentsShown = state }
}

/** Registered in plugin.xml so that it shows in the right-click menu of this plugin's diffs. */
open class AddCommentAction : DumbAwareAction() {

    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        val commentable = e.getData(CommonDataKeys.EDITOR)?.getUserData(PANE) != null
        e.presentation.isEnabled = commentable
        // Stays out of the menus of every other diff.
        if (e.isFromContextMenu) e.presentation.isVisible = commentable
    }

    override fun actionPerformed(e: AnActionEvent) {
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return
        val rightSide = editor.getUserData(RIGHT_SIDE) ?: return
        val pane = editor.getUserData(PANE) ?: return
        val document = editor.document
        if (document.lineCount == 0) return
        val selection = editor.selectionModel
        val start: Int
        var end: Int
        if (selection.hasSelection()) {
            start = document.getLineNumber(selection.selectionStart)
            end = document.getLineNumber(selection.selectionEnd)
            // A selection ending at column 0 does not include that line.
            if (end > start && selection.selectionEnd == document.getLineStartOffset(end)) end--
        } else {
            start = editor.caretModel.logicalPosition.line.coerceAtMost(document.lineCount - 1)
            end = start
        }
        selection.removeSelection()
        val anchor = Anchor(rightSide, start + 1, end + 1,
            document.getLineEndOffset(end) - document.getLineStartOffset(end) + 1)
        pane.startDraft(anchor, prefill(pane, anchor))
    }

    protected open fun prefill(pane: ReviewPane, anchor: Anchor) = ""
}


/** A comment that starts with the selected lines, to correct them. */
class CommentWithCodeAction : AddCommentAction() {
    override fun prefill(pane: ReviewPane, anchor: Anchor): String {
        val code = pane.codeAt(anchor) ?: return ""
        // Only the new version of a file can take a suggestion.
        return if (anchor.rightSide) suggestionBlock(code) else codeBlock(code)
    }
}
