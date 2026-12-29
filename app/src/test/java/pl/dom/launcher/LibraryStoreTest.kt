package pl.dom.launcher

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import pl.dom.launcher.media.Episode
import pl.dom.launcher.media.FollowedShow
import pl.dom.launcher.media.Library
import pl.dom.launcher.media.LibraryStore
import pl.dom.launcher.media.MediaType
import java.io.File

class LibraryStoreTest {
    @get:Rule val dir = TemporaryFolder()

    private val show = FollowedShow(1000, "Serial", null, null, "Netflix", Episode(1, 2), seasons = mapOf(1 to 8))
    private fun store() = LibraryStore(dir.root)
    private fun filled() = store().also { runBlocking { it.update { l -> l.copy(shows = listOf(show)) } } }

    @Test fun survivesRestart() {
        filled()
        assertEquals(listOf(show), store().state.value.shows)
    }

    @Test fun tornFileFallsBackToLastGoodCopy() {
        filled()
        store() // start z dobrym plikiem robi kopię
        val file = File(dir.root, "library.json")
        file.writeText(file.readText().take(40))
        assertEquals("Serial", store().state.value.shows.single().name)
    }

    @Test fun badImportChangesNothing() {
        val s = filled()
        listOf(
            "to nie json", "{}", """{"shows":[],"watchlist":[]}""", """{"inne":1}""",
            """{"shows":[{"name":"bez numeru"}]}""", """{"shows":["tekst"]}""",
        ).forEach { bad ->
            assertNotNull(bad, runCatching { runBlocking { s.import(bad) } }.exceptionOrNull())
            assertEquals(bad, 1, s.state.value.shows.size)
        }
        assertEquals(1, store().state.value.shows.size)
    }

    @Test fun goodImportWorks() {
        val exported = filled().export()
        val other = LibraryStore(dir.newFolder())
        runBlocking { other.import(exported) }
        assertEquals(listOf(show), other.state.value.shows)
    }

    @Test fun clearedListsDoNotComeBack() {
        filled()
        val s = store() // start robi też kopię
        runBlocking { s.clear() }
        assertEquals(Library(), s.state.value)
        assertEquals(Library(), store().state.value)
        assertTrue(dir.root.listFiles().orEmpty().none { it.name.startsWith("library") })
    }

    @Test fun movieWithTheSameNumberIsNotFollowed() {
        val lib = Library(shows = listOf(show))
        assertNull(lib.followedShow(MediaType.MOVIE, 1000))
        assertTrue(lib.followedShow(MediaType.TV, 1000) == show)
    }
}
