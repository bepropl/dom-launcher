package pl.dom.launcher.util

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Wykonuje [block] dla wszystkich naraz (w kolejności listy); null w miejscu tych, które się nie udały. */
suspend fun <T, R> List<T>.parallel(block: suspend (T) -> R): List<R?> = coroutineScope {
    map { item -> async(Dispatchers.IO) { attempt { block(item) } } }.awaitAll()
}

/** Jak runCatching, ale nie połyka przerwania zadania (np. gdy ktoś szybko zmienił sezon). */
inline fun <T> attempt(block: () -> T): T? = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    null
}

/** Jak runCatching, ale przerwane zadanie nie udaje błędu (inaczej na ekranie na chwilę pojawia się „nie udało się”). */
inline fun <T> catching(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    Result.failure(e)
}

/** Opis błędu na ekran: brak sieci po ludzku, a nie „Unable to resolve host…”. */
fun screenError(e: Throwable?, other: String): String =
    if (e is java.io.IOException) "Brak połączenia z internetem." else e?.message ?: other

/**
 * Skleja prośby o tę samą pracę: kto poprosi, zanim się zaczęła, korzysta z jednego wykonania.
 * Prośba w trakcie wykonywania daje jeszcze tylko jedno następne – 10 kliknięć to nie 10 odświeżeń.
 */
class Coalesce(private val lock: Mutex = Mutex()) {
    private val asked = java.util.concurrent.atomic.AtomicLong()
    private var done = 0L

    suspend fun run(block: suspend () -> Unit) {
        val ticket = asked.incrementAndGet()
        lock.withLock {
            if (done >= ticket) return
            val before = done
            done = asked.get()
            try {
                block()
            } catch (e: Throwable) {
                // Przerwane w połowie: następni w kolejce mają to zrobić od nowa.
                done = before
                throw e
            }
        }
    }
}
