package dev.adoreview

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.net.URI
import java.net.URLEncoder

data class RepoRef(val project: String, val repo: String) {
    override fun toString() = "$project/$repo"
}

/** vote: 10 approved, 5 approved with suggestions, 0 none, -5 waiting for author, -10 rejected. */
data class Reviewer(val name: String, val vote: Int, val id: String = "", val required: Boolean = false)

data class PullRequest(
    val repo: RepoRef, val id: Int, val title: String, val description: String, val author: String,
    val source: String, val target: String, val isDraft: Boolean, val reviewers: List<Reviewer>,
    val authorId: String = "", val repoId: String = "", val created: String = "",
    val mergeStatus: String = "", val sourceCommit: String = "",
    val projectId: String = "", val autoCompleteBy: String = "", val status: String = "active",
) {
    val hasConflicts get() = mergeStatus == "conflicts"
    val sourceBranch get() = source.removePrefix("refs/heads/")
    val targetBranch get() = target.removePrefix("refs/heads/")
}

data class Iteration(val id: Int, val sourceCommit: String, val baseCommit: String)

data class Change(val path: String, val originalPath: String, val type: String, val trackingId: Int, val objectId: String = "")

data class Comment(val id: Int, val author: String, val date: String, val content: String, val authorId: String = "")

data class Person(val id: String, val name: String)

data class Build(
    val id: Int, val number: String, val pipeline: String, val status: String, val result: String,
    val branch: String, val time: String, val requestedFor: String,
    val definitionId: Int = 0, val project: String = "",
) {
    /** What to show: the result once finished, the progress before that. */
    val state get() = result.ifEmpty { status }
}

data class WorkItem(val id: Int, val type: String, val title: String, val state: String)

/** Line range in one side of a diff. Lines and offsets are 1-based, like the server's. */
data class Anchor(val rightSide: Boolean, val startLine: Int, val endLine: Int, val endOffset: Int)

data class CommentThread(
    val id: Int, val status: String, val filePath: String?, val anchor: Anchor?, val comments: List<Comment>
) {
    val isResolved get() = status != "active" && status != "pending" && status != "unknown"
}

/** Azure DevOps Server 2022 REST API (version 7.0). All calls block: never call from the UI thread. */
class AdoApi(collectionUrl: String, private val transport: (method: String, url: String, body: String?) -> RawHttp.Response) {
    internal val base = collectionUrl.trimEnd('/')
    private var myself: Person? = null

