package pl.dom.launcher.data

import android.content.Context
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import pl.dom.launcher.ha.HaConfig

private val Context.dataStore by preferencesDataStore(name = "launcher")

/** Jakość domku na ekranie głównym. */
enum class HouseMode { FULL, ECO, OFF }

/**
 * Gdzie stoi ten telewizor: w domu, u gościa (np. sypialnia gościnna) albo w podróży
 * (kamper na wynajem, przenośny projektor) – wtedy bez domku, Home Assistanta i NAS-a.
 */
enum class TvMode { HOME, GUEST, TRAVEL }

/** Serwis streamingowy z TMDB (np. Netflix = 8), wybrany na stronie w telefonie. */
data class StreamingProvider(val id: Int, val name: String)

/** Zwykłe (niesekretne) ustawienia launchera. Klucze i tokeny trzyma [SecretStore]. */
data class LauncherSettings(
    /** Pakiety aplikacji w dolnym rzędzie, w kolejności. Pusta lista = domyślny zestaw. */
    val favorites: List<String>,
    /** Po ilu minutach bez pilota włącza się tryb spoczynku (0 = nigdy). */
    val idleMinutes: Int,
    val haUrl: String,
    val embyUrl: String,
    /** Adres Seerr (zamówienia na NAS). */
    val seerrUrl: String = "",
    /** Wielkość domku 1–5 (3 = domyślna). */
    val houseSize: Int = 3,
    /** Tryb gościa (np. telewizor w sypialni gościnnej) i profil Emby gościa. */
    val mode: TvMode = TvMode.HOME,
    /** Tryb podróżny: „Nasz wyjazd” – Wasze listy są na tym telewizorze. */
    val ourTrip: Boolean = false,
    val guestEmbyProfile: String = "",
    val houseMode: HouseMode,
    /** Serwisy, które macie – Filmy i Seriale pokazują tylko to, co jest w nich dostępne. */
    val providers: List<StreamingProvider>,
    /** Wybrane encje Home Assistanta i zaufany certyfikat. */
    val ha: HaConfig,
    /** Po ilu godzinach wygaszacza ekran robi się całkiem czarny (0 = nigdy). */
    val blankHours: Int = 3,
    /** Czarny ekran od razu w trybie spoczynku, gdy nikogo nie ma w domu (z Home Assistanta). */
    val blankWhenAway: Boolean = true,
    /** Jasność domku 1–5. */
    val houseBrightness: Int = 3,
    /** Aplikacje ukryte z listy „Wszystkie”. */
    val hiddenApps: Set<String> = emptySet(),
    /** „Oddychanie” domku przy nieprzeczytanych powiadomieniach. */
    val houseBreathing: Boolean = true,
    /** Co ile sekund domek „oddycha” (10, 30, 60, 90). */
    val breathEvery: Int = 60,
    /** Wi-Fi dla gości (hasło w zaszyfrowanych kluczach). */
    val guestSsid: String = "",
    val guestSecurity: String = "WPA",
    val guestHidden: Boolean = false,
) {
    val guestMode: Boolean get() = mode == TvMode.GUEST
    val travel: Boolean get() = mode == TvMode.TRAVEL

    /** Zębatka za PIN-em, na Starcie same ulubione, a w rankingu tylko to, co da się tu obejrzeć. */
    val limited: Boolean get() = mode != TvMode.HOME

    /** Bez Waszych list: gość, a w podróży najemca (gdy „Nasz wyjazd” jest wyłączony). */
    val withoutLists: Boolean get() = guestMode || (travel && !ourTrip)
}

class SettingsRepository(private val context: Context) {

    private object Keys {
        val favorites = stringPreferencesKey("favorites")
        val idleMinutes = intPreferencesKey("idle_minutes")
        val haUrl = stringPreferencesKey("ha_url")
        val embyUrl = stringPreferencesKey("emby_url")
        val seerrUrl = stringPreferencesKey("seerr_url")
        val houseSize = intPreferencesKey("house_size")
        val guestMode = intPreferencesKey("guest_mode")
        val travelMode = intPreferencesKey("travel_mode")
        val ourTrip = intPreferencesKey("our_trip")
        val guestEmbyProfile = stringPreferencesKey("guest_emby_profile")
        val houseMode = stringPreferencesKey("house_mode")
        val providers = stringPreferencesKey("providers")
        val haConfig = stringPreferencesKey("ha_config")
        val blankHours = intPreferencesKey("blank_hours")
        val blankWhenAway = intPreferencesKey("blank_when_away")
        val houseBrightness = intPreferencesKey("house_brightness")
        val hiddenApps = stringPreferencesKey("hidden_apps")
        val houseBreathing = intPreferencesKey("house_breathing")
        val breathEvery = intPreferencesKey("breath_every")
        val guestSsid = stringPreferencesKey("guest_ssid")
        val guestSecurity = stringPreferencesKey("guest_security")
        val guestHidden = intPreferencesKey("guest_hidden")
    }

    val flow: Flow<LauncherSettings> = context.dataStore.data.map { it.toSettings() }

    suspend fun current(): LauncherSettings = flow.first()

    suspend fun setFavorites(packages: List<String>) = context.dataStore.edit {
        it[Keys.favorites] = packages.distinct().joinToString(",")
    }

    suspend fun setIdleMinutes(minutes: Int) = context.dataStore.edit {
        it[Keys.idleMinutes] = minutes.coerceIn(0, 240)
    }

    suspend fun setHaUrl(url: String) = context.dataStore.edit { it[Keys.haUrl] = url.trim().trimEnd('/') }

