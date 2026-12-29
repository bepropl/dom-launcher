package pl.dom.launcher.media

import org.json.JSONObject

/**
 * Klient serwera Emby na NAS-ie (klucz API z panelu administracyjnego Emby).
 * Wszystkie metody blokują – wywoływać na Dispatchers.IO.
 */
class Emby(baseUrl: String, private val apiKey: String, private val profile: String? = null) {

    private val base = baseUrl.trim().trimEnd('/').removeSuffix("/emby")

    @Volatile
    private var userId: String? = null

    private fun url(path: String, params: Map<String, String> = emptyMap()): String {
        val query = (params + ("api_key" to apiKey)).entries.joinToString("&") { "${it.key}=${it.value.urlEncode()}" }
        return "$base/emby$path?$query"
    }

    /** Wybrany profil (np. gościa w trybie gościa), a bez wyboru – pierwszy aktywny użytkownik serwera. */
    private fun user(): String = userId ?: httpGetJsonArray(url("/Users"))
        .mapObjects { u ->
            val disabled = u.optJSONObject("Policy")?.optBoolean("IsDisabled") == true
            if (disabled) null else u.optString("Name") to u.optString("Id")
        }
        .let { users ->
            if (profile.isNullOrBlank()) users.firstOrNull()
            // Usunięty albo przemianowany profil gościa: lepiej nie pokazać nic niż dane innej osoby.
            else users.firstOrNull { it.first.equals(profile, ignoreCase = true) } ?: throw IllegalStateException("nie ma profilu „$profile”")
        }
        ?.second
        ?.also { userId = it }
        ?: throw IllegalStateException("Emby: brak aktywnego użytkownika")

    /** Nazwy profili na serwerze (do wyboru profilu gościa na stronie w telefonie). */
    fun userNames(): List<String> = httpGetJsonArray(url("/Users")).mapObjects { u ->
        if (u.optJSONObject("Policy")?.optBoolean("IsDisabled") == true) null else u.optString("Name").ifBlank { null }
    }

    /** Rozpoczęte filmy i odcinki („Kontynuuj”), z TMDB serialu/filmu. */
    fun resume(): List<EmbyItem> =
        httpGetJson(url("/Users/${user()}/Items/Resume", mapOf("Limit" to "12", "Recursive" to "true", "MediaTypes" to "Video", "Fields" to "ProviderIds")))
            .optJSONArray("Items").mapObjects(::parse)
            .map { item -> item.seriesId?.let { sid -> item.copy(tmdbId = seriesTmdb(sid)) } ?: item }

    private val seriesTmdbCache = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /** TMDB serialu w Emby (pamiętane). */
    private fun seriesTmdb(seriesId: String): Int? = seriesTmdbCache[seriesId] ?: runCatching {
        httpGetJson(url("/Users/${user()}/Items/$seriesId", mapOf("Fields" to "ProviderIds")))
            .optJSONObject("ProviderIds")?.let { tmdbOf(it) }
    }.getOrNull()?.also { seriesTmdbCache[seriesId] = it }

    private fun tmdbOf(ids: JSONObject): Int? =
        ids.keys().asSequence().firstOrNull { it.equals("Tmdb", ignoreCase = true) }?.let { ids.optString(it).toIntOrNull() }

    /** Id serwera (do linku do pozycji w aplikacji Emby na Androida). */
    fun serverId(): String? = runCatching { httpGetJson(url("/System/Info/Public")).optString("Id").ifBlank { null } }.getOrNull()

    /** Film albo serial w Emby po jego numerze w TMDB. */
    fun findByTmdb(movie: Boolean, tmdbId: Int): String? =
        httpGetJson(
            url(
                "/Users/${user()}/Items",
                mapOf("Recursive" to "true", "IncludeItemTypes" to if (movie) "Movie" else "Series", "AnyProviderIdEquals" to "tmdb.$tmdbId", "Limit" to "1"),
            ),
        ).optJSONArray("Items").mapObjects { it.optString("Id").ifBlank { null } }.firstOrNull()

