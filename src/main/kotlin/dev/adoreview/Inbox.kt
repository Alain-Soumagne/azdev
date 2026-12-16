package dev.adoreview

import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.ide.BrowserUtil
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.util.concurrency.AppExecutorUtil
import git4idea.repo.GitRepository
import java.util.concurrent.TimeUnit

enum class Section(val title: String) {
    TO_REVIEW("Needs your review"), MINE("Yours"), OTHER("Others"), DRAFT("Drafts"),
    COMPLETED("Recently completed"), ABANDONED("Recently abandoned")
}

data class InboxItem(
    val pr: PullRequest,
    val section: Section,
    /** Open discussions, -1 when not loaded. */
    val openThreads: Int,
    /** The author pushed again after your review. */
    val updated: Boolean,
    val threads: List<CommentThread> = emptyList(),
    val ready: Boolean = false,
)

/** Where a pull request belongs for the user [me]. */
fun sectionOf(pr: PullRequest, me: String, updatedSinceReview: Boolean): Section {
    if (pr.authorId == me) return Section.MINE
    if (pr.isDraft) return Section.DRAFT
    val mine = pr.reviewers.firstOrNull { it.id == me }
    return if (updatedSinceReview || (mine != null && mine.vote == 0)) Section.TO_REVIEW else Section.OTHER
}

/** Comments written by others that were not there before, in discussions the user takes part in. */
fun newReplies(before: List<CommentThread>, after: List<CommentThread>, me: String, ownPr: Boolean): List<Comment> {
    val known = before.associate { t -> t.id to t.comments.map { it.id }.toSet() }
    return after.filter { t -> ownPr || t.comments.any { it.authorId == me } }
        .flatMap { t -> t.comments.filter { it.authorId != me && it.id !in known[t.id].orEmpty() } }
}

/** The active pull requests of the open project, refreshed in the background. */
@Service(Service.Level.PROJECT)
class Inbox(private val project: Project) : Disposable {
    var items: List<InboxItem> = emptyList()
        private set
    var repositories: Map<RepoRef, GitRepository> = emptyMap()
        private set
    var me = Person("", "")
        private set
    var loading = false
        private set
    var problem: String? = null
        private set

    /** Set by the tool window, to show a pull request picked in a notification. */
    var onShow: ((PullRequest) -> Unit)? = null

    private val listeners = mutableListOf<() -> Unit>()
    private var loaded = false
    private var lastRun = 0L
    private var again = false

    /** The repositories the last load looked at. */
    @Volatile private var attempted: Set<RepoRef> = emptySet()
    private val timer = AppExecutorUtil.getAppScheduledExecutorService().scheduleWithFixedDelay({
        val minutes = AdoSettings.get().state.refreshMinutes
        if (minutes > 0 && loaded && System.currentTimeMillis() - lastRun >= minutes * 60_000L) {
            ApplicationManager.getApplication().invokeLater({ if (!project.isDisposed) refresh(quiet = true) },
                ModalityState.any())
        }
    }, 30, 30, TimeUnit.SECONDS)

    init {
        onRepositoriesChanged(project, this) { if (GitRemotes.detect(project).keys != attempted) refresh() }
    }

    /** Returns what stops the listening. */
    fun onChange(listener: () -> Unit): () -> Unit {
        listeners += listener
        return { listeners -= listener }
    }

    private fun changed() = listeners.toList().forEach { it() }

    override fun dispose() { timer.cancel(false) }

    private class Loaded(
        val repositories: Map<RepoRef, GitRepository>, val me: Person, val items: List<InboxItem>, val errors: List<String>,
    )

    /** [quiet] is for the timer: no progress bar noise and errors are not repeated as notifications. */
    fun refresh(quiet: Boolean = false) {
        if (loading) {
            again = again || !quiet
            return
        }
        loading = true
        lastRun = System.currentTimeMillis()
        if (!quiet) changed()
        ApplicationManager.getApplication().executeOnPooledThread {
            val result = runCatching { load() }
            ApplicationManager.getApplication().invokeLater({
                if (project.isDisposed) return@invokeLater
                loading = false
                loaded = true
                result.onSuccess { apply(it, quiet) }.onFailure { error ->
                    problem = error.message ?: error.javaClass.simpleName
                    if (!quiet) notify(project, "Loading pull requests: $problem", NotificationType.ERROR)
                }
                changed()
                if (again) {
                    again = false
                    refresh()
                }
            }, ModalityState.any())
        }
    }

