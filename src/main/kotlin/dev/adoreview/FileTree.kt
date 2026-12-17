package dev.adoreview

/** A folder of changed files. A chain of single folders is one entry, as in the Project view. */
class Folder(val name: String, val path: String, val folders: List<Folder>, val files: List<Change>) {
    fun all(): List<Change> = folders.flatMap { it.all() } + files
}

fun fileTree(changes: List<Change>): Folder = folder("", "", changes)

private fun folder(name: String, path: String, changes: List<Change>): Folder {
    fun rest(change: Change) = change.path.removePrefix("$path/")
    val (deeper, here) = changes.partition { '/' in rest(it) }
    val folders = deeper.groupBy { rest(it).substringBefore('/') }.toSortedMap(String.CASE_INSENSITIVE_ORDER)
        .map { (child, inside) -> compact(folder(child, "$path/$child", inside)) }
    return Folder(name, path, folders, here.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { rest(it) }))
}

private fun compact(folder: Folder): Folder {
    val only = folder.folders.singleOrNull()
    if (only == null || folder.files.isNotEmpty()) return folder
    return Folder("${folder.name}/${only.name}", only.path, only.folders, only.files)
}
