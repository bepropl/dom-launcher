package pl.dom.launcher

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import pl.dom.launcher.media.Because
import pl.dom.launcher.media.EmbyItem
import pl.dom.launcher.media.Feeds
import pl.dom.launcher.media.FeedsCache
import pl.dom.launcher.media.MediaItem
import pl.dom.launcher.media.MediaType
import pl.dom.launcher.util.Coalesce
import pl.dom.launcher.util.parallel
import java.io.File

class SpeedTest {
    @get:Rule val dir = TemporaryFolder()

    @Test fun tenRequestsDuringOneRunGiveOnlyOneMore() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val once = Coalesce()
        var runs = 0
        val first = launch { once.run { runs++; gate.await() } }
        yield()
        val rest = List(10) { launch { once.run { runs++ } } }
        yield()
        gate.complete(Unit)
        first.join(); rest.forEach { it.join() }
        assertEquals(2, runs)
        once.run { runs++ }
        assertEquals(3, runs)
    }

    @Test fun parallelKeepsOrderAndSkipsFailures() = runBlocking {
        assertEquals(listOf(10, null, 30), listOf(1, 2, 3).parallel { if (it == 2) error("x") else it * 10 })
    }

    @Test fun savedListsComeBackWithoutTheKeyInFile() {
        val movie = MediaItem(1, MediaType.MOVIE, "Film", "/p.jpg", null, "2024", "opis", 7.5, "Netflix", "2024-01-01")
        val emby = EmbyItem("e1", "Odcinek", "s. 1", "http://nas/emby/x?maxWidth=640&api_key=taj+ny", 0.5f, false, "s1", 1, 2, "Tytuł", 12, 99)
            .copy(imageUrl = "http://nas/emby/x?maxWidth=640&api_key=tajny")
        val feeds = Feeds(movies = listOf(movie), embyResume = listOf(emby), becauseMovies = Because("Inny", listOf(movie)))
        val cache = FeedsCache(dir.root)
        cache.save("", feeds, listOf(movie), "tajny")
        assertFalse(File(dir.root, "feeds.json").readText().contains("tajny"))
        val back = cache.load("", "tajny")!!
        assertEquals(feeds, back.feeds)
        assertEquals(listOf(movie), back.recentNas)
        assertNull("cudzy profil", cache.load("Goscie", "tajny"))
    }
}
