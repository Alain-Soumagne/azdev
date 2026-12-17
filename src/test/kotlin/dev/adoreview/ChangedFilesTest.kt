package dev.adoreview

import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.testFramework.TestActionEvent
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.JBList
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.UIUtil
import java.awt.Container
import java.awt.event.KeyEvent
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import javax.swing.JComponent

class ChangedFilesTest : BasePlatformTestCase() {
    private fun change(path: String) = Change(path, path, "add", 0, path)

    private val icons = listOf("add", "close", "open").map { "/src/main/assets/icons/$it.svg" }
    private val changes = (icons + "/src/Counter.kt" + "/NOTES.md").map(::change)

    private fun review(id: Int) = Review(
        project,
        PullRequest(RepoRef("demo", "repo"), id, "t", "", "a", "refs/heads/f", "refs/heads/main", false, emptyList()),
        Iteration(1, "abc", "def"), changes, emptyList(),
    )

    private fun press(component: JComponent, key: Int) {
        val event = KeyEvent(component, KeyEvent.KEY_PRESSED, 0, 0, key, KeyEvent.CHAR_UNDEFINED)
        component.keyListeners.forEach { it.keyPressed(event) }
    }

    fun testSpaceMarksEverySelectedFileOfTheList() {
        val review = review(1)
        val files = ChangedFiles { review }.apply { install({}, DefaultActionGroup()); show(changes) }
        val list = UIUtil.findComponentOfType(files, JBList::class.java)!!
        list.selectedIndices = intArrayOf(1, 2, 3)

        press(list, KeyEvent.VK_SPACE)
        assertEquals(3, changes.count(review::isViewed))
        assertNull(files.single())

        press(list, KeyEvent.VK_SPACE)
        assertEquals(0, changes.count(review::isViewed))
    }

    fun testSpaceMarksAWholeFolderOfTheTree() {
        val review = review(2)
        val files = ChangedFiles { review }.apply { install({}, DefaultActionGroup()); show(changes) }
        files.treeToggle.setSelected(TestActionEvent.createTestEvent(), true)
        try {
            val tree = UIUtil.findComponentOfType(files, Tree::class.java)!!
            fun row(label: String) = (0 until tree.rowCount).first {
                val node = tree.getPathForRow(it).lastPathComponent as javax.swing.tree.DefaultMutableTreeNode
                (node.userObject as? Folder)?.name == label
            }
            tree.setSelectionRow(row("main/assets/icons"))

            press(tree, KeyEvent.VK_SPACE)
            assertEquals(icons, changes.filter(review::isViewed).map { it.path })
            assertNull(files.single())

            files.refresh()
            picture(files, "tree")
            // A reload keeps the selected folder and what was collapsed.
            tree.collapseRow(row("main/assets/icons"))
            val rows = tree.rowCount
            files.show(changes)
            assertEquals(rows, tree.rowCount)
            assertEquals(3, files.selected().size)
        } finally {
            files.treeToggle.setSelected(TestActionEvent.createTestEvent(), false)
        }
        picture(files, "list")
    }

    fun testViewedFilesLeaveTheListAndTheSelectionMovesOn() {
        val review = review(3)
        val files = ChangedFiles { review }.apply { install({}, DefaultActionGroup()); show(changes) }
        review.onChange { files.refresh() } // as the pull request panel does
        val list = UIUtil.findComponentOfType(files, JBList::class.java)!!
        val event = TestActionEvent.createTestEvent()
        files.toReviewToggle.setSelected(event, true)
        try {
            list.selectedIndex = 1
            press(list, KeyEvent.VK_SPACE)
            assertEquals(changes.size - 1, files.shownCount)
            assertEquals(1, list.selectedIndex)
            assertNotNull(files.single())

            // A mark set elsewhere, from the diff for instance, also removes the file.
            review.setViewed(changes, true)
            files.refresh()
            assertEquals(0, files.shownCount)
            assertEquals("Nothing left to review", list.emptyText.text)
        } finally {
            files.toReviewToggle.setSelected(event, false)
        }
        assertEquals(changes.size, files.shownCount)
    }

    fun testHiddenKindsAreNotListedNorMarked() {
        val review = review(4)
        val mixed = listOf(change("/a.kt"), Change("/b.kt", "/b.kt", "edit", 0, "b"),
            Change("/c.kt", "/old.kt", "edit, rename", 0, "c"), Change("/d.kt", "/d.kt", "delete", 0, "d"))
        val files = ChangedFiles { review }.apply { install({}, DefaultActionGroup()); show(mixed) }
        val list = UIUtil.findComponentOfType(files, JBList::class.java)!!
        val event = TestActionEvent.createTestEvent()
        files.kindToggles[ChangeKind.ADDED.ordinal].setSelected(event, false)
        files.kindToggles[ChangeKind.RENAMED.ordinal].setSelected(event, false)
        assertEquals(2, files.shownCount)

        list.selectedIndices = intArrayOf(0, 1)
        press(list, KeyEvent.VK_SPACE)
        assertEquals(listOf("/b.kt", "/d.kt"), mixed.filter(review::isViewed).map { it.path })

        files.resetKinds()
        files.show(mixed)
        assertEquals(4, files.shownCount)
    }

    /** Renders off screen when ADOREVIEW_PICTURES names a folder, to look at the layout. */
    private fun picture(component: JComponent, name: String) {
        val folder = System.getenv("ADOREVIEW_PICTURES") ?: return
        component.setSize(520, 260)
        fun layout(c: Container) {
            c.doLayout()
            c.components.filterIsInstance<Container>().forEach(::layout)
        }
        layout(component)
        val image = BufferedImage(520, 260, BufferedImage.TYPE_INT_RGB)
        image.createGraphics().also(component::paint).dispose()
        ImageIO.write(image, "png", File(folder, "$name.png"))
    }
}
