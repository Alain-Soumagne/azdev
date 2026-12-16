package dev.adoreview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LotsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val collection = "https://server/tfs/DefaultCollection"
    private val sent = mutableListOf<Triple<String, String, String>>()

    private fun api(answer: (String) -> String = { "{}" }) = AdoApi(collection) { method, url, body ->
        sent += Triple(method, url, body.orEmpty())
        RawHttp.Response(200, emptyList(), answer(url))
    }

    private fun pr(draft: Boolean = false, conflicts: Boolean = false, reviewers: List<Reviewer> = emptyList()) =
        PullRequest(RepoRef("My Project", "repo"), 3, "t", "", "a", "feature", "main", draft, reviewers,
            sourceCommit = "abc", mergeStatus = if (conflicts) "conflicts" else "succeeded", repoId = "r1", projectId = "p1")

    @Test
    fun listsWhatBlocksTheMerge() {
        val checks = readiness(pr(draft = true, conflicts = true), listOf(
            PolicyCheck("Build", "rejected", true), PolicyCheck("Comments", "running", true), PolicyCheck("Work items", "approved", false),
        ))
        assertEquals(listOf(false, false, false, null, true), checks.map { it.ok })
        assertTrue(readiness(pr(), emptyList()).all { it.ok == true })
    }

    @Test
    fun completesWithTheReviewedCommit() {
        api().complete(pr(), Completion("squash", true, false, "msg"))
        val (method, url, body) = sent.single()
        assertEquals("PATCH", method)
        assertEquals("$collection/My%20Project/_apis/git/repositories/repo/pullRequests/3?api-version=7.0", url)
        assertTrue(body, body.contains("\"status\":\"completed\""))
        assertTrue(body, body.contains("\"lastMergeSourceCommit\":{\"commitId\":\"abc\"}"))
        assertTrue(body, body.contains("\"mergeStrategy\":\"squash\""))
        assertTrue(body, body.contains("\"deleteSourceBranch\":true"))
    }

    @Test
    fun linksAWorkItemToThePullRequest() {
        api().linkWorkItem(pr(), 12)
        val (method, url, body) = sent.single()
        assertEquals("PATCH", method)
        assertTrue(url, url.startsWith("$collection/_apis/wit/workitems/12?"))
        assertTrue(body, body.contains("vstfs:///Git/PullRequestId/p1%2Fr1%2F3"))
    }

    @Test
    fun appliesASuggestionOnlyToUnchangedLines() {
        val comment = "Better:\r\n```suggestion\r\nval b = 3\r\n```"
        val replacement = suggestionIn(comment)!!
        assertEquals("val b = 3", replacement)
        assertEquals("a\nval b = 3\nc", applySuggestion("a\nb\nc", "a\nb\nc", 2, 2, replacement))
        assertEquals("a\nc", applySuggestion("a\nb\nc", "a\nb\nc", 2, 2, ""))
        assertNull(applySuggestion("a\nchanged\nc", "a\nb\nc", 2, 2, replacement))
        assertNull(suggestionIn("no code here"))
    }

    @Test
    fun namesTheBranchAfterTheWorkItem() {
        val item = WorkItem(12, "Bug", "Écran vide: fix it!", "Active")
        assertEquals("feature/12-écran-vide-fix-it", branchNameFor(item))
        assertEquals("#12 Écran vide: fix it!", commitMessageFor(item))
    }

    @Test
    fun findsThePullRequestTemplate() {
        assertNull(findTemplate(folder.root))
        folder.newFolder(".azuredevops").resolve("Pull_Request_Template.md").writeText("## Why")
        assertEquals("## Why", findTemplate(folder.root))
    }

    @Test
    fun ordersTheTimeline() {
        fun record(id: String, parent: String, type: String, order: Int) =
            TimelineRecord(id, parent, type, id, "completed", "succeeded", order, 0)
        val rows = timelineRows(listOf(
            record("task", "job", "Task", 1), record("job", "phase", "Job", 1),
            record("phase", "stage", "Phase", 1), record("stage", "", "Stage", 1),
        ))
        assertEquals(listOf(0 to "stage", 1 to "job", 2 to "task"), rows.map { it.first to it.second.id })
    }
}
