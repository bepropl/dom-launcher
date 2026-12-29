package pl.dom.launcher.media

import org.json.JSONArray
import org.json.JSONObject
import pl.dom.launcher.util.SafeFile
import java.io.File

/**
 * Ostatnio pokazane listy zapisane na telewizorze, żeby po starcie były od razu, a nie po odświeżeniu.
 * [owner] mówi, czyje to dane (profil Emby, tryb gościa) – cudzych nie wczytujemy.
 * Klucz API z adresów obrazków Emby nie trafia do pliku.
 */
class FeedsCache(dir: File) {
    data class Saved(val feeds: Feeds, val recentNas: List<MediaItem>, val savedAt: Long, val rankedFor: String? = null)

    private val file = File(dir, "feeds.json")

    fun save(owner: String, feeds: Feeds, recentNas: List<MediaItem>, embyKey: String?, rankedFor: String? = null) {
        fun items(list: List<MediaItem>) = JSONArray(list.map(::item))
        fun emby(list: List<EmbyItem>) = JSONArray(list.map { embyItem(it, embyKey) })
        fun because(b: Because?): Any = b?.let { JSONObject().put("seed", it.seed).put("items", items(it.items)) } ?: JSONObject.NULL
        val o = JSONObject().put("version", 1).put("owner", owner).put("at", System.currentTimeMillis()).putOpt("rankedFor", rankedFor)
            .put("movies", items(feeds.movies)).put("shows", items(feeds.shows))
            .put("embyResume", emby(feeds.embyResume)).put("embyMovies", emby(feeds.embyMovies)).put("embyShows", emby(feeds.embyShows))
            .put("becauseMovies", because(feeds.becauseMovies)).put("becauseShows", because(feeds.becauseShows))
            .put("recentNas", items(recentNas)).put("inEmby", JSONArray(feeds.inEmby.toList()))
        SafeFile.write(file, o.toString())
    }

    fun load(owner: String, embyKey: String?): Saved? = runCatching {
        val o = JSONObject(file.readText())
        if (o.optString("owner") != owner) return null
        fun items(name: String, from: JSONObject = o) = from.optJSONArray(name).mapObjects(::itemFrom)
        fun emby(name: String) = o.optJSONArray(name).mapObjects { embyFrom(it, embyKey) }
        fun because(name: String) = o.optJSONObject(name)?.let { Because(it.optString("seed"), items("items", it)) }
        Saved(
            Feeds(
                movies = items("movies"), shows = items("shows"),
                embyResume = emby("embyResume"), embyMovies = emby("embyMovies"), embyShows = emby("embyShows"),
                becauseMovies = because("becauseMovies"), becauseShows = because("becauseShows"),
                inEmby = o.optJSONArray("inEmby")?.let { a -> (0 until a.length()).map { a.getString(it) }.toSet() }.orEmpty(),
            ),
            recentNas = items("recentNas"),
            savedAt = o.optLong("at"),
            // Pusty napis też coś znaczy: żadnego serwisu nie było.
            rankedFor = if (o.has("rankedFor")) o.getString("rankedFor") else null,
        )
    }.getOrNull()

    fun clear() {
        file.delete()
    }

    private fun item(m: MediaItem) = JSONObject()
        .put("id", m.tmdbId).put("type", m.type.name).put("title", m.title)
        .putOpt("poster", m.posterPath).putOpt("backdrop", m.backdropPath).putOpt("year", m.year)
        .put("overview", m.overview).putOpt("rating", m.rating).putOpt("provider", m.provider).putOpt("date", m.releaseDate)

    private fun itemFrom(o: JSONObject) = MediaItem(
        tmdbId = o.getInt("id"), type = MediaType.valueOf(o.getString("type")), title = o.optString("title"),
        posterPath = o.optStringOrNull("poster"), backdropPath = o.optStringOrNull("backdrop"), year = o.optStringOrNull("year"),
        overview = o.optString("overview"), rating = o.optDouble("rating").takeIf { !it.isNaN() },
        provider = o.optStringOrNull("provider"), releaseDate = o.optStringOrNull("date"),
    )

    private fun embyItem(e: EmbyItem, key: String?) = JSONObject()
        .put("id", e.id).put("title", e.title).put("subtitle", e.subtitle)
        .putOpt("image", e.imageUrl?.let { url -> if (key.isNullOrBlank()) null else url.replace(key.urlEncode(), KEY_MARK) })
        .putOpt("progress", e.progress?.toDouble()).put("movie", e.isMovie).putOpt("seriesId", e.seriesId)
        .putOpt("season", e.season).putOpt("episode", e.episode).putOpt("episodeName", e.episodeName)
        .putOpt("left", e.minutesLeft).putOpt("tmdbId", e.tmdbId)

    private fun embyFrom(o: JSONObject, key: String?): EmbyItem {
        fun int(name: String) = if (o.has(name)) o.getInt(name) else null
        return EmbyItem(
            id = o.getString("id"), title = o.optString("title"), subtitle = o.optString("subtitle"),
            imageUrl = o.optStringOrNull("image")?.replace(KEY_MARK, key.orEmpty().urlEncode()),
            progress = o.optDouble("progress").takeIf { !it.isNaN() }?.toFloat(), isMovie = o.optBoolean("movie"),
            seriesId = o.optStringOrNull("seriesId"), season = int("season"), episode = int("episode"),
            episodeName = o.optStringOrNull("episodeName"), minutesLeft = int("left"), tmdbId = int("tmdbId"),
        )
    }

    private companion object {
        const val KEY_MARK = "__EMBY_KEY__"
    }
}
