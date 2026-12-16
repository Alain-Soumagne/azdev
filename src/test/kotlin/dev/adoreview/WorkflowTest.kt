package dev.adoreview

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant

class WorkflowTest {
    private fun commit(hash: String, vararg parents: String) = Commit(hash, parents.toList(), "A", 0, emptyList(), hash)

    @Test
    fun graphKeepsABranchOnItsOwnLaneUntilTheForkPoint() {
        // m merges f into the main line; both come from base.
        val rows = layoutGraph(listOf(commit("m", "a", "f"), commit("f", "base"), commit("a", "base"), commit("base")))
        assertEquals(listOf(0, 1, 0, 0), rows.map { it.lane })
        assertEquals(rows[0].color, rows[2].color)
        // Both lanes join on the fork point.
        assertEquals(setOf(0 to 0, 1 to 0), rows[3].edges.filter { it.top }.map { it.from to it.to }.toSet())
        assertEquals(emptyList<Edge>(), rows[3].edges.filter { !it.top })
    }

    @Test
    fun readsGitLog() {
        val line = "h1\u001fp1 p2\u001fAnn\u001f42\u001fHEAD -> refs/heads/main, refs/remotes/origin/main, " +
                "refs/remotes/origin/HEAD, tag: refs/tags/v1\u001fSubject, with comma\u001e\n"
        val c = parseLog(line).single()
        assertEquals(listOf("p1", "p2"), c.parents)
        assertEquals(listOf(Ref(RefKind.HEAD, "HEAD"), Ref(RefKind.LOCAL, "main"), Ref(RefKind.REMOTE, "origin/main"),
            Ref(RefKind.TAG, "v1")), c.refs)
        assertEquals("Subject, with comma", c.subject)
    }

    @Test
    fun sortsTheInbox() {
        fun pr(author: String, draft: Boolean = false, vote: Int? = null) = PullRequest(
            RepoRef("p", "r"), 1, "t", "", "x", "refs/heads/a", "refs/heads/main", draft,
            listOfNotNull(vote?.let { Reviewer("me", it, "me") }), authorId = author,
        )
        assertEquals(Section.MINE, sectionOf(pr("me", draft = true), "me", false))
        assertEquals(Section.DRAFT, sectionOf(pr("u", draft = true, vote = 0), "me", false))
        assertEquals(Section.TO_REVIEW, sectionOf(pr("u", vote = 0), "me", false))
        assertEquals(Section.OTHER, sectionOf(pr("u", vote = 10), "me", false))
        assertEquals(Section.TO_REVIEW, sectionOf(pr("u", vote = 10), "me", true))
        assertEquals(Section.OTHER, sectionOf(pr("u"), "me", false))
    }

    @Test
    fun notifiesOnlyNewRepliesInMyDiscussions() {
        fun comment(id: Int, author: String) = Comment(id, author, "", "text", author)
        fun thread(id: Int, vararg comments: Comment) = CommentThread(id, "active", null, null, comments.toList())
        val before = listOf(thread(1, comment(1, "me")), thread(2, comment(1, "u")))
        val after = listOf(thread(1, comment(1, "me"), comment(2, "u")), thread(2, comment(1, "u"), comment(2, "v")))
        assertEquals(listOf("u"), newReplies(before, after, "me", ownPr = false).map { it.authorId })
        assertEquals(listOf("u", "v"), newReplies(before, after, "me", ownPr = true).map { it.authorId })
    }

    @Test
    fun buildsWebLinksAndMentions() {
        val links = WebLinks("https://server/tfs/Col/")
        val repo = RepoRef("My Project", "repo")
        assertEquals("https://server/tfs/Col/My%20Project/_git/repo/pullrequest/7?discussionId=3", links.discussion(repo, 7, 3))
        assertEquals("https://server/tfs/Col/My%20Project/_git/repo?version=GBfeature%2Fx", links.branch(repo, "feature/x"))
        assertEquals("https://server/tfs/Col/My%20Project/_build/results?buildId=9", links.build(repo, 9))
        val people = listOf(Person("1", "Ann"), Person("2", "Ann Lee"))
        assertEquals("hi @<2> and @<1>", storeMentions("hi @Ann Lee and @Ann", people))
        assertEquals("hi @Ann Lee", showMentions("hi @<2>", people))
    }

    @Test
    fun formatsAges() {
        val now = Instant.parse("2026-01-02T12:00:00Z")
        assertEquals("5 min ago", ago("2026-01-02T11:55:00Z", now))
        assertEquals("3 h ago", ago("2026-01-02T09:00:00Z", now))
        assertEquals("", ago("", now))
    }
}
