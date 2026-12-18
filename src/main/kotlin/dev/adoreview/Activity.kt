package dev.adoreview

import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

enum class ActivityKind(val label: String) { COMMIT("Commit"), COMMENT("Comment") }

/** One thing I did on the server: a commit I wrote, or a comment I published on a pull request. */
data class Activity(
    val time: Instant, val kind: ActivityKind, val repo: RepoRef, val reference: String, val text: String, val url: String,
) {
    fun day(zone: ZoneId = ZoneId.systemDefault()): LocalDate = time.atZone(zone).toLocalDate()
}

/** What was found, and how many places could not be read. */
data class ActivityResult(val items: List<Activity>, val failures: Int)

private fun instant(date: String) = runCatching { OffsetDateTime.parse(date).toInstant() }.getOrNull()

private fun firstLine(text: String) = text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()

private val log = com.intellij.openapi.diagnostic.Logger.getInstance("dev.adoreview.Activity")

/** Runs [work] on every item, several at a time: each worker owns one connection, so calls never queue behind each other. */
private fun <T> parallel(workers: List<AdoApi>, items: List<T>, work: (AdoApi, T) -> Unit) {
    if (items.isEmpty()) return
    val free = java.util.concurrent.LinkedBlockingQueue(workers)
    val pool = java.util.concurrent.Executors.newFixedThreadPool(workers.size)
    try {
        items.map { item ->
            pool.submit {
                val api = free.take()
                try { work(api, item) } finally { free.put(api) }
            }
        }.forEach { it.get() }
    } finally {
        pool.shutdownNow()
    }
}

/**
 * My commits and my published comments since [since], in every project of the collection, newest first.
 * [identities] are the names or e-mail addresses my commits may carry, as the server shows them.
 * A repository or pull request that cannot be read is counted, not fatal.
 * [projects] limits the search to those projects (all of them when null). [workers] are independent connections used in parallel; [progress] receives a short status and is also logged.
 */
fun AdoApi.myActivity(
    identities: Collection<String>, since: Instant, links: WebLinks = WebLinks.current(),
    workers: List<AdoApi> = listOf(this), projects: Collection<String>? = null, progress: (String) -> Unit = {},
): ActivityResult {
    val started = System.nanoTime()
    fun say(message: String) {
        log.info("My activity: $message (${(System.nanoTime() - started) / 1_000_000} ms)")
        progress(message)
    }
    val me = me()
    val found = java.util.concurrent.ConcurrentLinkedQueue<Activity>()
    val failures = java.util.concurrent.atomic.AtomicInteger()
    val names = (identities + me.name).map { it.trim() }.filter { it.isNotEmpty() }.distinctBy { it.lowercase() }

    say("listing repositories")
    val repos = call("GET", "$base/_apis/git/repositories").objects("value")
        .filter { it.get("isDisabled")?.asBoolean != true }
        .mapNotNull { r -> r.obj("project")?.str("name")?.let { RepoRef(it, r.str("name")) } }
        .filter { r -> projects == null || projects.any { it.equals(r.project, true) } }
    say("${repos.size} repositories, ${workers.size} connections; reading commits")

    val done = java.util.concurrent.atomic.AtomicInteger()
    parallel(workers, repos) { api, repo ->
        val seen = mutableSetOf<String>()
        for (who in names) {
            runCatching {
                api.call("GET", "${api.git(repo)}/commits?searchCriteria.author=${seg(who)}&searchCriteria.fromDate=$since&\$top=1000")
                    .objects("value").forEach {
                        val id = it.str("commitId")
                        val time = instant(it.obj("author")?.str("date").orEmpty()) ?: return@forEach
                        if (time >= since && seen.add(id))
                            found += Activity(time, ActivityKind.COMMIT, repo, id.take(8), firstLine(it.str("comment")), links.commit(repo, id))
                    }
            }.onFailure { failures.incrementAndGet(); log.warn("My activity: commits of $repo failed: ${it.message}") }
        }
        say("commits ${done.incrementAndGet()}/${repos.size} repositories")
    }

    val projects = repos.map { it.project }.distinct()
    val pulls = java.util.concurrent.ConcurrentLinkedQueue<PullRequest>()
    say("listing pull requests of ${projects.size} projects")
    parallel(workers, projects) { api, project ->
        runCatching { pulls += api.recentPullRequests(project, since).filter { p -> repos.any { it == p.repo } } }
            .onFailure { failures.incrementAndGet(); log.warn("My activity: pull requests of $project failed: ${it.message}") }
    }
    val total = pulls.size
    say("reading discussions of $total pull requests")
    val read = java.util.concurrent.atomic.AtomicInteger()
    parallel(workers, pulls.toList()) { api, p ->
        runCatching {
            api.threads(p).forEach { thread ->
                thread.comments.filter { it.authorId == me.id }.forEach {
                    val time = instant(it.date) ?: return@forEach
                    if (time >= since) found += Activity(time, ActivityKind.COMMENT, p.repo, "!${p.id}",
                        "${p.title}: ${firstLine(showMentions(it.content, emptyList()))}", links.discussion(p.repo, p.id, thread.id))
                }
            }
        }.onFailure { failures.incrementAndGet(); log.warn("My activity: discussions of ${p.repo} !${p.id} failed: ${it.message}") }
        val n = read.incrementAndGet()
        if (n % 10 == 0 || n == total) say("discussions $n/$total pull requests")
    }
    say("done: ${found.size} entries, ${failures.get()} failures")
    return ActivityResult(found.sortedByDescending { it.time }, failures.get())
}

