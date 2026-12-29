package pl.dom.launcher.media

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Stan tytułu w Seerr (czyli na NAS-ie). */
data class NasState(
    /** Seerr: 2 – czeka, 3 – w trakcie, 4 – częściowo dostępny, 5 – dostępny. */
    val status: Int,
    /** Postęp pobierania 0..1, jeśli Radarr/Sonarr właśnie pobiera. */
    val progress: Float? = null,
    /** Kiedy pojawił się na NAS-ie (ms), do rzędu „Gotowe do oglądania”. */
    val addedAt: Long = 0,
) {
    val available: Boolean get() = status == 5 || status == 4
    val requested: Boolean get() = status == 2 || status == 3
    val downloading: Boolean get() = progress != null && progress < 1f

    /** Krótko na kartę. */
    val label: String? get() = when {
        downloading -> "Pobieranie ${((progress ?: 0f) * 100).toInt()}%"
        status == 5 -> "Na NAS"
        status == 4 -> "Częściowo na NAS"
        status == 3 -> "Szukam na NAS…"
        status == 2 -> "Zamówione"
        else -> null
    }
}

fun nasKey(type: MediaType, tmdbId: Int) = "${type.name}:$tmdbId"

/**
 * Klient Seerr (zamówienia filmów i seriali na NAS – Radarr/Sonarr).
 * Klucz API z Seerr → Ustawienia → Ogólne. Metody blokują – wywoływać na Dispatchers.IO.
 */
class Seerr(baseUrl: String, private val apiKey: String) {

    private val base = baseUrl.trim().trimEnd('/').removeSuffix("/api/v1")

    private fun url(path: String, params: Map<String, String> = emptyMap()): String {
        val query = params.entries.joinToString("&") { "${it.key}=${it.value.urlEncode()}" }
        return "$base/api/v1$path" + if (query.isNotEmpty()) "?$query" else ""
    }

    private fun get(path: String, params: Map<String, String> = emptyMap()) =
        httpGetJson(url(path, params), mapOf("X-Api-Key" to apiKey))

    fun version(): String = get("/status").optString("version")

    /** Popularne filmy / seriale (wszystkie, nie tylko z Waszych serwisów). */
    fun discover(type: MediaType, page: Int, since: String): List<Pair<MediaItem, NasState?>> {
        val params = mutableMapOf("page" to page.toString(), "language" to "pl", "sortBy" to "popularity.desc")
        if (type == MediaType.MOVIE) params["primaryReleaseDateGte"] = since else params["firstAirDateGte"] = since
        return get(if (type == MediaType.MOVIE) "/discover/movies" else "/discover/tv", params)
            .optJSONArray("results").mapObjects { parseResult(it, type) }
    }

    fun search(text: String): List<Pair<MediaItem, NasState?>> =
        get("/search", mapOf("query" to text, "page" to "1", "language" to "pl"))
            .optJSONArray("results").mapObjects { r ->
                when (r.optString("mediaType")) {
                    "movie" -> parseResult(r, MediaType.MOVIE)
                    "tv" -> parseResult(r, MediaType.TV)
                    else -> null
                }
            }

    /** Wszystko, co Seerr zna: zamówione, pobierane i dostępne (klucz [nasKey]). */
    fun states(): Map<String, NasState> {
        val out = HashMap<String, NasState>()
        var skip = 0
        while (skip < 2000) {
            val page = get("/media", mapOf("take" to "100", "skip" to skip.toString(), "filter" to "all", "sort" to "mediaAdded"))
            val results = page.optJSONArray("results")
            results.mapObjects { m ->
                val type = if (m.optString("mediaType") == "tv") MediaType.TV else MediaType.MOVIE
                val id = m.optInt("tmdbId")
                parseMedia(m)?.let { if (id > 0) out[nasKey(type, id)] = it }
            }
            val total = page.optJSONObject("pageInfo")?.optInt("results") ?: 0
            skip += 100
            if ((results?.length() ?: 0) < 100 || skip >= total) break
        }
        return out
    }

    /** Stan jednego tytułu i stan jego sezonów (numer → status). */
    fun details(type: MediaType, tmdbId: Int): Pair<NasState?, Map<Int, Int>> {
        val o = get(if (type == MediaType.MOVIE) "/movie/$tmdbId" else "/tv/$tmdbId", mapOf("language" to "pl"))
        val info = o.optJSONObject("mediaInfo")
        val seasons = info?.optJSONArray("seasons").mapObjects { s -> s.optInt("seasonNumber") to s.optInt("status") }.toMap()
        return (info?.let(::parseMedia)) to seasons
    }

    /**
     * Każe Seerr od razu sprawdzić w Radarze/Sonarze, co już się pobrało (sam robi to co kilka minut),
     * i czeka na wynik. False = nie udało się sprawdzić.
     */
    private fun rescan(type: MediaType): Boolean {
        val job = if (type == MediaType.MOVIE) "radarr-scan" else "sonarr-scan"
        if (runCatching { send("POST", "/settings/jobs/$job/run") }.isFailure) return false
        repeat(SCAN_TRIES) {
            Thread.sleep(SCAN_STEP_MS)
            val jobs = runCatching { httpGetJsonArray(url("/settings/jobs"), mapOf("X-Api-Key" to apiKey)) }.getOrNull() ?: return false
            val state = jobs.mapObjects { it }.firstOrNull { it.optString("id") == job } ?: return false
            if (!state.optBoolean("running")) return true
        }
        return false
    }

