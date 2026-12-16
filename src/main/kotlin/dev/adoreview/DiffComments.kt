package dev.adoreview

import com.intellij.diff.DiffContentFactory
import com.intellij.diff.DiffContext
import com.intellij.diff.DiffDialogHints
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
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.colors.EditorColors
import com.intellij.openapi.editor.markup.GutterIconRenderer
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.Key
import javax.swing.KeyStroke

private class DiffTarget(val review: Review, val change: Change)

private val TARGET = Key.create<DiffTarget>("adoreview.diff.target")
private val RIGHT_SIDE = Key.create<Boolean>("adoreview.diff.rightSide")

fun openDiff(project: Project, review: Review, change: Change) {
    background(project, "Loading ${change.path}", {
        val api = AdoApi.current()
        val type = change.type.lowercase()
        val left = if (type == "add") "" else api.fileContent(review.pr.repo, change.originalPath, review.iteration.baseCommit)
        val right = if ("delete" in type) "" else api.fileContent(review.pr.repo, change.path, review.iteration.sourceCommit)
        left to right
    }) { (left, right) ->
        if (left == null || right == null) {
            notify(project, "${change.path} is a binary file: no diff.")
            return@background
        }
        val fileType = FileTypeManager.getInstance().getFileTypeByFileName(change.path.substringAfterLast('/'))
        val factory = DiffContentFactory.getInstance()
        val request = SimpleDiffRequest(
            "PR ${review.pr.id}: ${change.path}",
            factory.create(project, left, fileType), factory.create(project, right, fileType),
            review.pr.targetBranch, review.pr.sourceBranch
        )
        request.putUserData(TARGET, DiffTarget(review, change))
        // Comments are anchored to one side of the file, so always show both sides.
        request.putUserData(DiffUserDataKeysEx.FORCE_DIFF_TOOL, SimpleDiffTool.INSTANCE)
        request.putUserData(DiffUserDataKeys.FORCE_READ_ONLY, true)
        request.putUserData(DiffUserDataKeys.CONTEXT_ACTIONS, listOf(AddCommentAction(project, DiffTarget(review, change))))
        DiffManager.getInstance().showDiff(project, request, DiffDialogHints.FRAME)
    }
}

/** Adds the "comment on lines" action and the discussion markers to diffs opened by this plugin. */
class CommentDiffExtension : DiffExtension() {
    override fun onViewerCreated(viewer: FrameDiffTool.DiffViewer, context: DiffContext, request: DiffRequest) {
        val target = request.getUserData(TARGET) ?: return
        val diff = viewer as? TwosideTextDiffViewer ?: return
        val project = context.project ?: return
        val addComment = request.getUserData(DiffUserDataKeys.CONTEXT_ACTIONS)?.firstOrNull { it is AddCommentAction }
        diff.editors.forEachIndexed { index, editor ->
            val rightSide = index == 1
            editor.putUserData(RIGHT_SIDE, rightSide)
            addComment?.registerCustomShortcutSet(
                CustomShortcutSet(KeyStroke.getKeyStroke("alt shift C")), editor.contentComponent, viewer)
            val marks = mutableListOf<RangeHighlighter>()
            fun paint() {
                marks.forEach { if (!editor.isDisposed) editor.markupModel.removeHighlighter(it) }
                marks.clear()
                if (editor.isDisposed) return
                val path = if (rightSide) target.change.path else target.change.originalPath
                target.review.threads
                    .filter { it.filePath == path && it.anchor?.rightSide == rightSide }
                    .forEach { thread -> mark(project, target.review, editor, thread)?.let { marks += it } }
            }
            paint()
            val stop = target.review.onChange(::paint)
            Disposer.register(viewer) { stop() }
        }
    }

    private fun mark(project: Project, review: Review, editor: Editor, thread: CommentThread): RangeHighlighter? {
        val anchor = thread.anchor ?: return null
        val document = editor.document
        val first = anchor.startLine - 1
        if (first < 0 || first >= document.lineCount) return null
        val last = (anchor.endLine - 1).coerceIn(first, document.lineCount - 1)
        val h = editor.markupModel.addRangeHighlighter(
            EditorColors.SEARCH_RESULT_ATTRIBUTES.takeIf { !thread.isResolved },
            document.getLineStartOffset(first), document.getLineEndOffset(last),
            HighlighterLayer.SELECTION - 1, com.intellij.openapi.editor.markup.HighlighterTargetArea.LINES_IN_RANGE
        )
        h.gutterIconRenderer = object : GutterIconRenderer() {
            override fun getIcon() = if (thread.isResolved) AllIcons.General.InspectionsOK else AllIcons.General.Balloon
            override fun getTooltipText() = thread.render().take(600)
            override fun getClickAction() = DumbAwareAction.create { ThreadDialog(project, review, thread).show() }
            override fun isNavigateAction() = true
            override fun equals(other: Any?) = other === this
            override fun hashCode() = thread.id
        }
        return h
    }
}

private class AddCommentAction(private val project: Project, private val target: DiffTarget) :
    DumbAwareAction("Add PR Comment (Alt+Shift+C)", "Comment the current line or the selected lines", AllIcons.General.Balloon) {

    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = e.getData(CommonDataKeys.EDITOR)?.getUserData(RIGHT_SIDE) != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return
        val rightSide = editor.getUserData(RIGHT_SIDE) ?: return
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
        val anchor = Anchor(rightSide, start + 1, end + 1, document.getLineEndOffset(end) - document.getLineStartOffset(end) + 1)
        val lines = if (start == end) "line ${start + 1}" else "lines ${start + 1}-${end + 1}"
        val text = askText(project, "Comment on $lines") ?: return
        target.review.update("Posting comment") {
            createThread(target.review.pr, text, target.review.iteration, target.change, anchor)
        }
    }
}
