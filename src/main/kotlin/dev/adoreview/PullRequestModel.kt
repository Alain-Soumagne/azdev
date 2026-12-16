package dev.adoreview

import com.intellij.openapi.project.Project

/** The pull request being reviewed, with everything loaded from the server. */
class Review(
    private val project: Project,
    val pr: PullRequest,
    var iteration: Iteration,
    var changes: List<Change>,
    var threads: List<CommentThread>
) {
    private val listeners = mutableListOf<() -> Unit>()

    fun onChange(listener: () -> Unit): () -> Unit {
        listeners += listener
        return { listeners -= listener }
    }

    /** Runs a server write, then reloads the discussions and refreshes every view. */
    fun update(title: String, action: AdoApi.() -> Unit) {
        background(project, title, {
            val api = AdoApi.current()
            api.action()
            api.threads(pr, iteration)
        }) { fresh ->
            threads = fresh
            listeners.toList().forEach { it() }
        }
    }

    fun threadsOf(change: Change) = threads.filter { it.filePath == change.path || it.filePath == change.originalPath }

    companion object {
        fun load(project: Project, pr: PullRequest): Review {
            val api = AdoApi.current()
            val iteration = api.latestIteration(pr)
            return Review(project, pr, iteration, api.changes(pr, iteration), api.threads(pr, iteration))
        }
    }
}