    private fun load(): Loaded {
        val found = GitRemotes.detect(project)
        attempted = found.keys.toSet()
        if (found.isEmpty()) return Loaded(found, me, emptyList(), emptyList())
        val api = AdoApi.current(background = true)
        val who = api.me()
        val store = ReviewStore.get(project)
        val errors = mutableListOf<String>()
        val prs = found.keys.flatMap { repo ->
            runCatching { api.activePullRequests(repo) }.getOrElse { errors += "$repo: ${it.message}"; emptyList() }
        }.sortedByDescending { it.id }
        val items = prs.mapIndexed { index, pr ->
            val seen = store.memory(pr).reviewedCommit
            val updated = seen.isNotEmpty() && pr.sourceCommit.isNotEmpty() && seen != pr.sourceCommit
            // One request per pull request: keep it to the most recent ones.
            val threads = if (index < 60) runCatching { api.threads(pr) }.getOrNull() else null
            // Ready to merge: every required TFS condition is met.
            val ready = !pr.isDraft && index < 60 && runCatching {
                readiness(pr, api.policyChecks(pr)).none { it.blocking && it.ok != true }
            }.getOrDefault(false)
            InboxItem(pr, sectionOf(pr, who.id, updated), threads?.count { !it.isResolved } ?: -1, updated, threads.orEmpty(), ready)
        }
        if (errors.isEmpty()) store.purge(found.keys, prs)
        return Loaded(found, who, items, errors)
    }

    private fun apply(result: Loaded, quiet: Boolean) {
        val before = items.associateBy { it.pr.repo to it.pr.id }
        val first = before.isEmpty()
        repositories = result.repositories
        me = result.me
        problem = result.errors.firstOrNull()
        if (!quiet) result.errors.forEach { notify(project, it, NotificationType.ERROR) }
        // A repository that failed keeps its pull requests on screen.
        if (result.errors.isNotEmpty() && result.items.isEmpty()) return
        items = result.items.sortedWith(compareBy<InboxItem> { it.section }.thenByDescending { it.pr.id })
        if (first) return
        for (item in items) {
            val old = before[item.pr.repo to item.pr.id]
            // Taking my own vote back puts it in this section again: that is no news.
            val unvoted = old != null && old.pr.sourceCommit == item.pr.sourceCommit &&
                    old.pr.reviewers.any { it.id == me.id && it.vote != 0 }
            if (item.section == Section.TO_REVIEW && old?.section != Section.TO_REVIEW && !unvoted) {
                announce(item.pr, if (item.updated) "New changes to review" else "New pull request to review",
                    "!${item.pr.id} ${item.pr.title} (${item.pr.author})")
            }
            if (old != null) {
                val replies = newReplies(old.threads, item.threads, me.id, item.pr.authorId == me.id)
                if (replies.isNotEmpty()) announce(item.pr,
                    if (replies.size == 1) "${replies[0].author} replied" else "${replies.size} new comments",
                    "!${item.pr.id} ${item.pr.title}")
            }
        }
    }

    private fun announce(pr: PullRequest, title: String, text: String) {
        NotificationGroupManager.getInstance().getNotificationGroup("Azure DevOps Server Review")
            .createNotification(title, text, NotificationType.INFORMATION)
            .addAction(NotificationAction.createSimpleExpiring("Show") {
                ToolWindowManager.getInstance(project).getToolWindow("Azure PRs")?.activate { onShow?.invoke(pr) }
            })
            .addAction(NotificationAction.createSimple("Open in TFS") {
                BrowserUtil.browse(WebLinks.current().pullRequest(pr.repo, pr.id))
            })
            .notify(project)
    }

    companion object {
        fun get(project: Project): Inbox = project.service()
    }
}
