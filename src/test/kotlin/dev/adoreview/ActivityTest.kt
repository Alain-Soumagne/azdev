package dev.adoreview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneOffset

class ActivityTest {
    private val collection = "https://server/tfs/DefaultCollection"
    private val since = Instant.parse("2026-11-27T00:00:00Z")

    private fun api(answer: (String) -> String) = AdoApi(collection) { _, url, _ -> RawHttp.Response(200, emptyList(), answer(url)) }

    private val server = { url: String ->
        when {
            "connectionData" in url -> """{"authenticatedUser":{"id":"me","providerDisplayName":"Ann Lee"}}"""
            url.contains("/_apis/git/repositories?") -> """{"value":[
                {"name":"api","project":{"name":"Alpha"}},{"name":"web","project":{"name":"Beta"}},
                {"name":"old","isDisabled":true,"project":{"name":"Beta"}}]}"""
            "/commits?" in url && "/Alpha/" in url -> """{"value":[
                {"commitId":"aaaaaaaa11","comment":"Fix paging\n\nlong body","author":{"date":"2026-12-17T11:03:00Z"}},
                {"commitId":"bbbbbbbb22","comment":"too old","author":{"date":"2026-11-01T11:03:00Z"}}]}"""
            "/commits?" in url -> """{"value":[]}"""
            "/Alpha/_apis/git/pullrequests" in url -> """{"value":[
                {"pullRequestId":7,"title":"Add filter","status":"active","creationDate":"2026-10-01T00:00:00Z","repository":{"name":"api"}},
                {"pullRequestId":3,"title":"Ancient","status":"completed","creationDate":"2026-01-01T00:00:00Z","closedDate":"2026-01-02T00:00:00Z","repository":{"name":"api"}}]}"""
            "/Beta/_apis/git/pullrequests" in url -> """{"value":[]}"""
            "/pullRequests/7/threads" in url -> """{"value":[{"id":4,"status":"active","comments":[
                {"id":1,"content":"Null here?\nmore","publishedDate":"2026-12-17T16:42:00Z","author":{"id":"me","displayName":"Ann Lee"}},
                {"id":2,"content":"Someone else","publishedDate":"2026-12-17T16:50:00Z","author":{"id":"you","displayName":"Bob"}}]}]}"""
            else -> error("unexpected $url")
        }
    }

    @Test
    fun listsMyCommitsAndCommentsNewestFirstAcrossProjects() {
        val result = api(server).myActivity(emptyList(), since, WebLinks(collection))
        assertEquals(0, result.failures)
        assertEquals(listOf("Null here?", "Fix paging"), result.items.map { it.text.substringAfter(": ") })
        assertEquals(listOf(ActivityKind.COMMENT, ActivityKind.COMMIT), result.items.map { it.kind })
        assertEquals("Alpha/api", result.items.first().repo.toString())
        assertTrue(result.items.first().url.endsWith("/pullrequest/7?discussionId=4"))
        assertTrue(result.items.last().url.endsWith("/commit/aaaaaaaa11"))
    }

    @Test
    fun parallelConnectionsGiveTheSameResultAndReportProgress() {
        val steps = java.util.concurrent.CopyOnWriteArrayList<String>()
        val workers = List(4) { api(server) }
        val result = api(server).myActivity(emptyList(), since, WebLinks(collection), workers) { steps += it }
        assertEquals(listOf("Null here?", "Fix paging"), result.items.map { it.text.substringAfter(": ") })
        assertTrue(steps.first().startsWith("listing repositories"))
        assertTrue(steps.last().startsWith("done"))
    }

    @Test
    fun searchesOnlyTheChosenProjects() {
        val asked = java.util.concurrent.CopyOnWriteArrayList<String>()
        val result = api { asked += it; server(it) }.myActivity(emptyList(), since, WebLinks(collection), projects = listOf("beta"))
        assertEquals(emptyList<Activity>(), result.items)
        assertTrue(asked.none { "/Alpha/" in it })
    }

    @Test
    fun countsWhatCouldNotBeRead() {
        val result = api { if ("/Beta/_apis/git/pullrequests" in it) error("boom") else server(it) }.myActivity(emptyList(), since, WebLinks(collection))
        assertEquals(1, result.failures)
        assertEquals(2, result.items.size)
    }

    @Test
    fun writesTimesheetText() {
        val items = api(server).myActivity(emptyList(), since, WebLinks(collection)).items
        val text = activityText(items, ZoneOffset.UTC)
        assertEquals("Thursday 17 Dec\n11:03  Commit  Alpha/api  aaaaaaaa  Fix paging\n16:42  Comment  Alpha/api  !7  Add filter: Null here?", text)
        assertTrue(activityCsv(items, ZoneOffset.UTC).lines()[1].startsWith("\"2026-12-17\",\"16:42\",\"Comment\",\"Alpha\""))
    }
}