    suspend fun setSeerrUrl(url: String) = context.dataStore.edit { it[Keys.seerrUrl] = url.trim().trimEnd('/') }

    /** Zmiana trybu. Wejście w podróżny kasuje też wszystko, co prowadzi do domu – wołać przez [Travel]. */
    suspend fun setMode(mode: TvMode) = context.dataStore.edit {
        val wasTravel = (it[Keys.travelMode] ?: 0) == 1
        it[Keys.guestMode] = if (mode == TvMode.GUEST) 1 else 0
        it[Keys.travelMode] = if (mode == TvMode.TRAVEL) 1 else 0
        if (mode != TvMode.TRAVEL) it[Keys.ourTrip] = 0
        if (mode == TvMode.TRAVEL && !wasTravel) {
            it[Keys.ourTrip] = 0
            listOf(Keys.haUrl, Keys.embyUrl, Keys.seerrUrl, Keys.haConfig, Keys.guestEmbyProfile, Keys.guestSsid, Keys.providers).forEach { key -> it.remove(key) }
        }
    }

    suspend fun setOurTrip(on: Boolean) = context.dataStore.edit { it[Keys.ourTrip] = if (on) 1 else 0 }

    suspend fun setGuestEmbyProfile(name: String) = context.dataStore.edit { it[Keys.guestEmbyProfile] = name.trim() }

    suspend fun setHouseSize(level: Int) = context.dataStore.edit { it[Keys.houseSize] = level.coerceIn(1, 5) }

    suspend fun setEmbyUrl(url: String) = context.dataStore.edit { it[Keys.embyUrl] = url.trim().trimEnd('/') }

    suspend fun setHouseMode(mode: HouseMode) = context.dataStore.edit { it[Keys.houseMode] = mode.name }

    suspend fun setHiddenApps(packages: Set<String>) = context.dataStore.edit { it[Keys.hiddenApps] = packages.joinToString("|") }

    suspend fun setHouseBreathing(on: Boolean) = context.dataStore.edit { it[Keys.houseBreathing] = if (on) 1 else 0 }

    suspend fun setBreathEvery(seconds: Int) = context.dataStore.edit { it[Keys.breathEvery] = seconds }

    suspend fun setGuestWifi(ssid: String, security: String, hidden: Boolean) = context.dataStore.edit {
        it[Keys.guestSsid] = ssid
        it[Keys.guestSecurity] = security
        it[Keys.guestHidden] = if (hidden) 1 else 0
    }

    suspend fun setHouseBrightness(level: Int) = context.dataStore.edit { it[Keys.houseBrightness] = level.coerceIn(1, 5) }

    suspend fun setBlankHours(hours: Int) = context.dataStore.edit { it[Keys.blankHours] = hours.coerceIn(0, 24) }

    suspend fun setBlankWhenAway(on: Boolean) = context.dataStore.edit { it[Keys.blankWhenAway] = if (on) 1 else 0 }

    suspend fun setHaConfig(config: HaConfig) = context.dataStore.edit { it[Keys.haConfig] = config.toJson() }

    suspend fun updateHaConfig(change: (HaConfig) -> HaConfig) = context.dataStore.edit { prefs ->
        prefs[Keys.haConfig] = change(HaConfig.fromJson(prefs[Keys.haConfig])).toJson()
    }

    /** Zapis jako „8:Netflix|337:Disney Plus”. */
    suspend fun setProviders(providers: List<StreamingProvider>) = context.dataStore.edit { prefs ->
        prefs[Keys.providers] = providers.joinToString("|") { "${it.id}:${it.name.replace("|", " ")}" }
    }

    private fun Preferences.toSettings() = LauncherSettings(
        favorites = this[Keys.favorites].orEmpty().split(',').filter { it.isNotBlank() },
        idleMinutes = this[Keys.idleMinutes] ?: 5,
        haUrl = this[Keys.haUrl].orEmpty(),
        embyUrl = this[Keys.embyUrl].orEmpty(),
        seerrUrl = this[Keys.seerrUrl].orEmpty(),
        houseSize = this[Keys.houseSize] ?: 3,
        mode = when {
            (this[Keys.travelMode] ?: 0) == 1 -> TvMode.TRAVEL
            (this[Keys.guestMode] ?: 0) == 1 -> TvMode.GUEST
            else -> TvMode.HOME
        },
        ourTrip = (this[Keys.ourTrip] ?: 0) == 1,
        guestEmbyProfile = this[Keys.guestEmbyProfile].orEmpty(),
        houseMode = runCatching { HouseMode.valueOf(this[Keys.houseMode] ?: "FULL") }.getOrDefault(HouseMode.FULL),
        providers = this[Keys.providers].orEmpty().split('|').mapNotNull { entry ->
            val id = entry.substringBefore(':').toIntOrNull() ?: return@mapNotNull null
            StreamingProvider(id, entry.substringAfter(':'))
        },
        ha = HaConfig.fromJson(this[Keys.haConfig]),
        blankHours = this[Keys.blankHours] ?: 3,
        blankWhenAway = (this[Keys.blankWhenAway] ?: 1) == 1,
        houseBrightness = this[Keys.houseBrightness] ?: 3,
        hiddenApps = this[Keys.hiddenApps].orEmpty().split('|').filter { it.isNotBlank() }.toSet(),
        houseBreathing = (this[Keys.houseBreathing] ?: 1) == 1,
        breathEvery = this[Keys.breathEvery] ?: 60,
        guestSsid = this[Keys.guestSsid].orEmpty(),
        guestSecurity = this[Keys.guestSecurity] ?: "WPA",
        guestHidden = (this[Keys.guestHidden] ?: 0) == 1,
    )
}