/** Pull requests that may hold a recent comment: the active ones, and those opened or closed since [since]. */
internal fun AdoApi.recentPullRequests(project: String, since: Instant): List<PullRequest> {
    val all = mutableListOf<PullRequest>()
    var skip = 0
    while (skip < 1000) {
        val page = call("GET", "$base/${seg(project)}/_apis/git/pullrequests?searchCriteria.status=all&\$top=200&\$skip=$skip").objects("value")
        for (o in page) {
            val recent = listOf("creationDate", "closedDate").any { (instant(o.str(it)) ?: Instant.MIN) >= since }
            val name = o.obj("repository")?.str("name").orEmpty()
            if (name.isNotEmpty() && (o.str("status") == "active" || recent)) all += pullRequestOf(RepoRef(project, name), o)
        }
        if (page.size < 200) break
        skip += page.size
    }
    return all
}

private val DAY = DateTimeFormatter.ofPattern("EEEE d MMM", Locale.ENGLISH)
private val HOUR = DateTimeFormatter.ofPattern("HH:mm")

fun dayLabel(day: LocalDate): String = DAY.format(day)

fun hourLabel(item: Activity, zone: ZoneId = ZoneId.systemDefault()): String = HOUR.format(item.time.atZone(zone))

/** The entries as a short text to paste into a timesheet, grouped by day. */
fun activityText(items: List<Activity>, zone: ZoneId = ZoneId.systemDefault()): String =
    items.groupBy { it.day(zone) }.toSortedMap(compareByDescending { it }).entries.joinToString("\n\n") { (day, entries) ->
        dayLabel(day) + "\n" + entries.sortedBy { it.time }.joinToString("\n") {
            "${hourLabel(it, zone)}  ${it.kind.label}  ${it.repo}  ${it.reference}  ${it.text}"
        }
    }

fun activityCsv(items: List<Activity>, zone: ZoneId = ZoneId.systemDefault()): String {
    fun cell(s: String) = "\"" + s.replace("\"", "\"\"") + "\""
    return (listOf("date,time,type,project,repository,reference,text,link") + items.map {
        listOf(it.day(zone).toString(), hourLabel(it, zone), it.kind.label, it.repo.project, it.repo.repo, it.reference, it.text, it.url)
            .joinToString(",", transform = ::cell)
    }).joinToString("\n")
}
