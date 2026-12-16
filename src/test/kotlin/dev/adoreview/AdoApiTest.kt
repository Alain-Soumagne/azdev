package dev.adoreview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AdoApiTest {
    private val collection = "https://server/tfs/DefaultCollection"

    @Test
    fun parsesRemotes() {
        val expected = RepoRef("My Project", "my-repo")
        listOf(
            "ssh://server:22/tfs/DefaultCollection/My%20Project/_git/my-repo",
            "ssh://user@server/tfs/DefaultCollection/My%20Project/_git/my-repo",
            "git@server:tfs/DefaultCollection/My%20Project/_git/my-repo",
            "https://server/tfs/DefaultCollection/My%20Project/_git/my-repo"
        ).forEach { assertEquals(it, expected, GitRemotes.parse(it, collection)) }
        assertEquals(RepoRef("App", "App"), GitRemotes.parse("ssh://server/tfs/DefaultCollection/_git/App", collection))
        assertNull(GitRemotes.parse("git@github.com:someone/repo.git", collection))
    }

    @Test
    fun readsThreadsAndPostsMultiLineComment() {
        val sent = mutableListOf<Triple<String, String, String?>>()
        val api = AdoApi(collection) { method, url, body ->
            sent += Triple(method, url, body)
            val json = if (method == "GET") """{"value":[
                {"id":7,"status":"active","threadContext":{"filePath":"/a.kt","rightFileStart":{"line":2,"offset":1},"rightFileEnd":{"line":4,"offset":3}},
                 "comments":[{"id":1,"content":"hi","commentType":"text","author":{"displayName":"Ann"}}]},
                {"id":8,"comments":[{"id":1,"content":"x","commentType":"system"}]}]}""" else "{}"
            RawHttp.Response(200, emptyList(), json)
        }
        val pr = PullRequest(RepoRef("My Project", "repo"), 3, "t", "", "a", "refs/heads/f", "refs/heads/main", false, emptyList())
        val iteration = Iteration(2, "s", "b")
        val thread = api.threads(pr, iteration).single()
        assertEquals(Anchor(true, 2, 4, 3), thread.anchor)

        api.createThread(pr, "text", iteration, Change("/a.kt", "/a.kt", "edit", 5), Anchor(true, 2, 4, 3))
        val (method, url, body) = sent.last()
        assertEquals("POST", method)
        assertEquals("$collection/My%20Project/_apis/git/repositories/repo/pullRequests/3/threads?api-version=7.0", url)
        assert(body!!.contains("\"rightFileEnd\":{\"line\":4,\"offset\":3}"))
    }

    @Test
    fun asksAgainAsPreviewWhenTheServerRequiresIt() {
        val urls = mutableListOf<String>()
        val api = AdoApi(collection) { _, url, _ ->
            urls += url
            if ("7.0-preview" in url) RawHttp.Response(200, emptyList(), """{"authenticatedUser":{"id":"u","providerDisplayName":"Ann"}}""")
            else RawHttp.Response(400, emptyList(), """{"message":"The -preview flag must be supplied in the api-version."}""")
        }
        assertEquals(Person("u", "Ann"), api.me())
        assertEquals(2, urls.size)
    }
}
