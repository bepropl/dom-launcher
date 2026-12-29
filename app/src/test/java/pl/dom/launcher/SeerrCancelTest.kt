package pl.dom.launcher

import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import pl.dom.launcher.media.MediaType
import pl.dom.launcher.media.Seerr

/** Anulowanie nie może skasować pobranego filmu – także wtedy, gdy Seerr jeszcze o nim nie wie. */
class SeerrCancelTest {
    private val server = MockWebServer()
    private val deleted = mutableListOf<String>()
    private var scanned = false

    private fun seerr(statusAfterScan: Int, scanWorks: Boolean = true): Seerr {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path!!.substringBefore('?').removePrefix("/api/v1")
                if (request.method == "DELETE") { deleted += path; return MockResponse().setResponseCode(204) }
                return when {
                    path.endsWith("/run") -> { scanned = scanWorks; MockResponse().setResponseCode(if (scanWorks) 200 else 403).setBody("{}") }
                    path == "/settings/jobs" -> MockResponse().setBody("""[{"id":"radarr-scan","running":false},{"id":"sonarr-scan","running":false}]""")
                    else -> MockResponse().setBody("""{"mediaInfo":{"id":7,"status":${if (scanned) statusAfterScan else 3},"requests":[{"id":5}]}}""")
                }
            }
        }
        server.start()
        return Seerr(server.url("/").toString(), "klucz")
    }

    @After fun stop() = server.shutdown()

    @Test fun finishedMovieIsKept() {
        val error = runCatching { seerr(statusAfterScan = 5).cancel(MediaType.MOVIE, 1) }.exceptionOrNull()
        assertTrue(error?.message.orEmpty(), error?.message.orEmpty().contains("już pobrany"))
        assertEquals(emptyList<String>(), deleted)
    }

    @Test fun partlyFinishedShowIsKept() {
        assertTrue(runCatching { seerr(statusAfterScan = 4).cancel(MediaType.TV, 1) }.isFailure)
        assertEquals(emptyList<String>(), deleted)
    }

    @Test fun nothingIsDeletedWithoutCheck() {
        assertTrue(runCatching { seerr(statusAfterScan = 5, scanWorks = false).cancel(MediaType.MOVIE, 1) }.isFailure)
        assertEquals(emptyList<String>(), deleted)
    }

    @Test fun unfinishedRequestIsCancelled() {
        seerr(statusAfterScan = 3).cancel(MediaType.MOVIE, 1)
        assertEquals(listOf("/request/5", "/media/7/file", "/media/7"), deleted)
    }

    @Test fun downloadThatJustEndedIsKept() {
        assertTrue(runCatching { seerr(statusAfterScan = 3).cancel(MediaType.MOVIE, 1, wasDownloading = true) }.isFailure)
        assertEquals(emptyList<String>(), deleted)
    }
}
