package dev.adoreview

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem

/** Writes a suggested change into the local file, when it still matches what was reviewed. */
fun applyToLocal(project: Project, review: Review, change: Change, anchor: Anchor, replacement: String) {
    val pr = review.pr
    val repository = repositoryOf(project, pr.repo)
    if (repository == null || repository.currentBranchName != pr.sourceBranch) {
        notify(project, "Checkout ${pr.sourceBranch} first, then apply the suggestion.")
        return
    }
    background(project, "Applying suggestion", {
        AdoApi.current().fileContent(pr.repo, change.path, review.iteration.sourceCommit)
            ?: throw AdoException("${change.path} is not a text file.")
    }) { reviewed ->
        val file = LocalFileSystem.getInstance().refreshAndFindFileByPath(repository.root.path + change.path)
        val document = file?.let { FileDocumentManager.getInstance().getDocument(it) }
        if (document == null || !document.isWritable) {
            notify(project, "${change.path} cannot be edited in the local branch.")
            return@background
        }
        val result = applySuggestion(document.text, reviewed, anchor.startLine, anchor.endLine, replacement)
        if (result == null) {
            notify(project, "These lines changed locally since the comment: apply the suggestion by hand.")
        } else {
            WriteCommandAction.runWriteCommandAction(project, "Apply Suggestion", null, { document.setText(result) })
            openLocal(project, pr.repo, change.path, anchor.startLine)
            notify(project, "Suggestion applied. Review it, then commit and push.")
        }
    }
}
