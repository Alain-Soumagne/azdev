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

/**
 * My commits and my published comments since [since], in every project of the collection, newest first.
 * [identities] are the names or e-mail addresses my commits may carry, as the server shows them.
 * A repository or pull request that cannot be read is counted, not fatal.
 */
fun AdoApi.myActivity(identities: Collection<String>, since: Instant, links: WebLinks = WebLinks.current()): ActivityResult {
    val me = me()
    val found = mutableListOf<Activity>()
    var failures = 0
    val names = (identities + me.name).map { it.trim() }.filter { it.isNotEmpty() }.distinctBy { it.lowercase() }

    val repos = call("GET", "$base/_apis/git/repositories").objects("value")
        .filter { it.get("isDisabled")?.asBoolean != true }
        .mapNotNull { r -> r.obj("project")?.str("name")?.let { RepoRef(it, r.str("name")) } }

    for (repo in repos) {
        val seen = mutableSetOf<String>()
        for (who in names) {
            runCatching {
                call("GET", "${git(repo)}/commits?searchCriteria.author=${seg(who)}&searchCriteria.fromDate=$since&\$top=1000")
                    .objects("value").forEach {
                        val id = it.str("commitId")
                        val time = instant(it.obj("author")?.str("date").orEmpty()) ?: return@forEach
                        if (time >= since && seen.add(id))
                            found += Activity(time, ActivityKind.COMMIT, repo, id.take(8), firstLine(it.str("comment")), links.commit(repo, id))
                    }
            }.onFailure { failures++ }
        }
    }

    for (project in repos.map { it.project }.distinct()) {
        val pulls = runCatching { recentPullRequests(project, since) }.getOrElse { failures++; emptyList() }
        for (p in pulls) {
            runCatching {
                threads(p).forEach { thread ->
                    thread.comments.filter { it.authorId == me.id }.forEach {
                        val time = instant(it.date) ?: return@forEach
                        if (time >= since) found += Activity(time, ActivityKind.COMMENT, p.repo, "!${p.id}",
                            "${p.title}: ${firstLine(showMentions(it.content, emptyList()))}", links.discussion(p.repo, p.id, thread.id))
                    }
                }
            }.onFailure { failures++ }
        }
    }
    return ActivityResult(found.sortedByDescending { it.time }, failures)
}

/** Pull requests that may hold a recent comment: the active ones, and those opened or closed since [since]. */
private fun AdoApi.recentPullRequests(project: String, since: Instant): List<PullRequest> {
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
