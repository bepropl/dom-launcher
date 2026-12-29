package pl.dom.launcher

import org.junit.Assert.assertEquals
import org.junit.Test
import pl.dom.launcher.util.Backoff

class BackoffTest {
    @Test fun growsAndReturnsToStartAfterConnection() {
        val b = Backoff(5, 60)
        assertEquals(listOf(5L, 10L, 20L, 40L, 60L, 60L), List(6) { b.take() })
        b.connected()
        assertEquals(5L, b.take())
    }
}
