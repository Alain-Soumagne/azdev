package dev.adoreview

import com.intellij.openapi.project.Project
import git4idea.repo.GitRepository
import git4idea.repo.GitRepositoryManager
import java.net.URLDecoder

object GitRemotes {
    /**
     * Reads project and repository from a remote URL, SSH or HTTPS, for example
     * ssh://server:22/tfs/Collection/Project/_git/Repo. The default repository of a project has no
     * project segment (.../Collection/_git/Repo): project and repository then share their name.
     */
    fun parse(remoteUrl: String, collectionUrl: String): RepoRef? {
        val path = remoteUrl.trim().substringAfter("://").replace(':', '/')
        val parts = path.split('/').filter { it.isNotEmpty() }
        val marker = parts.indexOfLast { it == "_git" || it == "_ssh" }
        if (marker < 1 || marker == parts.lastIndex) return null
        val repo = decode(parts.last().removeSuffix(".git"))
        val previous = decode(parts[marker - 1])
        val collection = decode(collectionUrl.trimEnd('/').substringAfterLast('/'))
        return RepoRef(if (previous.equals(collection, true)) repo else previous, repo)
    }

    private fun decode(s: String) = URLDecoder.decode(s.replace("+", "%2B"), "UTF-8")

    fun detect(project: Project): Map<RepoRef, GitRepository> {
        val collection = AdoSettings.get().state.collectionUrl
        val found = linkedMapOf<RepoRef, GitRepository>()
        for (repository in GitRepositoryManager.getInstance(project).repositories) {
            for (remote in repository.remotes) {
                for (url in remote.urls) parse(url, collection)?.let { found.putIfAbsent(it, repository) }
            }
        }
        return found
    }
}
