package dev.adoreview

import org.junit.Assert.assertEquals
import org.junit.Test

class FileTreeTest {
    private fun change(path: String) = Change(path, path, "add", 0)

    @Test
    fun groupsFilesByFolderAndCompactsSingleChains() {
        val root = fileTree(listOf("/README.md", "/src/main/assets/b.png", "/src/main/assets/A.png", "/docs/x.md").map(::change))

        assertEquals(listOf("docs", "src/main/assets"), root.folders.map { it.name })
        assertEquals("/src/main/assets", root.folders[1].path)
        assertEquals(listOf("/src/main/assets/A.png", "/src/main/assets/b.png"), root.folders[1].files.map { it.path })
        assertEquals(listOf("/README.md"), root.files.map { it.path })
        assertEquals(4, root.all().size)
    }

    @Test
    fun keepsAFolderThatHasFilesOfItsOwn() {
        val root = fileTree(listOf("/a/one.txt", "/a/b/two.txt").map(::change))

        assertEquals(listOf("a"), root.folders.map { it.name })
        assertEquals(listOf("b"), root.folders[0].folders.map { it.name })
        assertEquals(2, root.folders[0].all().size)
    }
}
