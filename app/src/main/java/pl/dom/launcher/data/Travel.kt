package pl.dom.launcher.data

import pl.dom.launcher.media.MediaRepository
import pl.dom.launcher.ui.WatchPrompt
import pl.dom.launcher.util.ErrorLog

/**
 * Tryb podróżny: pilnuje, żeby na telewizorze poza domem nie było niczego, co prowadzi do domu,
 * a Wasze listy – tylko wtedy, gdy włączony jest „Nasz wyjazd”.
 */
class Travel(
    private val settings: SettingsRepository,
    private val secrets: SecretStore,
    private val media: MediaRepository,
) {
    suspend fun setMode(mode: TvMode) {
        val before = settings.current().mode
        if (mode == before) return
        // Bez PIN-u nikt nie wszedłby już do ustawień.
        check(mode == TvMode.HOME || secrets.has(SecretStore.GUEST_PIN)) { "Najpierw ustaw PIN do zębatki." }
        // Hasło do domowego Wi-Fi dla gości: po wejściu w tryb podróżny wpisujecie sieć kampera.
        if (mode == TvMode.TRAVEL) {
            secrets.put(SecretStore.GUEST_WIFI, null)
            ErrorLog.clear() // bywają w nim adresy domowych serwerów
        }
        settings.setMode(mode)
        clean()
    }

    /** „Nasz wyjazd”: wyłączenie kasuje listy z tego telewizora. */
    suspend fun setOurTrip(on: Boolean) {
        check(settings.current().travel) { "„Nasz wyjazd” działa tylko w trybie podróżnym." }
        settings.setOurTrip(on)
        clean()
    }

    /** Kasuje, czego w podróży ma nie być. Wołane też przy starcie, gdyby prąd odcięto w połowie. */
    suspend fun clean() {
        val s = settings.current()
        if (!s.travel) return
        HOME_KEYS.filter(secrets::has).forEach { secrets.put(it, null) }
        if (s.withoutLists) {
            WatchPrompt.clear()
            media.forgetLists()
        }
    }

    companion object {
        /** Klucze do domu – w trybie podróżnym nie da się ich nawet wpisać. */
        val HOME_KEYS = listOf(SecretStore.HA_TOKEN, SecretStore.EMBY_KEY, SecretStore.SEERR_KEY)
    }
}