    /** Wszystkie filmy i seriale w bibliotece, jako klucze [nasKey] (numery TMDB). */
    fun library(): Set<String> =
        httpGetJson(
            url("/Users/${user()}/Items", mapOf("Recursive" to "true", "IncludeItemTypes" to "Movie,Series", "Fields" to "ProviderIds", "EnableImages" to "false", "EnableUserData" to "false")),
        ).optJSONArray("Items").mapObjects { o ->
            val type = if (o.optString("Type") == "Movie") MediaType.MOVIE else MediaType.TV
            o.optJSONObject("ProviderIds")?.let { tmdbOf(it) }?.let { nasKey(type, it) }
        }.toSet()

    /** Konkretny odcinek serialu. */
    fun episode(seriesId: String, season: Int, number: Int): String? =
        httpGetJson(url("/Shows/$seriesId/Episodes", mapOf("UserId" to user(), "Season" to season.toString())))
            .optJSONArray("Items").mapObjects { o ->
                if (o.optInt("ParentIndexNumber") == season && o.optInt("IndexNumber") == number) o.optString("Id").ifBlank { null } else null
            }.firstOrNull()

    /** Następny odcinek serialu do obejrzenia w Emby. */
    fun nextUp(seriesId: String): String? =
        httpGetJson(url("/Shows/NextUp", mapOf("UserId" to user(), "SeriesId" to seriesId, "Limit" to "1")))
            .optJSONArray("Items").mapObjects { it.optString("Id").ifBlank { null } }.firstOrNull()

    /** Ostatnio dodane do biblioteki: filmy albo seriale. */
    fun latest(movies: Boolean): List<EmbyItem> =
        httpGetJsonArray(url("/Users/${user()}/Items/Latest", mapOf("Limit" to "16", "IncludeItemTypes" to if (movies) "Movie" else "Episode")))
            .mapObjects(::parse)

    private fun parse(o: JSONObject): EmbyItem {
        val id = o.optString("Id")
        val type = o.optString("Type")
        val isEpisode = type == "Episode"
        val title = if (isEpisode) o.optString("SeriesName").ifBlank { o.optString("Name") } else o.optString("Name")
        val subtitle = when {
            isEpisode -> Episode(o.optInt("ParentIndexNumber"), o.optInt("IndexNumber")).short
            o.optInt("ProductionYear") > 0 -> o.optInt("ProductionYear").toString()
            else -> ""
        }
        val played = o.optJSONObject("UserData")?.optDouble("PlayedPercentage")?.takeIf { !it.isNaN() && it > 0 }
        // Dla odcinków kadr z odcinka, dla filmów i seriali – tło (16:9), a w ostateczności plakat.
        val hasBackdrop = (o.optJSONArray("BackdropImageTags")?.length() ?: 0) > 0
        val image = when {
            isEpisode -> url("/Items/$id/Images/Primary", mapOf("maxWidth" to "640"))
            hasBackdrop -> url("/Items/$id/Images/Backdrop", mapOf("maxWidth" to "780"))
            else -> url("/Items/$id/Images/Primary", mapOf("maxHeight" to "480"))
        }
        val run = o.optLong("RunTimeTicks")
        val pos = o.optJSONObject("UserData")?.optLong("PlaybackPositionTicks") ?: 0L
        val left = if (run > 0 && pos > 0) ((run - pos) / 600_000_000L).toInt().coerceAtLeast(1) else null
        return EmbyItem(
            id, title, subtitle, image, played?.let { (it / 100.0).toFloat() }, isMovie = type == "Movie",
            seriesId = if (isEpisode) o.optString("SeriesId").ifBlank { null } else null,
            season = if (isEpisode) o.optInt("ParentIndexNumber") else null,
            episode = if (isEpisode) o.optInt("IndexNumber") else null,
            episodeName = if (isEpisode) o.optString("Name").ifBlank { null } else null,
            minutesLeft = left,
            tmdbId = if (isEpisode) null else o.optJSONObject("ProviderIds")?.let { tmdbOf(it) },
        )
    }
}
