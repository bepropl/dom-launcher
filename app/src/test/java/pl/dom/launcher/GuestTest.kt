package pl.dom.launcher

import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import pl.dom.launcher.ha.HomeAssistant
import pl.dom.launcher.media.Emby
import pl.dom.launcher.media.MediaItem
import pl.dom.launcher.media.MediaType
import pl.dom.launcher.media.watchable
import pl.dom.launcher.util.catching
import kotlinx.coroutines.CancellationException

class GuestTest {
    private val server = MockWebServer()

    @After fun stop() = server.shutdown()

    private fun emby(profile: String?): Emby {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path!!.substringBefore('?')
                return MockResponse().setBody(
                    if (path == "/emby/Users") """[{"Id":"a","Name":"Dom"},{"Id":"b","Name":"Goscie"}]"""
                    else """{"Items":[{"Id":"1","Type":"Movie","Name":"z ${path.split('/')[3]}","ProviderIds":{"Tmdb":"7"}},{"Id":"2","Type":"Series","Name":"x","ProviderIds":{"tmdb":"7"}},{"Id":"3","Type":"Movie","ProviderIds":{}}]}""",
                )
            }
        }
        server.start()
        return Emby(server.url("/").toString(), "klucz", profile)
    }

    @Test fun guestSeesOnlyOwnProfile() = assertEquals("z b", emby("goscie").resume().first().title)

    @Test fun missingGuestProfileIsAnErrorNotSomeoneElse() {
        assertTrue(runCatching { emby("Usunięty").resume() }.exceptionOrNull()?.message.orEmpty().contains("Usunięty"))
    }

    @Test fun libraryKeepsMoviesAndShowsApart() = assertEquals(setOf("MOVIE:7", "TV:7"), emby(null).library())

    @Test fun rankingKeepsOnlyWatchable() {
        fun item(id: Int, provider: String?) = MediaItem(id, MediaType.MOVIE, "$id", null, null, null, "", null, provider)
        val list = listOf(item(1, "Netflix"), item(2, "Max"), item(3, null), item(4, null))
        assertEquals(listOf(1, 4), list.watchable({ it == "Netflix" }, { it.tmdbId == 4 }).map { it.tmdbId })
    }

    @Test fun haTokenOnlyForOwnServer() {
        val base = "http://192.168.1.5:8123"
        assertTrue(HomeAssistant.sameServer("$base/api/camera_proxy/x", base))
        assertFalse(HomeAssistant.sameServer("http://192.168.1.5/x.jpg", base))
        assertFalse(HomeAssistant.sameServer("https://example.com/x.jpg", base))
    }

    @Test(expected = CancellationException::class) fun cancelledWorkIsNotAnError() {
        catching { throw CancellationException("zmiana sezonu") }
    }
}