    internal fun seg(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
    internal fun git(r: RepoRef) = "$base/${seg(r.project)}/_apis/git/repositories/${seg(r.repo)}"
    internal fun pr(p: PullRequest) = "${git(p.repo)}/pullRequests/${p.id}"

    internal fun call(method: String, url: String, body: JsonElement? = null): JsonObject {
        fun send(version: String) =
            transport(method, url + (if ('?' in url) "&" else "?") + "api-version=$version", body?.toString())
        var r = send("7.0")
        // Some resources only exist as previews on the server. It refuses them before doing anything, so asking again is safe.
        if (r.status == 400 && "-preview" in r.body) r = send("7.0-preview")
        if (r.status == 401) throw AdoException("Authentication refused (HTTP 401). Check Settings > Tools > Azure DevOps Server.")
        if (r.status !in 200..299) {
            val message = runCatching { JsonParser.parseString(r.body).asJsonObject.str("message") }.getOrDefault("")
            throw AdoException("HTTP ${r.status}" + if (message.isEmpty()) "" else ": $message")
        }
        return if (r.body.isBlank()) JsonObject() else JsonParser.parseString(r.body).asJsonObject
    }

    /** Every enabled repository of the collection, all projects. */
    fun repositories(): List<RepoRef> = call("GET", "$base/_apis/git/repositories").objects("value")
        .filter { it.get("isDisabled")?.asBoolean != true }
        .mapNotNull { r -> r.obj("project")?.str("name")?.let { RepoRef(it, r.str("name")) } }

    fun activePullRequests(repo: RepoRef): List<PullRequest> {
        val all = mutableListOf<PullRequest>()
        do {
            val page = call("GET", "${git(repo)}/pullrequests?searchCriteria.status=active&\$top=200&\$skip=${all.size}")
                .objects("value").map { toPr(repo, it) }
            all += page
            // The second limit stops a server that would ignore $skip.
        } while (page.size == 200 && all.size < 2000)
        return all.distinctBy { it.id }
    }

    /** The latest completed or abandoned pull requests. */
    fun closedPullRequests(repo: RepoRef, status: String): List<PullRequest> =
        call("GET", "${git(repo)}/pullrequests?searchCriteria.status=$status&\$top=50").objects("value").map { toPr(repo, it) }

    internal fun pullRequestOf(repo: RepoRef, o: JsonObject) = toPr(repo, o)

    private fun toPr(repo: RepoRef, o: JsonObject) = PullRequest(
        repo, o.int("pullRequestId"), o.str("title"), o.str("description"), o.obj("createdBy")?.str("displayName").orEmpty(),
        o.str("sourceRefName"), o.str("targetRefName"), o.get("isDraft")?.asBoolean == true,
        o.objects("reviewers").map {
            Reviewer(it.str("displayName"), it.int("vote"), it.str("id"), it.get("isRequired")?.asBoolean == true)
        },
        o.obj("createdBy")?.str("id").orEmpty(), o.obj("repository")?.str("id").orEmpty(), o.str("creationDate"),
        o.str("mergeStatus"), o.obj("lastMergeSourceCommit")?.str("commitId").orEmpty(),
        o.obj("repository")?.obj("project")?.str("id").orEmpty(), o.obj("autoCompleteSetBy")?.str("id").orEmpty().takeUnless { it.startsWith("00000000-") }.orEmpty(),
        o.str("status").ifEmpty { "active" },
    )

    /** The signed-in user, asked once. */
    fun me(): Person = myself ?: call("GET", "$base/_apis/connectionData?connectOptions=none&lastChangeId=-1&lastChangeId64=-1")
        .obj("authenticatedUser")?.let { Person(it.str("id"), it.str("providerDisplayName")) }
        ?.takeIf { it.id.isNotEmpty() }?.also { myself = it }
        ?: throw AdoException("Cannot read your user id.")

    /** Every push to the source branch, oldest first. */
    fun iterations(p: PullRequest): List<Iteration> = call("GET", "${pr(p)}/iterations").objects("value").map {
        val source = it.obj("sourceRefCommit")?.str("commitId").orEmpty()
        val base = (it.obj("commonRefCommit") ?: it.obj("targetRefCommit"))?.str("commitId").orEmpty()
        Iteration(it.int("id"), source, base)
    }.sortedBy { it.id }.ifEmpty { throw AdoException("This pull request has no iteration yet.") }

    fun latestIteration(p: PullRequest): Iteration = iterations(p).last()

    /** Files changed by the pull request, or since the iteration [compareTo] when it is not 0. */
    fun changes(p: PullRequest, iteration: Iteration, compareTo: Int = 0): List<Change> {
        val all = mutableListOf<Change>()
        var skip = 0
        while (true) {
            val page = call("GET", "${pr(p)}/iterations/${iteration.id}/changes?\$top=1000&\$skip=$skip&\$compareTo=$compareTo")
            page.objects("changeEntries").forEach {
                val item = it.obj("item") ?: return@forEach
                if (item.get("isFolder")?.asBoolean == true) return@forEach
                val path = item.str("path").ifEmpty { it.str("originalPath") }
                all += Change(path, it.str("originalPath").ifEmpty { path }, it.str("changeType"), it.int("changeTrackingId"), item.str("objectId"))
            }
            val next = page.int("nextSkip")
            if (next <= skip) return all
            skip = next
        }
    }

    /** Text of a file at a commit, or null for a binary file. */
    fun fileContent(repo: RepoRef, path: String, commit: String): String? {
        val o = call("GET", "${git(repo)}/items?path=${seg(path)}&versionDescriptor.version=$commit" +
                "&versionDescriptor.versionType=commit&includeContent=true&includeContentMetadata=true&\$format=json")
        if (o.obj("contentMetadata")?.get("isBinary")?.asBoolean == true) return null
        return o.str("content").removePrefix("﻿").replace("\r\n", "\n").replace('\r', '\n')
    }

    /** Discussions of the pull request; with [iteration], lines are placed as of that push. */
    fun threads(p: PullRequest, iteration: Iteration? = null): List<CommentThread> =
        call("GET", "${pr(p)}/threads" + (iteration?.let { "?\$iteration=${it.id}&\$baseIteration=0" } ?: "")).objects("value")
            .filter { it.get("isDeleted")?.asBoolean != true }
            .mapNotNull { t ->
                val comments = t.objects("comments")
                    .filter { it.get("isDeleted")?.asBoolean != true && it.str("commentType") != "system" }
                    .map {
                        val author = it.obj("author")
                        Comment(it.int("id"), author?.str("displayName").orEmpty(), it.str("publishedDate"),
                            it.str("content"), author?.str("id").orEmpty())
                    }
                if (comments.isEmpty()) return@mapNotNull null
                val context = t.obj("threadContext")
                val right = context?.obj("rightFileStart") != null
                val side = if (right) "right" else "left"
                val start = context?.obj("${side}FileStart")
                val end = context?.obj("${side}FileEnd") ?: start
                val anchor = if (start != null && end != null)
                    Anchor(right, start.int("line"), end.int("line"), end.int("offset")) else null
                CommentThread(t.int("id"), t.str("status").ifEmpty { "unknown" }, context?.str("filePath"), anchor, comments)
            }

    /** New discussion: general when [change] is null, on a file otherwise, on lines when [anchor] is set. */
    fun createThread(p: PullRequest, text: String, iteration: Iteration? = null, change: Change? = null, anchor: Anchor? = null) {
        val body = json("status" to "active")
        body.add("comments", JsonArray().apply { add(json("parentCommentId" to 0, "content" to text, "commentType" to "text")) })
        if (change != null && iteration != null) {
            val context = json("filePath" to if (anchor?.rightSide == false) change.originalPath else change.path)
            if (anchor != null) {
                val side = if (anchor.rightSide) "right" else "left"
                context.add("${side}FileStart", json("line" to anchor.startLine, "offset" to 1))
                context.add("${side}FileEnd", json("line" to anchor.endLine, "offset" to anchor.endOffset))
            }
            body.add("threadContext", context)
            body.add("pullRequestThreadContext", json("changeTrackingId" to change.trackingId).apply {
                add("iterationContext", json("firstComparingIteration" to iteration.id, "secondComparingIteration" to iteration.id))
            })
        }
        call("POST", "${pr(p)}/threads", body)
    }

    fun reply(p: PullRequest, thread: CommentThread, text: String) {
        call("POST", "${pr(p)}/threads/${thread.id}/comments",
            json("parentCommentId" to thread.comments.first().id, "content" to text, "commentType" to "text"))
    }

    fun setStatus(p: PullRequest, thread: CommentThread, status: String) {
        call("PATCH", "${pr(p)}/threads/${thread.id}", json("status" to status))
    }

    fun editComment(p: PullRequest, thread: CommentThread, comment: Comment, text: String) {
        call("PATCH", "${pr(p)}/threads/${thread.id}/comments/${comment.id}", json("content" to text))
    }

    fun deleteComment(p: PullRequest, thread: CommentThread, comment: Comment) {
        call("DELETE", "${pr(p)}/threads/${thread.id}/comments/${comment.id}")
    }

    /** vote: see [Reviewer]. */
    fun vote(p: PullRequest, vote: Int) {
        call("PUT", "${pr(p)}/reviewers/${me().id}", json("vote" to vote))
    }

    /** Latest builds of a repository, of one [ref] (refs/...) when given. */
    fun builds(repo: RepoRef, repoId: String, ref: String? = null, top: Int = 30): List<Build> = call(
        "GET", "$base/${seg(repo.project)}/_apis/build/builds?repositoryId=${seg(repoId)}&repositoryType=TfsGit" +
                "&queryOrder=queueTimeDescending&\$top=$top" + (ref?.let { "&branchName=${seg(it)}" } ?: "")
    ).objects("value").map(::toBuild)

    internal fun toBuild(o: JsonObject) = Build(
        o.int("id"), o.str("buildNumber"), o.obj("definition")?.str("name").orEmpty(), o.str("status"), o.str("result"),
        o.str("sourceBranch"), o.str("finishTime").ifEmpty { o.str("queueTime") },
        o.obj("requestedFor")?.str("displayName").orEmpty(), o.obj("definition")?.int("id") ?: 0,
        o.obj("project")?.str("name").orEmpty(),
    )

    /** Work items linked to the pull request. */
    fun workItems(p: PullRequest): List<WorkItem> {
        val ids = call("GET", "${pr(p)}/workitems").objects("value").map { it.int("id") }.filter { it > 0 }.take(200)
        return workItemsById(ids)
    }

    internal fun workItemsById(ids: List<Int>): List<WorkItem> {
        if (ids.isEmpty()) return emptyList()
        return call("GET", "$base/_apis/wit/workitems?ids=${ids.joinToString(",")}" +
                "&fields=System.Title,System.State,System.WorkItemType&errorPolicy=Omit").objects("value").map {
            val fields = it.obj("fields")
            WorkItem(it.int("id"), fields?.str("System.WorkItemType").orEmpty(), fields?.str("System.Title").orEmpty(),
                fields?.str("System.State").orEmpty())
        }
    }

    fun branches(repo: RepoRef): List<String> =
        call("GET", "${git(repo)}/refs?filter=heads/").objects("value").map { it.str("name").removePrefix("refs/heads/") }

    fun defaultBranch(repo: RepoRef): String = call("GET", git(repo)).str("defaultBranch").removePrefix("refs/heads/")

    fun createPullRequest(repo: RepoRef, source: String, target: String, title: String, description: String, draft: Boolean): Int =
        call("POST", "${git(repo)}/pullrequests", json(
            "sourceRefName" to "refs/heads/$source", "targetRefName" to "refs/heads/$target",
            "title" to title, "description" to description, "isDraft" to draft
        )).int("pullRequestId")

    internal fun json(vararg pairs: Pair<String, Any>) = JsonObject().apply {
        pairs.forEach { (k, v) ->
            when (v) {
                is Number -> addProperty(k, v)
                is Boolean -> addProperty(k, v)
                else -> addProperty(k, v.toString())
            }
        }
    }

    companion object {
        private class Client(val key: String, val api: AdoApi, val session: AdoSession)

        /** One connection for what the user asks for, one for the refresh: a click never waits behind it. */
        private val clients = mutableMapOf<Boolean, Client>()

        /** Client for the current settings. Reads the password store: call from a background thread. */
        @Synchronized
        fun current(background: Boolean = false): AdoApi {
            val settings = AdoSettings.get()
            val url = settings.state.collectionUrl.trim().trimEnd('/')
            if (url.isEmpty()) throw AdoException("Set the collection URL in Settings > Tools > Azure DevOps Server.")
            val mode = settings.mode
            val user = settings.state.userName
            val password = if (mode == AuthMode.NTLM_CREDENTIALS) settings.password else ""
            val key = listOf(url, mode.name, user, password.hashCode().toString()).joinToString("\n")
            clients[background]?.takeIf { it.key == key }?.let { return it.api }
            clients[background]?.session?.close()
            val session = AdoSession(URI(url), mode, user, password)
            return AdoApi(url, session::send).also { clients[background] = Client(key, it, session) }
        }

        /** [count] extra independent connections for parallel reads, plus a closer for them. */
        @Synchronized
        fun parallel(count: Int): Pair<List<AdoApi>, AutoCloseable> {
            val settings = AdoSettings.get()
            val url = settings.state.collectionUrl.trim().trimEnd('/')
            if (url.isEmpty()) throw AdoException("Set the collection URL in Settings > Tools > Azure DevOps Server.")
            val mode = settings.mode
            val password = if (mode == AuthMode.NTLM_CREDENTIALS) settings.password else ""
            val sessions = List(count) { AdoSession(URI(url), mode, settings.state.userName, password) }
            return sessions.map { s -> AdoApi(url, s::send) } to AutoCloseable { sessions.forEach { it.close() } }
        }

        @Synchronized
        fun reset() {
            clients.values.forEach { it.session.close() }
            clients.clear()
        }
    }
}

internal fun JsonObject.str(name: String): String = get(name)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
internal fun JsonObject.int(name: String): Int = get(name)?.takeIf { it.isJsonPrimitive }?.asInt ?: 0
internal fun JsonObject.obj(name: String): JsonObject? = get(name)?.takeIf { it.isJsonObject }?.asJsonObject
internal fun JsonObject.objects(name: String): List<JsonObject> =
    get(name)?.takeIf { it.isJsonArray }?.asJsonArray?.filter { it.isJsonObject }?.map { it.asJsonObject }.orEmpty()
