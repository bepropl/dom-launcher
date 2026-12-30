package pl.dom.launcher

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import pl.dom.launcher.data.HouseMode
import pl.dom.launcher.data.LauncherSettings
import pl.dom.launcher.data.TvMode
import pl.dom.launcher.ha.HaConfig
import pl.dom.launcher.media.Feeds
import pl.dom.launcher.media.FeedsCache
import pl.dom.launcher.media.TmdbImages
import pl.dom.launcher.util.screenError
import java.net.UnknownHostException

class TravelTest {
    @get:Rule val dir = TemporaryFolder()

    @After fun reset() { TmdbImages.small = false }

    private fun settings(mode: TvMode, trip: Boolean = false) = LauncherSettings(
        favorites = emptyList(), idleMinutes = 5, haUrl = "", embyUrl = "", mode = mode, ourTrip = trip,
        houseMode = HouseMode.FULL, providers = emptyList(), ha = HaConfig(),
    )

    @Test fun listsOnlyAtHomeAndOnOurTrip() {
        assertFalse(settings(TvMode.HOME).withoutLists)
        assertTrue(settings(TvMode.GUEST).withoutLists)
        assertTrue(settings(TvMode.TRAVEL).withoutLists)
        assertFalse(settings(TvMode.TRAVEL, trip = true).withoutLists)
        assertTrue("gość nigdy nie widzi list", settings(TvMode.GUEST, trip = true).withoutLists)
    }

    @Test fun pinStaysOnOurTrip() {
        assertTrue(settings(TvMode.TRAVEL, trip = true).limited)
        assertFalse(settings(TvMode.HOME).limited)
    }

    @Test fun smallerPicturesInTravel() {
        TmdbImages.small = true
        assertTrue(TmdbImages.poster("/a.jpg")!!.contains("/w185/"))
        TmdbImages.small = false
        assertTrue(TmdbImages.poster("/a.jpg")!!.contains("/w342/"))
    }

    @Test fun savedListsRememberTheirServices() {
        val cache = FeedsCache(dir.root)
        cache.save("podróż", Feeds(), emptyList(), null, rankedFor = "")
        assertEquals("", cache.load("podróż", null)!!.rankedFor)
        cache.save("podróż", Feeds(), emptyList(), null)
        assertNull(cache.load("podróż", null)!!.rankedFor)
    }

    @Test fun noNetworkIsSaidPlainly() {
        assertEquals("Brak połączenia z internetem.", screenError(UnknownHostException("Unable to resolve host"), "x"))
        assertEquals("inny", screenError(IllegalStateException("inny"), "x"))
        assertEquals("x", screenError(null, "x"))
    }
}
