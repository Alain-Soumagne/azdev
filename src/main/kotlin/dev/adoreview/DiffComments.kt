package dev.adoreview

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
import com.intellij.openapi.actionSystem.ActionUpdateThread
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
import java.beans.PropertyChangeListener
import javax.swing.JComponent
import javax.swing.KeyStroke

private val PANE = Key.create<ReviewPane>("adoreview.diff.pane")
private val RIGHT_SIDE = Key.create<Boolean>("adoreview.diff.rightSide")

/** Opens the diff of one file in an editor tab, with the comments column on its right. */
fun openDiff(project: Project, review: Review, change: Change, threadId: Int? = null) {
    val manager = FileEditorManager.getInstance(project)
    manager.openFiles.filterIsInstance<ReviewFile>().firstOrNull { it.review === review && it.change == change }?.let {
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
    override fun getPolicy() = FileEditorPolicy.HIDE_DEFAULT_EDITOR
}

private class ReviewEditor(private val project: Project, private val file: ReviewFile) : UserDataHolderBase(), FileEditor {
    private val diffPanel = DiffManager.getInstance().createRequestPanel(project, this, null)
    private val pane = ReviewPane(project, file.review, file.change)
    private val splitter = OnePixelSplitter(false, "adoreview.comments.width", 0.76f)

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
        // Context actions appear in the diff toolbar (icon only) and in the right-click menu.
        val review = file.review
        val change = file.change
        request.putUserData(DiffUserDataKeys.CONTEXT_ACTIONS, listOf(
            action("Previous Comment", AllIcons.Actions.PreviousOccurence) { pane.step(-1) },
            action("Next Comment", AllIcons.Actions.NextOccurence) { pane.step(1) },
            action("Mark as Viewed and Open Next File", AllIcons.Actions.Checked) {
                review.setViewed(change, true)
                val files = review.changes.sortedBy { it.path }
                val at = files.indexOfFirst { it.path == change.path }
                val next = (files.drop(at + 1) + files.take(at + 1)).firstOrNull { !review.isViewed(it) }
                if (next == null) notify(project, "All ${files.size} files of !${review.pr.id} are viewed.")
                else {
                    openDiff(project, review, next)
                    FileEditorManager.getInstance(project).closeFile(file)
                }
            },
            *webActions("File ") { WebLinks.current().pullRequestFile(review.pr.repo, review.pr.id, change.path) },
            ToggleCommentsAction(pane),
        ))
        diffPanel.setRequest(request)
        splitter.firstComponent = diffPanel.component
        splitter.secondComponent = pane.component
        showThread()
    }

    fun showThread() {
        file.thread?.let(pane::show)
        file.thread = null
    }

    override fun getComponent(): JComponent = splitter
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
        val diff = viewer as? TwosideTextDiffViewer ?: return
        diff.editors.forEachIndexed { index, editor ->
            editor.putUserData(RIGHT_SIDE, index == 1)
            editor.putUserData(PANE, pane)
            // A local copy: the shortcuts of the registered action must not be changed.
            AddCommentAction().registerCustomShortcutSet(
                CustomShortcutSet(KeyStroke.getKeyStroke("alt shift C")), editor.contentComponent, viewer)
        }
        pane.attach(diff.editors, viewer)
    }
}

private class ToggleCommentsAction(private val pane: ReviewPane) :
    DumbAwareToggleAction("Show or Hide Comments", null, AllIcons.Actions.PreviewDetails) {

    override fun getActionUpdateThread() = ActionUpdateThread.EDT
    override fun isSelected(e: AnActionEvent) = pane.shown
    override fun setSelected(e: AnActionEvent, state: Boolean) { pane.shown = state }
}

/** Registered in plugin.xml so that it shows in the right-click menu of this plugin's diffs. */
class AddCommentAction : DumbAwareAction() {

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
        pane.startDraft(Anchor(rightSide, start + 1, end + 1,
            document.getLineEndOffset(end) - document.getLineStartOffset(end) + 1))
    }
}
