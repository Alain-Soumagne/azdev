package dev.adoreview

import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem

/** Opens a file of the open project, which may be on another branch than the pull request. */
fun openLocal(project: Project, repo: RepoRef, path: String, line: Int) {
    val repository = repositoryOf(project, repo) ?: return
    val file = LocalFileSystem.getInstance().refreshAndFindFileByPath(repository.root.path + path)
    if (file == null) notify(project, "$path does not exist in the local branch. Checkout the pull request branch first.")
    else OpenFileDescriptor(project, file, (line - 1).coerceAtLeast(0), 0).navigate(true)
}
