package dev.adoreview

import java.net.URLEncoder
import com.google.gson.JsonArray
import com.google.gson.JsonObject

// Work items, pipeline runs and deployment approvals.

data class TimelineRecord(
    val id: String, val parentId: String, val type: String, val name: String, val state: String,
    val result: String, val order: Int, val logId: Int,
) {
    val status get() = result.ifEmpty { state }
}

data class FailedTest(val name: String, val error: String)

data class TestSummary(val total: Int, val passed: Int, val failed: List<FailedTest>)

/** A classic release waiting for someone. */
data class ReleaseApproval(val id: Int, val release: String, val stage: String, val approver: String)

/** Name of the branch started from a work item. */
fun branchNameFor(item: WorkItem): String {
    val slug = item.title.lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), "-").take(50).trim('-')
    return "feature/${item.id}" + if (slug.isEmpty()) "" else "-$slug"
}

/** "#12" makes the server link the commit to the work item. */
fun commitMessageFor(item: WorkItem) = "#${item.id} ${item.title}"

/** Approval gates of a run that nobody has answered yet. */
fun pendingApprovals(records: List<TimelineRecord>): List<TimelineRecord> =
    records.filter { it.type == "Checkpoint.Approval" && it.state != "completed" }

private fun AdoApi.project(name: String) = "$base/${seg(name)}/_apis"

/** Open work items assigned to the signed-in user, most recently changed first. */
fun AdoApi.myWorkItems(project: String): List<WorkItem> {
    val query = "SELECT [System.Id] FROM WorkItems WHERE [System.TeamProject] = @project " +
            "AND [System.AssignedTo] = @Me AND [System.State] NOT IN ('Closed', 'Done', 'Removed') " +
            "ORDER BY [System.ChangedDate] DESC"
    val ids = call("POST", "${project(project)}/wit/wiql?\$top=200", json("query" to query))
        .objects("workItems").map { it.int("id") }.take(200)
    val byId = workItemsById(ids).associateBy { it.id }
    // A custom process names its final states as it likes: their category says they are over.
    val over = byId.values.map { it.type }.distinct().associateWith { finalStates(project, it) }
    return ids.mapNotNull(byId::get).filter { it.state !in over[it.type].orEmpty() }
}

private fun AdoApi.finalStates(project: String, type: String): Set<String> = runCatching {
    val name = URLEncoder.encode(type, "UTF-8").replace("+", "%20")
    call("GET", "${project(project)}/wit/workitemtypes/$name/states").objects("value")
        .filter { it.str("category") in setOf("Completed", "Removed") }.map { it.str("name") }.toSet()
}.getOrDefault(emptySet())

fun AdoApi.linkWorkItem(p: PullRequest, id: Int) {
    val link = json(
        "rel" to "ArtifactLink", "url" to "vstfs:///Git/PullRequestId/${p.projectId}%2F${p.repoId}%2F${p.id}",
    ).apply { add("attributes", json("name" to "Pull Request")) }
    val operation = json("op" to "add", "path" to "/relations/-").apply { add("value", link) }
    call("PATCH", "$base/_apis/wit/workitems/$id", JsonArray().apply { add(operation) })
}

fun AdoApi.recentBuilds(project: String): List<Build> =
    call("GET", "${project(project)}/build/builds?queryOrder=queueTimeDescending&\$top=50").objects("value").map(::toBuild)

fun AdoApi.timeline(project: String, buildId: Int): List<TimelineRecord> =
    call("GET", "${project(project)}/build/builds/$buildId/timeline").objects("records").map {
        TimelineRecord(it.str("id"), it.str("parentId"), it.str("type"), it.str("name"), it.str("state"),
            it.str("result"), it.int("order"), it.obj("log")?.int("id") ?: 0)
    }

fun AdoApi.buildLog(project: String, buildId: Int, logId: Int): String =
    call("GET", "${project(project)}/build/builds/$buildId/logs/$logId")
        .get("value")?.takeIf { it.isJsonArray }?.asJsonArray?.joinToString("\n") { it.asString }.orEmpty()

fun AdoApi.testSummary(project: String, buildId: Int): TestSummary {
    val runs = call("GET", "${project(project)}/test/runs?buildUri=${seg("vstfs:///Build/Build/$buildId")}&includeRunDetails=true")
        .objects("value")
    val failed = runs.filter { it.int("totalTests") > it.int("passedTests") }.flatMap { run ->
        call("GET", "${project(project)}/test/Runs/${run.int("id")}/results?outcomes=Failed&\$top=50").objects("value").map {
            FailedTest(it.str("testCaseTitle").ifEmpty { it.str("automatedTestName") }, it.str("errorMessage"))
        }
    }
    return TestSummary(runs.sumOf { it.int("totalTests") }, runs.sumOf { it.int("passedTests") }, failed)
}

/** A new run of the same pipeline on the same branch. */
fun AdoApi.runAgain(build: Build) {
    call("POST", "${project(build.project)}/build/builds", JsonObject().apply {
        add("definition", json("id" to build.definitionId))
        addProperty("sourceBranch", build.branch)
    })
}

fun AdoApi.retryFailed(build: Build) {
    call("PATCH", "${project(build.project)}/build/builds/${build.id}?retry=true", JsonObject())
}

fun AdoApi.cancelRun(build: Build) {
    call("PATCH", "${project(build.project)}/build/builds/${build.id}", json("status" to "cancelling"))
}

fun AdoApi.answerApproval(project: String, approvalId: String, approve: Boolean, comment: String) {
    val answer = json("approvalId" to approvalId, "status" to if (approve) "approved" else "rejected", "comment" to comment)
    call("PATCH", "${project(project)}/pipelines/approvals", JsonArray().apply { add(answer) })
}

fun AdoApi.releaseApprovals(project: String): List<ReleaseApproval> =
    call("GET", "${project(project)}/release/approvals?statusFilter=pending").objects("value").map {
        ReleaseApproval(it.int("id"),
            listOfNotNull(it.obj("releaseDefinition")?.str("name"), it.obj("release")?.str("name")).joinToString(" · "),
            it.obj("releaseEnvironment")?.str("name").orEmpty(), it.obj("approver")?.str("displayName").orEmpty())
    }

fun AdoApi.answerReleaseApproval(project: String, id: Int, approve: Boolean, comment: String) {
    call("PATCH", "${project(project)}/release/approvals/$id",
        json("status" to if (approve) "approved" else "rejected", "comments" to comment))
}
