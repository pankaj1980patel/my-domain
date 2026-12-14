package com.mydomain.android.core

import com.mydomain.android.core.RemoteFilesPlan.Reason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteFilesPlanTest {
    @Test fun theBreadcrumbIsTheDeviceThenEachFolder() {
        assertEquals(listOf(RemoteFilesPlan.Crumb(null, "", "")), RemoteFilesPlan.crumbs("", ""))
        val c = RemoteFilesPlan.crumbs("Pictures", "Trip/day 1")
        assertEquals(listOf(null, "Pictures", "Trip", "day 1"), c.map { it.label })
        assertEquals("Trip/day 1", c.last().path)
        assertEquals("Trip", c[2].path)
        assertEquals("", c[1].path)
        assertTrue(c.drop(1).all { it.root == "Pictures" })
    }

    @Test fun upGoesToTheFolderAboveThenTheSharedFolders() {
        assertEquals("Pictures" to "Trip", RemoteFilesPlan.up("Pictures", "Trip/day 1"))
        assertEquals("" to "", RemoteFilesPlan.up("Pictures", ""))
        assertEquals("Pictures" to "", RemoteFilesPlan.up("Pictures", "Trip"))
        assertNull(RemoteFilesPlan.up("", ""))
    }

    @Test fun pathsJoin() {
        assertEquals("a", RemoteFilesPlan.child("", "a"))
        assertEquals("a/b", RemoteFilesPlan.child("a", "b"))
        assertEquals("", RemoteFilesPlan.parent("a"))
    }

    @Test fun newNamesArePlain() {
        for (ok in listOf("a.txt", "My folder", "a (1).jpg")) assertTrue(ok, RemoteFilesPlan.validName(ok))
        for (bad in listOf("", " a", "a ", ".hidden", "a/b", "a\\b", "x:y", "a*b", "a\nb", "a.", "..", "x".repeat(201))) {
            assertFalse(bad, RemoteFilesPlan.validName(bad))
        }
    }

    @Test fun aFolderCannotGoIntoItselfOrWhereItIs() {
        // Moving "Trip" (in Pictures).
        assertFalse(RemoteFilesPlan.canMoveInto("Pictures", "Trip", true, "Pictures", "Trip"))
        assertFalse(RemoteFilesPlan.canMoveInto("Pictures", "Trip", true, "Pictures", "Trip/day 1"))
        assertFalse(RemoteFilesPlan.canMoveInto("Pictures", "Trip", true, "Pictures", ""))
        assertTrue(RemoteFilesPlan.canMoveInto("Pictures", "Trip", true, "Pictures", "Other"))
        assertTrue(RemoteFilesPlan.canMoveInto("Pictures", "Trip", true, "Camera", ""))
        // A look-alike name isn't "inside".
        assertTrue(RemoteFilesPlan.canMoveInto("Pictures", "Trip", true, "Pictures", "Trip2"))
        // A file can't go where it is, but can go into a folder.
        assertFalse(RemoteFilesPlan.canMoveInto("Pictures", "a.jpg", false, "Pictures", ""))
        assertTrue(RemoteFilesPlan.canMoveInto("Pictures", "a.jpg", false, "Pictures", "Trip"))
        // Never into the list of shared folders.
        assertFalse(RemoteFilesPlan.canMoveInto("Pictures", "a.jpg", false, "", ""))
    }

    @Test fun aCopyMayStayInItsFolderButNotGoIntoItself() {
        assertTrue(RemoteFilesPlan.canCopyInto("Pictures", "a.jpg", false, "Pictures", ""))
        assertFalse(RemoteFilesPlan.canCopyInto("Pictures", "Trip", true, "Pictures", "Trip/day 1"))
        assertTrue(RemoteFilesPlan.canCopyInto("Pictures", "Trip", true, "Pictures", ""))
        assertFalse(RemoteFilesPlan.canCopyInto("Pictures", "a.jpg", false, "", ""))
    }

    @Test fun foldersComeFirstThenNames() {
        val e = { n: String, d: Boolean -> RemoteFile(n, d, 0, 0) }
        val sorted = RemoteFilesPlan.sorted(listOf(e("b.txt", false), e("Zed", true), e("A.txt", false), e("apps", true)))
        assertEquals(listOf("apps", "Zed", "A.txt", "b.txt"), sorted.map { it.name })
    }

    @Test fun aDevicesReasonIsUnderstood() {
        assertEquals(Reason.NotAllowed, RemoteFilesPlan.reasonOf("not_allowed"))
        assertEquals(Reason.Taken, RemoteFilesPlan.reasonOf("that name is taken"))
        assertEquals(Reason.NotEmpty, RemoteFilesPlan.reasonOf("the folder isn't empty"))
        assertEquals(Reason.NotFound, RemoteFilesPlan.reasonOf("not found"))
        assertEquals(Reason.NotShared, RemoteFilesPlan.reasonOf("that folder isn't shared"))
        assertEquals(Reason.BadName, RemoteFilesPlan.reasonOf("that name isn't allowed"))
        assertEquals(Reason.Itself, RemoteFilesPlan.reasonOf("a folder can't go into itself"))
        assertEquals(Reason.Access, RemoteFilesPlan.reasonOf("permission denied"))
        assertEquals(Reason.Other, RemoteFilesPlan.reasonOf("something else"))
        assertEquals(Reason.Other, RemoteFilesPlan.reasonOf(null))
    }

    private fun f(n: String, dir: Boolean = false, size: Long = 0, at: Long = 0) = RemoteFile(n, dir, size, at)

    @Test fun kindsFollowTheExtension() {
        assertEquals(RemoteFilesPlan.Kind.Folder, RemoteFilesPlan.kindOf("x.mp4", true))
        assertEquals(RemoteFilesPlan.Kind.Image, RemoteFilesPlan.kindOf("A.JPG", false))
        assertEquals(RemoteFilesPlan.Kind.Video, RemoteFilesPlan.kindOf("film.mkv", false))
        assertEquals(RemoteFilesPlan.Kind.Audio, RemoteFilesPlan.kindOf("s.flac", false))
        assertEquals(RemoteFilesPlan.Kind.Document, RemoteFilesPlan.kindOf("r.pdf", false))
        assertEquals(RemoteFilesPlan.Kind.Archive, RemoteFilesPlan.kindOf("a.zip", false))
        assertEquals(RemoteFilesPlan.Kind.Other, RemoteFilesPlan.kindOf("noext", false))
    }

    @Test fun sortingKeepsFoldersFirst() {
        val l = listOf(f("b", size = 5, at = 1), f("a", size = 9, at = 3), f("Z", true), f("c", size = 1, at = 2), f("y", true))
        assertEquals(listOf("y", "Z", "a", "b", "c"), RemoteFilesPlan.sort(l, RemoteFilesPlan.SortKey.Name, true).map { it.name })
        assertEquals(listOf("Z", "y", "c", "b", "a"), RemoteFilesPlan.sort(l, RemoteFilesPlan.SortKey.Name, false).map { it.name })
        assertEquals(listOf("c", "b", "a"), RemoteFilesPlan.sort(l, RemoteFilesPlan.SortKey.Size, true).filter { !it.dir }.map { it.name })
        assertEquals(listOf("a", "c", "b"), RemoteFilesPlan.sort(l, RemoteFilesPlan.SortKey.Date, false).filter { !it.dir }.map { it.name })
        assertTrue(RemoteFilesPlan.sort(l, RemoteFilesPlan.SortKey.Size, false).take(2).all { it.dir })
    }

    @Test fun searchFiltersByNameIgnoringCase() {
        val l = listOf(f("Holiday.jpg"), f("notes.txt"), f("HOLY.txt"))
        assertEquals(listOf("Holiday.jpg"), RemoteFilesPlan.filter(l, " holi").map { it.name })
        assertEquals(3, RemoteFilesPlan.filter(l, "").size)
        assertTrue(RemoteFilesPlan.filter(l, "zzz").isEmpty())
    }

    @Test fun pasteNeedsEveryItemToFit() {
        val items = listOf("Trip" to true, "a.jpg" to false)
        assertFalse(RemoteFilesPlan.canPaste(true, "Pictures", items, "Pictures", "Trip/day 1"))
        assertTrue(RemoteFilesPlan.canPaste(true, "Pictures", items, "Pictures", "Other"))
        assertFalse(RemoteFilesPlan.canPaste(true, "Pictures", items, "", ""))
        assertFalse(RemoteFilesPlan.canPaste(true, "Pictures", emptyList(), "Pictures", "x"))
        assertTrue(RemoteFilesPlan.canPaste(false, "Pictures", listOf("a.jpg" to false), "Pictures", ""))
    }

    @Test fun homeShortcutsOnlyForFoldersThatExist() {
        // A computer sharing Downloads.
        val pc = RemoteFilesPlan.shortcuts(setOf("Downloads"), null)
        assertEquals(listOf(RemoteFilesPlan.Category.Downloads), pc.map { it.category })
        assertEquals("Downloads" to "", pc[0].root to pc[0].path)
        // A phone sharing its whole storage.
        val top = setOf("Download", "Pictures", "Music", "DCIM", "Android")
        val phone = RemoteFilesPlan.shortcuts(setOf("Storage", "my-domain"), top)
        assertEquals(
            listOf(RemoteFilesPlan.Category.Downloads, RemoteFilesPlan.Category.Images, RemoteFilesPlan.Category.Audio),
            phone.map { it.category },
        )
        assertEquals("Storage" to "Download", phone[0].root to phone[0].path)
        // Storage's top not known yet: nothing guessed from it.
        assertTrue(RemoteFilesPlan.shortcuts(setOf("Storage"), null).isEmpty())
        assertTrue(RemoteFilesPlan.shortcuts(emptySet(), null).isEmpty())
    }

    @Test fun usedSpace() {
        assertEquals(25, RemoteFilesPlan.usedPercent(75, 100))
        assertNull(RemoteFilesPlan.usedPercent(null, 100))
        assertNull(RemoteFilesPlan.usedPercent(5, 0))
        assertEquals(100, RemoteFilesPlan.usedPercent(-5, 10))
    }

    @Test
    fun theCoresNewRefusalsHaveTheirOwnReasons() {
        assertEquals(RemoteFilesPlan.Reason.NotOpenable, RemoteFilesPlan.reasonOf("not_openable"))
        assertEquals(RemoteFilesPlan.Reason.Busy, RemoteFilesPlan.reasonOf("busy"))
        assertEquals(RemoteFilesPlan.Reason.HasShare, RemoteFilesPlan.reasonOf("a shared folder is inside that"))
    }

    @Test
    fun aComputersHomeGivesTheSameShortcutsAsAPhonesStorage() {
        val s = RemoteFilesPlan.shortcuts(setOf("Downloads", "Home"), setOf("Documents", "Pictures", "Movies", "Music", "Library"))
        assertEquals(listOf("Downloads" to "", "Home" to "Pictures", "Home" to "Movies", "Home" to "Music", "Home" to "Documents"), s.map { it.root to it.path })
        assertEquals("Home", RemoteFilesPlan.wholeRoot(setOf("Downloads", "Home")))
        assertEquals(null, RemoteFilesPlan.wholeRoot(setOf("Downloads")))
    }
}
