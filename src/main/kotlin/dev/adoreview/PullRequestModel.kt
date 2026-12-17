package dev.adoreview

import com.intellij.openapi.project.Project

/** The pull request being reviewed, with everything loaded from the server. */
class Review(
    val project: Project,
    var pr: PullRequest,
    var iteration: Iteration,
    var changes: List<Change>,
    var threads: List<CommentThread>,
    /** When set, only what changed since this push is shown. */
    var since: Iteration? = null,
    /** The last push this user reviewed, when newer ones exist. */
    var reviewedBefore: Iteration? = null,
    var me: Person = Person("", ""),
) {
    private val listeners = mutableListOf<() -> Unit>()
    private val memory get() = ReviewStore.get(project).memory(pr)

    fun onChange(listener: () -> Unit): () -> Unit {
        listeners += listener
        return { listeners -= listener }
    }

    fun changed() = listeners.toList().forEach { it() }

    /** True when the diffs of [other] show the same code as these. */
    fun sameContent(other: Review) = iteration.sourceCommit == other.iteration.sourceCommit &&
            iteration.baseCommit == other.iteration.baseCommit && since?.sourceCommit == other.since?.sourceCommit

    /** Takes what a reload read, so that the tabs already open stay up to date. */
    fun absorb(other: Review) {
        pr = other.pr
        iteration = other.iteration
        since = other.since
        reviewedBefore = other.reviewedBefore
        me = other.me
        changes = other.changes
        threads = other.threads
        changed()
    }

    private fun saved() {
        ReviewStore.get(project).save(pr)
        changed()
    }

    /**
     * Runs a server write, then reloads the discussions and refreshes every view.
     * [done] means the write reached the server, [failed] that it did not.
     */
    fun update(title: String, done: () -> Unit = {}, failed: () -> Unit = {}, action: AdoApi.() -> Unit) {
        background(project, title, {
            val api = AdoApi.current()
            api.action()
            runCatching { api.threads(pr, iteration) }
        }, failed) { reloaded ->
            reloaded.onSuccess { threads = it }
                .onFailure { notify(project, "Saved, but the discussions could not be reloaded: ${it.message}") }
            done()
            changed()
        }
    }

    fun threadsOf(change: Change) = threads.filter {
        (it.filePath == change.path || it.filePath == change.originalPath) &&
                // The left side shows the last reviewed version then: lines of the base would be misplaced.
                (since == null || it.anchor?.rightSide != false)
    }

    // Viewed files

    private fun version(change: Change) = change.objectId.ifEmpty { iteration.sourceCommit }

    fun isViewed(change: Change) = memory.viewed[change.path] == version(change)

    fun setViewed(change: Change, viewed: Boolean) = setViewed(listOf(change), viewed)

    fun setViewed(changes: List<Change>, viewed: Boolean) {
        for (change in changes) {
            if (viewed) memory.viewed[change.path] = version(change) else memory.viewed.remove(change.path)
        }
        saved()
    }

    fun markReviewed() {
        memory.reviewedIteration = iteration.id
        memory.reviewedCommit = pr.sourceCommit.ifEmpty { iteration.sourceCommit }
        saved()
    }

    // Draft comments

    val drafts: List<Draft> get() = memory.drafts

    fun draftsOf(change: Change) = drafts.filter { it.path == change.path }

    fun addDraft(change: Change, anchor: Anchor, text: String) {
        memory.drafts += Draft(change.path, change.originalPath, change.trackingId, iteration.id,
            anchor.rightSide, anchor.startLine, anchor.endLine, anchor.endOffset, text)
        saved()
    }

    fun removeDraft(draft: Draft) {
        memory.drafts.removeIf { it === draft }
        saved()
    }

    /** Sends the drafts one by one; each leaves the list only once the server accepted it. */
    fun publish(which: List<Draft> = drafts.toList()) {
        if (which.isEmpty()) return
        val sent = mutableListOf<Draft>()
        fun forget() {
            memory.drafts.removeIf { d -> sent.any { it === d } }
            saved()
        }
        update("Publishing ${which.size} comment(s)", done = ::forget, failed = ::forget) {
            which.forEach { d ->
                createThread(pr, d.text, iteration.copy(id = d.iterationId),
                    Change(d.path, d.originalPath, "edit", d.trackingId), d.anchor)
                sent += d
            }
        }
    }

    /** People who can be mentioned: author, reviewers and whoever wrote in a discussion. */
    fun people(): List<Person> = (listOf(Person(pr.authorId, pr.author)) +
            pr.reviewers.map { Person(it.id, it.name) } +
            threads.flatMap { t -> t.comments.map { Person(it.authorId, it.author) } })
        .filter { it.id.isNotEmpty() && it.id != me.id }.distinctBy { it.id }.sortedBy { it.name }

    companion object {
        /** Reads the server: call from a background thread. */
        fun load(project: Project, pr: PullRequest, sinceMyReview: Boolean = false): Review {
            val api = AdoApi.current()
            val iterations = api.iterations(pr)
            val latest = iterations.last()
            val reviewed = ReviewStore.get(project).memory(pr).reviewedIteration
            val before = iterations.firstOrNull { it.id == reviewed && it.id < latest.id }
            val since = before.takeIf { sinceMyReview }
            return Review(project, pr, latest, api.changes(pr, latest, since?.id ?: 0), api.threads(pr, latest),
                since, before, api.me())
        }
    }
}

/** "@<id>" is how the server stores a mention. */
fun showMentions(text: String, people: List<Person>): String =
    people.fold(text) { out, p -> out.replace("@<${p.id}>", "@${p.name}", ignoreCase = true) }

fun storeMentions(text: String, people: List<Person>): String =
    people.sortedByDescending { it.name.length }.fold(text) { out, p -> out.replace("@${p.name}", "@<${p.id}>") }