    /**
     * Anuluje zamówienie: usuwa zamówienia w Seerr, tytuł z Radarra/Sonarra (żeby przestał go szukać)
     * i stan tytułu w Seerr. Usunięcie z Radarra/Sonarra kasuje też pliki, więc najpierw sprawdzamy,
     * czy nic się jeszcze nie pobrało; bez pewności niczego nie ruszamy.
     */
    fun cancel(type: MediaType, tmdbId: Int, wasDownloading: Boolean = false) {
        if (!rescan(type)) throw HttpException(0, "nie mogę sprawdzić, czy coś już się nie pobrało. Spróbuj za chwilę.")
        val o = get(if (type == MediaType.MOVIE) "/movie/$tmdbId" else "/tv/$tmdbId", mapOf("language" to "pl"))
        val info = o.optJSONObject("mediaInfo") ?: return
        when (info.optInt("status")) {
            5 -> throw HttpException(0, "tytuł jest już pobrany na NAS – nic nie skasowałem.")
            4 -> throw HttpException(0, "część odcinków jest już na NAS-ie – nic nie skasowałem.")
        }
        // Przed chwilą się pobierało, a teraz pobierania nie ma: najpewniej właśnie się skończyło.
        val downloading = (info.optJSONArray("downloadStatus")?.length() ?: 0) > 0
        if (wasDownloading && !downloading) {
            throw HttpException(0, "pobieranie właśnie się zakończyło – nic nie skasowałem.")
        }
        val mediaId = info.optInt("id")
        val requests = info.optJSONArray("requests").mapObjects { r -> r.optInt("id").takeIf { it > 0 } }
        var removed = 0
        requests.forEach { id -> if (runCatching { send("DELETE", "/request/$id") }.isSuccess) removed++ }
        if (mediaId > 0) {
            runCatching { send("DELETE", "/media/$mediaId/file") }
            runCatching { send("DELETE", "/media/$mediaId") }
        }
        if (requests.isNotEmpty() && removed == 0) throw HttpException(0, "Seerr nie pozwolił usunąć zamówienia")
    }

    private fun send(method: String, path: String) {
        val conn = (URL(url(path)).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 10_000
            readTimeout = 20_000
            setRequestProperty("Accept", "application/json")
            setRequestProperty("X-Api-Key", apiKey)
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw HttpException(code, "HTTP $code")
        } finally {
            conn.disconnect()
        }
    }

    private companion object {
        const val SCAN_TRIES = 120
        const val SCAN_STEP_MS = 1_000L
    }

    /** Zamówienie: film albo serial (seasons = null → wszystkie sezony). */
    fun request(type: MediaType, tmdbId: Int, seasons: List<Int>? = null) {
        val body = JSONObject().put("mediaType", if (type == MediaType.MOVIE) "movie" else "tv").put("mediaId", tmdbId)
        if (type == MediaType.TV) body.put("seasons", seasons?.let { JSONArray(it) } ?: "all")
        val conn = (URL(url("/request")).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 10_000
            readTimeout = 20_000
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Accept", "application/json")
            setRequestProperty("X-Api-Key", apiKey)
        }
        try {
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = conn.responseCode
            if (code !in 200..299) {
                val msg = runCatching { JSONObject(conn.errorStream.bufferedReader().readText()).optString("message") }.getOrNull()
                throw HttpException(code, msg?.takeIf { it.isNotBlank() } ?: "HTTP $code")
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun parseResult(r: JSONObject, type: MediaType): Pair<MediaItem, NasState?> {
        val date = (if (type == MediaType.MOVIE) r.optStringOrNull("releaseDate") else r.optStringOrNull("firstAirDate"))
        val item = MediaItem(
            tmdbId = r.optInt("id"),
            type = type,
            title = (if (type == MediaType.MOVIE) r.optString("title") else r.optString("name")),
            posterPath = r.optStringOrNull("posterPath"),
            backdropPath = r.optStringOrNull("backdropPath"),
            year = date?.take(4),
            overview = r.optString("overview"),
            rating = r.optDouble("voteAverage", 0.0).takeIf { it > 0 },
            releaseDate = date,
        )
        return item to r.optJSONObject("mediaInfo")?.let(::parseMedia)
    }

    private fun parseMedia(m: JSONObject): NasState? {
        val status = m.optInt("status")
        if (status !in 2..5) return null
        val downloads = m.optJSONArray("downloadStatus").mapObjects { d ->
            val size = d.optDouble("size", 0.0)
            val left = d.optDouble("sizeLeft", 0.0)
            if (size > 0) size to left else null
        }
        val progress = if (downloads.isEmpty()) null else {
            val size = downloads.sumOf { it.first }
            (1f - (downloads.sumOf { it.second } / size).toFloat()).coerceIn(0f, 1f)
        }
        val added = m.optStringOrNull("mediaAddedAt")?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() } ?: 0L
        return NasState(status, progress, added)
    }
}
