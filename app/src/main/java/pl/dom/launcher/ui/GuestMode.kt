package pl.dom.launcher.ui

import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Tryb gościa (np. telewizor w sypialni gościnnej): bez domku, osób w domu i powiadomień,
 * tylko ulubione aplikacje, Filmy i Seriale tylko do oglądania; zębatka za PIN-em.
 */
object GuestMode {
    val on = MutableStateFlow(false)
    val active: Boolean get() = on.value
}
