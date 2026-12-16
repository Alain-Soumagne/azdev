package dev.adoreview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AnalysisTest {
    private val collection = "https://server/tfs/DefaultCollection"
    private val urls = mutableListOf<String>()

    private fun api(answer: (String) -> String) = AdoApi(collection) { _, url, _ ->
        urls += url
        RawHttp.Response(200, emptyList(), answer(url))
    }

    @Test
    fun skipsWorkItemsTheServerOmitted() {
        val api = api { """{"value":[null,{"id":2,"fields":{"System.Title":"b"}}]}""" }
        assertEquals(listOf(2), api.workItemsById(listOf(1, 2)).map { it.id })
        assertTrue(urls.single().endsWith("&errorPolicy=Omit&api-version=7.0") || "errorPolicy=Omit" in urls.single())
    }

    @Test
    fun hidesWorkItemsInACustomFinalState() {
        val api = api { url ->
            when {
                "/wiql" in url -> """{"workItems":[{"id":1},{"id":2}]}"""
                "/states" in url -> """{"value":[{"name":"Shipped","category":"Completed"},{"name":"Doing","category":"InProgress"}]}"""
                else -> """{"value":[{"id":1,"fields":{"System.WorkItemType":"User Story","System.State":"Shipped"}},
                    {"id":2,"fields":{"System.WorkItemType":"User Story","System.State":"Doing"}}]}"""
            }
        }
        assertEquals(listOf(2), api.myWorkItems("Demo").map { it.id })
        assertTrue(urls.any { "workitemtypes/User%20Story/states" in it })
    }

    @Test
    fun readsEveryPageOfPullRequests() {
        val api = api { url ->
            val from = Regex("skip=(\\d+)").find(url)!!.groupValues[1].toInt()
            val ids = from until minOf(from + 200, 250)
            """{"value":[${ids.joinToString(",") { """{"pullRequestId":$it}""" }}]}"""
        }
        assertEquals(250, api.activePullRequests(RepoRef("Demo", "repo")).size)
    }

    @Test
    fun readsBranchesAndTags() {
        val refs = parseRefs(listOf(
            "aaa refs/tags/v1", "bbb refs/tags/v1^{}", "ccc refs/heads/main", " refs/heads/main^{}",
            "ccc refs/remotes/origin/HEAD", "ccc refs/remotes/origin/main",
        ).joinToString("\n"))
        assertEquals(listOf(Ref(RefKind.LOCAL, "main") to "ccc", Ref(RefKind.REMOTE, "origin/main") to "ccc",
            Ref(RefKind.TAG, "v1") to "bbb"), refs)
    }

    @Test
    fun putsMainBranchesFirst() {
        val refs = parseRefs(listOf(
            "a refs/heads/alpha", "b refs/heads/develop", "c refs/heads/main", "d refs/remotes/origin/main",
            "e refs/heads/master", "f refs/tags/main",
        ).joinToString("\n"))
        assertEquals(listOf("master", "main", "origin/main", "develop", "alpha", "main"), refs.map { it.first.name })
    }

    @Test
    fun forgetsOnlyOldPullRequestsWithoutDrafts() {
        val day = 24L * 3600 * 1000
        val now = 1000 * day
        assertTrue(expired(PrMemory(touched = now - 91 * day), now))
        assertFalse(expired(PrMemory(touched = now - 5 * day), now))
        assertFalse(expired(PrMemory(touched = now - 91 * day, drafts = mutableListOf(Draft())), now))
        assertFalse(expired(PrMemory(), now))
    }
}
