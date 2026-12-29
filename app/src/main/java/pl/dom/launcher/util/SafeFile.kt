package pl.dom.launcher.util

import java.io.File
import java.io.FileOutputStream

/** Zapis odporny na odcięcie prądu: najpierw cały plik obok, dopiero potem podmiana. */
object SafeFile {
    @Synchronized
    fun write(file: File, text: String) {
        val tmp = File(file.path + ".tmp")
        FileOutputStream(tmp).use { out ->
            out.write(text.toByteArray(Charsets.UTF_8))
            out.fd.sync()
        }
        if (!tmp.renameTo(file)) throw java.io.IOException("Nie udało się zapisać ${file.name}")
    }
}

/** Przerwa między próbami połączenia: rośnie po nieudanych, wraca do początku po udanym połączeniu. */
class Backoff(private val first: Long = 5_000L, private val max: Long = 60_000L) {
    private var next = first

    fun connected() { next = first }

    /** Ile czekać teraz (kolejna przerwa będzie dwa razy dłuższa). */
    fun take(): Long = next.also { next = (next * 2).coerceAtMost(max) }
}
