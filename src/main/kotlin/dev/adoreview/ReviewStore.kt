package dev.adoreview

import com.google.gson.Gson
import com.intellij.openapi.components.*
import com.intellij.openapi.project.Project

/** A comment written but not sent yet. */
data class Draft(
    var path: String = "", var originalPath: String = "", var trackingId: Int = 0, var iterationId: Int = 0,
    var rightSide: Boolean = true, var startLine: Int = 1, var endLine: Int = 1, var endOffset: Int = 1,
    var text: String = "",
) {
    val anchor get() = Anchor(rightSide, startLine, endLine, endOffset)
}

/** What this user did on one pull request. Stays on this computer. */
data class PrMemory(
    var reviewedIteration: Int = 0,
    var reviewedCommit: String = "",
    /** Path of a viewed file to the version that was seen. */
    var viewed: MutableMap<String, String> = mutableMapOf(),
    var drafts: MutableList<Draft> = mutableListOf(),
    /** Last time this changed or its pull request was seen active. */
    var touched: Long = 0,
)

private const val KEEP_MILLIS = 90L * 24 * 3600 * 1000

/** Nothing worth keeping: no unpublished comment, and the pull request has been gone for a long time. */
fun expired(memory: PrMemory, now: Long) = memory.drafts.isEmpty() && memory.touched > 0 && now - memory.touched > KEEP_MILLIS

/** Saved in the workspace file of the project, never shared with the repository. */
@Service(Service.Level.PROJECT)
@State(name = "AdoReviewStore", storages = [Storage(StoragePathMacros.WORKSPACE_FILE)])
class ReviewStore : PersistentStateComponent<ReviewStore.State> {
    class State {
        var memories: MutableMap<String, String> = mutableMapOf()
    }

    private var state = State()
    private val gson = Gson()
    private val cache = mutableMapOf<String, PrMemory>()

    override fun getState() = state
    override fun loadState(s: State) {
        state = s
        cache.clear()
    }

    @Synchronized
    fun memory(pr: PullRequest): PrMemory = cache.getOrPut(key(pr)) {
        state.memories[key(pr)]?.let { runCatching { gson.fromJson(it, PrMemory::class.java) }.getOrNull() } ?: PrMemory()
    }

    @Synchronized
    fun save(pr: PullRequest) {
        memory(pr).touched = System.currentTimeMillis()
        state.memories[key(pr)] = gson.toJson(memory(pr))
    }

    /** Drops what is left of long closed pull requests of [repos]. Call only with the complete list of [active] ones. */
    @Synchronized
    fun purge(repos: Set<RepoRef>, active: List<PullRequest>, now: Long = System.currentTimeMillis()) {
        val alive = active.map(::key).toSet()
        for ((key, json) in state.memories.toMap()) {
            if (repos.none { key.substringBeforeLast('/') == it.toString() }) continue
            val memory = cache[key] ?: runCatching { gson.fromJson(json, PrMemory::class.java) }.getOrNull() ?: continue
            when {
                expired(memory, now) && key !in alive -> {
                    state.memories.remove(key)
                    cache.remove(key)
                }
                // Count from the last time it was seen, also for entries saved before this date existed.
                key in alive || memory.touched == 0L -> {
                    memory.touched = now
                    state.memories[key] = gson.toJson(memory)
                }
            }
        }
    }

    private fun key(pr: PullRequest) = "${pr.repo}/${pr.id}"

    companion object {
        fun get(project: Project): ReviewStore = project.service()
    }
}
