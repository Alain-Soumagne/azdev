package dev.adoreview

import java.net.URLEncoder

/** Addresses of the Azure DevOps Server web pages. */
class WebLinks(collectionUrl: String) {
    private val base = collectionUrl.trim().trimEnd('/')

    private fun seg(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
    private fun project(r: RepoRef) = "$base/${seg(r.project)}"

    fun repository(r: RepoRef) = "${project(r)}/_git/${seg(r.repo)}"
    fun pullRequests(r: RepoRef) = "${repository(r)}/pullrequests"
    fun pullRequest(r: RepoRef, id: Int) = "${repository(r)}/pullrequest/$id"
    fun discussion(r: RepoRef, id: Int, thread: Int) = "${pullRequest(r, id)}?discussionId=$thread"
    fun pullRequestFile(r: RepoRef, id: Int, path: String) = "${pullRequest(r, id)}?_a=files&path=${seg(path)}"
    fun branches(r: RepoRef) = "${repository(r)}/branches"
    fun branch(r: RepoRef, name: String) = "${repository(r)}?version=GB${seg(name)}"
    fun tag(r: RepoRef, name: String) = "${repository(r)}?version=GT${seg(name)}"
    fun compare(r: RepoRef, from: String, to: String) =
        "${repository(r)}/branchCompare?baseVersion=GB${seg(from)}&targetVersion=GB${seg(to)}"
    fun commits(r: RepoRef) = "${repository(r)}/commits"
    fun commit(r: RepoRef, hash: String) = "${repository(r)}/commit/$hash"
    fun file(r: RepoRef, path: String, branch: String) = "${repository(r)}?path=${seg(path)}&version=GB${seg(branch)}"
    fun pipelines(r: RepoRef) = "${project(r)}/_build"
    fun build(r: RepoRef, id: Int) = "${project(r)}/_build/results?buildId=$id"
    fun releases(r: RepoRef) = "${project(r)}/_release"
    fun workItems(r: RepoRef) = "${project(r)}/_workitems"
    fun workItem(r: RepoRef, id: Int) = "${project(r)}/_workitems/edit/$id"
    fun boards(r: RepoRef) = "${project(r)}/_boards"

    companion object {
        fun current() = WebLinks(AdoSettings.get().state.collectionUrl)
    }
}
