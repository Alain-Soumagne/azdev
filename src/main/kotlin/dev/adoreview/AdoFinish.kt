package dev.adoreview

import com.google.gson.JsonObject

// Finishing a pull request: what blocks it, completion, reviewers.

/** One policy of the target branch, as evaluated on a pull request. */
data class PolicyCheck(val name: String, val status: String, val blocking: Boolean)

/** strategy: noFastForward, squash, rebase or rebaseMerge. */
data class Completion(
    val strategy: String, val deleteSourceBranch: Boolean, val completeWorkItems: Boolean, val message: String = "",
)

/** One line of the merge readiness list. [ok] is null while it is still running. */
data class Readiness(val label: String, val ok: Boolean?, val blocking: Boolean)

/** Everything that stands between a pull request and its merge. */
fun readiness(pr: PullRequest, policies: List<PolicyCheck>): List<Readiness> {
    val list = mutableListOf<Readiness>()
    if (pr.isDraft) list += Readiness("Still a draft", false, true)
    list += if (pr.hasConflicts) Readiness("Merge conflicts with ${pr.targetBranch}", false, true)
    else Readiness("No merge conflict", true, true)
    pr.reviewers.filter { it.vote < 0 }.forEach {
        list += Readiness("${it.name}: ${voteLabel(it.vote).lowercase()}", false, true)
    }
    pr.reviewers.filter { it.required && it.vote == 0 }.forEach {
        list += Readiness("Waiting for required reviewer ${it.name}", false, true)
    }
    policies.forEach {
        val ok = when (it.status) {
            "approved" -> true
            "rejected", "broken" -> false
            else -> null
        }
        list += Readiness(it.name, ok, it.blocking)
    }
    return list
}

fun AdoApi.policyChecks(p: PullRequest): List<PolicyCheck> {
    val artifact = seg("vstfs:///CodeReview/CodeReviewId/${p.projectId}/${p.id}")
    return call("GET", "$base/${seg(p.repo.project)}/_apis/policy/evaluations?artifactId=$artifact")
        .objects("value").mapNotNull {
            val configuration = it.obj("configuration") ?: return@mapNotNull null
            val status = it.str("status")
            if (status == "notApplicable") return@mapNotNull null
            val settings = configuration.obj("settings")
            val type = configuration.obj("type")?.str("displayName").orEmpty()
            val detail = settings?.str("displayName").orEmpty()
            val count = settings?.int("minimumApproverCount") ?: 0
            val name = when {
                detail.isNotEmpty() -> "$type: $detail"
                count > 0 -> "$type ($count)"
                else -> type
            }
            PolicyCheck(name, status, configuration.get("isBlocking")?.asBoolean == true)
        }
}

private fun AdoApi.options(c: Completion) = json(
    "mergeStrategy" to c.strategy, "deleteSourceBranch" to c.deleteSourceBranch,
    "transitionWorkItems" to c.completeWorkItems,
).apply { if (c.message.isNotBlank()) addProperty("mergeCommitMessage", c.message) }

private fun AdoApi.patch(p: PullRequest, body: JsonObject) {
    call("PATCH", pr(p), body)
}

/** Merges now. The server refuses when the source branch moved since [p] was read. */
fun AdoApi.complete(p: PullRequest, completion: Completion) = patch(p, json("status" to "completed").apply {
    add("lastMergeSourceCommit", json("commitId" to p.sourceCommit))
    add("completionOptions", options(completion))
})

/** Merges by itself once every required policy passes. */
fun AdoApi.setAutoComplete(p: PullRequest, completion: Completion) = patch(p, JsonObject().apply {
    add("autoCompleteSetBy", json("id" to me().id))
    add("completionOptions", options(completion))
})

fun AdoApi.cancelAutoComplete(p: PullRequest) = patch(p, JsonObject().apply {
    add("autoCompleteSetBy", json("id" to "00000000-0000-0000-0000-000000000000"))
})

fun AdoApi.abandon(p: PullRequest) = patch(p, json("status" to "abandoned"))

fun AdoApi.setDraft(p: PullRequest, draft: Boolean) = patch(p, json("isDraft" to draft))

fun AdoApi.addReviewer(p: PullRequest, id: String, required: Boolean) {
    call("PUT", "${pr(p)}/reviewers/${seg(id)}", json("vote" to 0, "isRequired" to required))
}

fun AdoApi.removeReviewer(p: PullRequest, id: String) {
    call("DELETE", "${pr(p)}/reviewers/${seg(id)}")
}

/** Users and groups of the collection matching [text]. */
fun AdoApi.searchPeople(text: String): List<Person> =
    call("GET", "$base/_apis/identities?searchFilter=General&filterValue=${seg(text)}&queryMembership=None")
        .objects("value").map {
            Person(it.str("id"), it.str("customDisplayName").ifEmpty { it.str("providerDisplayName") })
        }.filter { it.id.isNotEmpty() }
