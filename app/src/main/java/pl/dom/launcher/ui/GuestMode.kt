package pl.dom.launcher.ui

import kotlinx.coroutines.flow.MutableStateFlow
import pl.dom.launcher.data.LauncherSettings
import pl.dom.launcher.media.TmdbImages

/**
 * Telewizor poza Waszym salonem: tryb gościa (np. sypialnia gościnna) albo podróżny (kamper, projektor).
 * Bez domku, osób w domu i powiadomień, tylko ulubione aplikacje, w rankingu to, co da się tu obejrzeć;
 * zębatka za PIN-em.
 */
object GuestMode {
    /** Tryb gościa albo podróżny. */
    val on = MutableStateFlow(false)
    val active: Boolean get() = on.value

    /** Tylko oglądanie: bez list, obserwowania i oznaczania obejrzanych. W podróży wyłącza to „Nasz wyjazd”. */
    val viewOnly = MutableStateFlow(false)

    /** Tryb podróżny: nie ma Home Assistanta ani NAS-a. */
    val travel = MutableStateFlow(false)

    fun apply(s: LauncherSettings) {
        // Poza domem internet jest zwykle z telefonu – mniejsze obrazki.
        TmdbImages.small = s.travel
        on.value = s.limited
        viewOnly.value = s.withoutLists
        travel.value = s.travel
    }
}
