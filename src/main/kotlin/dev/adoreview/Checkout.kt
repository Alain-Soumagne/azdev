package dev.adoreview

import com.intellij.openapi.project.Project
import git4idea.branch.GitBrancher
import git4idea.fetch.GitFetchSupport
import git4idea.repo.GitRepository

fun repositoryOf(project: Project, repo: RepoRef): GitRepository? =
    Inbox.get(project).repositories[repo] ?: GitRemotes.detect(project)[repo]

/** Fetches, then switches to [branch], creating it from the remote when it does not exist locally. */
fun checkoutBranch(project: Project, repo: RepoRef, branch: String, done: () -> Unit = {}) {
    val repository = repositoryOf(project, repo)
    if (repository == null) {
        notify(project, "No local clone of $repo in this project.")
        return
    }
    background(project, "Fetching $repo", { GitFetchSupport.fetchSupport(project).fetchAllRemotes(listOf(repository)).throwExceptionIfFailed() }) {
        val brancher = GitBrancher.getInstance(project)
        val repositories = listOf(repository)
        if (repository.branches.findLocalBranch(branch) != null) {
            brancher.checkout(branch, false, repositories) { done() }
        } else {
            val remote = repository.branches.remoteBranches.firstOrNull { it.nameForRemoteOperations == branch }
            if (remote == null) notify(project, "$branch is not on the remote anymore.")
            else brancher.checkoutNewBranchStartingFrom(branch, remote.name, repositories) { done() }
        }
    }
}
