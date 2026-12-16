package dev.adoreview

data class Commit(
    val hash: String, val parents: List<String>, val author: String, val time: Long,
    val refs: List<Ref>, val subject: String,
)

enum class RefKind { HEAD, LOCAL, REMOTE, TAG }

data class Ref(val kind: RefKind, val name: String)

/** A piece of line in one row, between two lanes. [top] is the upper half (row top to middle). */
data class Edge(val from: Int, val to: Int, val color: Int, val top: Boolean)

data class GraphRow(val lane: Int, val color: Int, val edges: List<Edge>)

private class Lane(val waitingFor: String, val color: Int)

/** Places commits, given children before parents, on parallel lanes like a graphical Git client. */
fun layoutGraph(commits: List<Commit>): List<GraphRow> {
    val lanes = mutableListOf<Lane?>()
    var colors = 0
    fun free(): Int = lanes.indexOfFirst { it == null }.takeIf { it >= 0 } ?: lanes.size.also { lanes.add(null) }

    return commits.map { commit ->
        val edges = mutableListOf<Edge>()
        val mine = lanes.indices.filter { lanes[it]?.waitingFor == commit.hash }
        val lane = mine.firstOrNull() ?: free()
        val color = lanes.getOrNull(lane)?.color ?: colors++

        lanes.forEachIndexed { i, l ->
            if (l != null) edges += Edge(i, if (i in mine) lane else i, l.color, top = true)
        }
        // Lines that only pass by.
        lanes.forEachIndexed { i, l ->
            if (l != null && i !in mine) edges += Edge(i, i, l.color, top = false)
        }
        mine.forEach { lanes[it] = null }

        commit.parents.forEachIndexed { index, parent ->
            val existing = lanes.indexOfFirst { it?.waitingFor == parent }
            when {
                // The first parent keeps the lane and color of its child.
                index == 0 -> {
                    lanes[lane] = Lane(parent, color)
                    edges += Edge(lane, lane, color, top = false)
                }
                existing >= 0 -> edges += Edge(lane, existing, lanes[existing]!!.color, top = false)
                else -> {
                    val target = free()
                    lanes[target] = Lane(parent, colors++)
                    edges += Edge(lane, target, lanes[target]!!.color, top = false)
                }
            }
        }
        while (lanes.isNotEmpty() && lanes.last() == null) lanes.removeAt(lanes.lastIndex)
        GraphRow(lane, color, edges)
    }
}

/** Reads the output of `git log --format=%H%x1f%P%x1f%an%x1f%at%x1f%D%x1f%s%x1e --decorate=full`. */
fun parseLog(output: String): List<Commit> = output.split('\u001e').mapNotNull { record ->
    val f = record.trim('\n', '\r').split('\u001f')
    if (f.size < 6) return@mapNotNull null
    val refs = f[4].split(", ").flatMap { raw ->
        val name = raw.removePrefix("HEAD -> ")
        val ref = when {
            name.startsWith("refs/heads/") -> Ref(RefKind.LOCAL, name.removePrefix("refs/heads/"))
            name.startsWith("refs/remotes/") -> Ref(RefKind.REMOTE, name.removePrefix("refs/remotes/"))
                .takeUnless { it.name.endsWith("/HEAD") }
            name.startsWith("tag: refs/tags/") -> Ref(RefKind.TAG, name.removePrefix("tag: refs/tags/"))
            name == "HEAD" -> Ref(RefKind.HEAD, "HEAD")
            else -> null
        }
        listOfNotNull(Ref(RefKind.HEAD, "HEAD").takeIf { raw.startsWith("HEAD -> ") }, ref)
    }
    Commit(f[0], f[1].split(' ').filter { it.isNotEmpty() }, f[2], f[3].toLongOrNull() ?: 0, refs, f[5])
}

/** A second line per ref gives the commit an annotated tag names, marked with ^{}; it is empty for the others. */
const val REF_FORMAT = "%(objectname) %(refname)%0a%(*objectname) %(refname)^{}"

private val MAIN_BRANCHES = listOf("master", "main", "develop")

/** Rank of a ref in the list: the main branches, local or remote, come before everything else. */
private fun pinned(ref: Ref): Int {
    val branch = when (ref.kind) {
        RefKind.LOCAL -> ref.name
        RefKind.REMOTE -> ref.name.substringAfter('/')
        else -> return MAIN_BRANCHES.size
    }
    return MAIN_BRANCHES.indexOf(branch).takeIf { it >= 0 } ?: MAIN_BRANCHES.size
}

/** Branches and tags from `git for-each-ref --format=REF_FORMAT`, each with the commit it points to. */
fun parseRefs(output: String): List<Pair<Ref, String>> {
    val found = linkedMapOf<Ref, String>()
    for (line in output.lineSequence()) {
        val hash = line.substringBefore(' ')
        val full = line.substringAfter(' ', "").trim()
        if (hash.isEmpty()) continue
        val name = full.removeSuffix("^{}")
        val ref = when {
            name.startsWith("refs/heads/") -> Ref(RefKind.LOCAL, name.removePrefix("refs/heads/"))
            name.startsWith("refs/remotes/") && !name.endsWith("/HEAD") -> Ref(RefKind.REMOTE, name.removePrefix("refs/remotes/"))
            name.startsWith("refs/tags/") -> Ref(RefKind.TAG, name.removePrefix("refs/tags/"))
            else -> continue
        }
        found[ref] = hash
    }
    val order = listOf(RefKind.LOCAL, RefKind.REMOTE, RefKind.TAG)
    return found.toList().sortedWith(compareBy<Pair<Ref, String>> { pinned(it.first) }
        .thenBy { order.indexOf(it.first.kind) }.thenBy { it.first.name.lowercase() })
}
