package pl.dom.launcher.media

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import pl.dom.launcher.data.SecretStore
import pl.dom.launcher.data.SettingsRepository
import pl.dom.launcher.data.StreamingProvider

/** Dane do zakładek Filmy i Seriale oraz rzędów z Emby. */
data class Feeds(
    val movies: List<MediaItem> = emptyList(),
    val shows: List<MediaItem> = emptyList(),
    val embyResume: List<EmbyItem> = emptyList(),
    val embyMovies: List<EmbyItem> = emptyList(),
    val embyShows: List<EmbyItem> = emptyList(),
    /** „Bo oglądaliście…” w Filmach i Serialach. */
    val becauseMovies: Because? = null,
    val becauseShows: Because? = null,
    /** Komunikaty o brakach w konfiguracji albo błędach połączenia. */
    val problems: List<String> = emptyList(),
    val loading: Boolean = false,
)

/**
 * Łączy lokalną listę (seriale, „do obejrzenia”), TMDB i Emby.
 * Seriale i filmy nie wymagają żadnego konta – tylko klucza TMDB.
 */
class MediaRepository(
    context: Context,
    private val settings: SettingsRepository,
    private val secrets: SecretStore,
) {
    val library = LibraryStore(context.filesDir)
    private val tmdb = Tmdb { secrets.get(SecretStore.TMDB_KEY) }

    /** Logo serwisów z TMDB (nazwa → ścieżka); zapisane w pliku, żeby były od razu po starcie. */
    private val logosFile = java.io.File(context.filesDir, "provider_logos.json")
    private val _logos = MutableStateFlow(
        runCatching { org.json.JSONObject(logosFile.readText()).let { o -> o.keys().asSequence().associateWith { o.getString(it) } } }
            .getOrDefault(emptyMap()),
    )
    val providerLogos: StateFlow<Map<String, String>> = _logos.asStateFlow()

    /**
     * Adres logo serwisu po nazwie: dokładnie, po uproszczonej nazwie („Disney Plus” = „Disney+”)
     * albo gdy jedna nazwa zawiera drugą („Prime Video” → „Amazon Prime Video”), wtedy najkrótsza.
     */
    fun logoFor(provider: String?): String? {
        if (provider.isNullOrBlank()) return null
        val logos = _logos.value
        fun norm(t: String) = t.lowercase().replace("plus", "+").filter { it.isLetterOrDigit() || it == '+' }
        val n = norm(provider)
        val path = logos[provider]
            ?: logos.entries.firstOrNull { norm(it.key) == n }?.value
            ?: if (n.length >= 3) logos.entries.filter { norm(it.key).contains(n) || n.contains(norm(it.key).takeIf { k -> k.length >= 3 } ?: "\u0000") }
                .minByOrNull { it.key.length }?.value else null
        return TmdbImages.logo(path)
    }

    // ---------- W którym z Waszych serwisów jest tytuł (do logo na plakatach z Seerr i wyszukiwania) ----------

    private val providerFile = java.io.File(context.filesDir, "provider_cache.json")
    /** klucz [nasKey] → (nazwa serwisu albo "" = nie u Was, kiedy sprawdzone). */
    private val providerCache: MutableMap<String, Pair<String, Long>> = java.util.concurrent.ConcurrentHashMap<String, Pair<String, Long>>().apply {
        runCatching {
            val o = org.json.JSONObject(providerFile.readText())
            o.keys().forEach { k -> o.optJSONArray(k)?.let { put(k, it.optString(0) to it.optLong(1)) } }
        }
    }

    private fun saveProviderCache() = runCatching {
        val o = org.json.JSONObject()
        providerCache.forEach { (k, v) -> o.put(k, org.json.JSONArray().put(v.first).put(v.second)) }
        providerFile.writeText(o.toString())
    }

    /** Dopisuje serwis (jeśli to któryś z Waszych) do tytułów, które go nie mają; wynik pamięta 3 dni. */
    private suspend fun withProviders(items: List<MediaItem>, mine: List<StreamingProvider>, limit: Int = 80): List<MediaItem> {
        if (mine.isEmpty()) return items
        val now = System.currentTimeMillis()
        val ttl = 3 * 24 * 3600_000L
        val todo = items.filter { it.provider == null }.take(limit)
            .filter { providerCache[nasKey(it.type, it.tmdbId)]?.let { c -> now - c.second > ttl } ?: true }
        if (todo.isNotEmpty()) {
            todo.chunked(8).forEach { batch ->
                coroutineScope {
                    batch.map { item ->
                        async {
                            runCatching { tmdb.availability(item.type, item.tmdbId, mine) }.getOrNull()?.let { av ->
                                providerCache[nasKey(item.type, item.tmdbId)] = (if (av.mine) av.provider.orEmpty() else "") to now
                            }
                        }
                    }.awaitAll()
                }
            }
            saveProviderCache()
        }
        return items.map { item ->
            if (item.provider != null) item
            else providerCache[nasKey(item.type, item.tmdbId)]?.first?.takeIf { it.isNotBlank() }?.let { item.copy(provider = it) } ?: item
        }
    }

    private suspend fun refreshLogos() {
        val fresh = runCatching { tmdb.providerLogos() }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return
        _logos.value = fresh
        runCatching { logosFile.writeText(org.json.JSONObject(fresh).toString()) }
    }

    private val _feeds = MutableStateFlow(Feeds())
    val feeds: StateFlow<Feeds> = _feeds.asStateFlow()

    /** Wiadomość na telewizor, gdy coś z listy pojawi się w Waszym serwisie (podpina LauncherApp). */
    @Volatile var onNews: ((title: String, message: String) -> Unit)? = null
    @Volatile private var availabilityCheckedThisRun = false

    private val refreshLock = Mutex()
    @Volatile private var lastRefreshAt = 0L
    @Volatile private var lastTryAt = 0L
    @Volatile private var tmdbFailed = false
    @Volatile private var embyFailed = false
    @Volatile private var retryWait = 0L
    private val retry = pl.dom.launcher.util.Backoff(first = RETRY_MS, max = 30 * RETRY_MS)
    @Volatile private var lastShowsAt = 0L
    private val polish by lazy { PolishPosters(context, tmdb) }

    val hasTmdbKey: Boolean get() = secrets.has(SecretStore.TMDB_KEY)

    /**
     * Wołane przy każdym powrocie do launchera:
     *  - polecane, Emby i dostępność listy – przy starcie i potem co 24 h (pełne odświeżenie),
     *  - daty odcinków obserwowanych seriali – co 6 h,
     *  - „Kontynuuj” z Emby – za każdym razem (zmienia się po każdym oglądaniu na NAS).
     */
    suspend fun refreshIfDue() {
        val now = System.currentTimeMillis()
        when {
            now - lastRefreshAt > FULL_REFRESH_MS && now - lastTryAt > RETRY_MS -> refresh()
            now - lastShowsAt > SHOWS_REFRESH_MS -> {
                refreshShows()
                refreshEmbyResume()
            }
            else -> refreshEmbyResume()
        }
    }

    /** Po nieudanym odświeżeniu (np. brak sieci tuż po włączeniu telewizora) próbuje jeszcze raz. */
    suspend fun retryIfFailed() {
        if (System.currentTimeMillis() - lastTryAt < retryWait) return
        when {
            tmdbFailed -> refresh()
            embyFailed -> refreshEmby()
        }
    }

    /** Same listy z Emby (NAS mógł być wyłączony przy pełnym odświeżeniu) – bez pytania TMDB. */
    private suspend fun refreshEmby() = refreshLock.withLock {
        val lists = withContext(Dispatchers.IO) {
            val client = emby(settings.current().embyUrl) ?: return@withContext null
            runCatching { Triple(client.resume(), client.latest(movies = true), client.latest(movies = false)) }.getOrNull()
        }
        noteResult(tmdb = tmdbFailed, emby = lists == null)
        if (lists != null) {
            _feeds.value = _feeds.value.copy(
                embyResume = lists.first, embyMovies = lists.second, embyShows = lists.third,
                problems = _feeds.value.problems.filterNot { it.startsWith(EMBY_PROBLEM) },
            )
        }
    }

    /** Zapamiętuje, co się nie udało; przerwy między próbami rosną od minuty do pół godziny. */
    private fun noteResult(tmdb: Boolean, emby: Boolean) {
        lastTryAt = System.currentTimeMillis()
        tmdbFailed = tmdb
        embyFailed = emby
        if (!tmdb && !emby) retry.connected()
        retryWait = if (tmdb || emby) retry.take() else 0L
    }

    /** Tylko obserwowane seriale (nowe odcinki, daty premier). */
    private suspend fun refreshShows() = refreshLock.withLock {
        if (!hasTmdbKey) return@withLock
        withContext(Dispatchers.IO) {
            library.state.value.shows.forEach { show ->
                runCatching { tmdb.tvDetails(show.tmdbId) }.onSuccess { d -> updateShowDetails(d) }
            }
            library.state.value.shows.filter { it.started && it.hasNewEpisode }.forEach { runCatching { updateNextInfo(it.tmdbId) } }
        }
        lastShowsAt = System.currentTimeMillis()
    }

    /** Tylko „Kontynuuj” z Emby – jedno szybkie zapytanie w sieci domowej. */
    private suspend fun refreshEmbyResume() {
        if (refreshLock.isLocked) return
        val resume = withContext(Dispatchers.IO) {
            emby(settings.current().embyUrl)?.let { runCatching { it.resume() }.getOrNull() }
        } ?: return
        _feeds.value = _feeds.value.copy(embyResume = resume)
    }

    suspend fun refresh() = refreshLock.withLock {
        _feeds.value = _feeds.value.copy(loading = true)
        val problems = mutableListOf<String>()
        val previous = _feeds.value
        var tmdbDown = false
        var embyDown = false
        val result = withContext(Dispatchers.IO) {
            val s = settings.current()
            var movies = emptyList<MediaItem>()
            var shows = emptyList<MediaItem>()
            var becauseMovies: Because? = null
            var becauseShows: Because? = null
            if (!hasTmdbKey) {
                problems += "Wpisz klucz TMDB na stronie konfiguracji w telefonie (zębatka → kod QR)."
            } else {
                // Aktualizacja obserwowanych seriali (nowe odcinki, daty premier).
                library.state.value.shows.forEach { show ->
                    runCatching { tmdb.tvDetails(show.tmdbId) }.onSuccess { d -> updateShowDetails(d) }
                }
                // Kadr następnego odcinka i czas nadrabiania – także przy starcie (wcześniej tylko co 6 h,
                // więc po aktualizacji zostawał stary, źle policzony czas).
                library.state.value.shows.filter { it.started && it.hasNewEpisode }.forEach { runCatching { updateNextInfo(it.tmdbId) } }
                // Linki do tytułów w Netflixie / Disney+ – z wyprzedzeniem, żeby „Oglądaj” działało od razu.
                val lib = library.state.value
                (lib.shows.map { MediaType.TV to it.tmdbId to it.provider } + lib.watchlist.map { it.type to it.tmdbId to it.provider })
                    .filter { (_, p) -> p?.lowercase()?.let { "netflix" in it || "disney" in it } == true }
                    .forEach { (key, _) -> runCatching { deepLinks.ids(key.first, key.second) } }
                refreshLogos()
                // Lista „Do obejrzenia”: przy starcie launchera i potem raz na 24 h.
                runCatching { checkAvailability(s.providers) }
                runCatching { updateLibraryPosters() }
                val seerrClient = seerr(s.seerrUrl)
                if (s.providers.isEmpty() && seerrClient == null) {
                    problems += "Zaznacz swoje serwisy streamingowe na stronie konfiguracji w telefonie."
                } else {
                    // Z TMDB: popularne w Waszych serwisach (z nazwą serwisu do logo na karcie).
                    val tmdbMovies = roundRobin(s.providers.map { p -> runCatching { tmdb.discover(MediaType.MOVIE, p) }.getOrDefault(emptyList()) })
                    val tmdbShows = roundRobin(s.providers.map { p -> runCatching { tmdb.discover(MediaType.TV, p) }.getOrDefault(emptyList()) })
                    // Z Seerr: wszystko popularne (z NAS-em każdy tytuł da się obejrzeć); serwis dopisany, jeśli go znamy.
                    fun fromSeerr(type: MediaType, known: List<MediaItem>): List<MediaItem>? {
                        val client = seerrClient ?: return null
                        val providerOf = known.associate { it.tmdbId to it.provider }
                        val pages = (1..3).flatMap { page -> runCatching { client.discover(type, page, Tmdb.MIN_DATE) }.getOrDefault(emptyList()) }
                        if (pages.isEmpty()) {
                            problems += "Seerr nie odpowiada – propozycje z TMDB."
                            return null
                        }
                        val states = pages.mapNotNull { (item, st) -> st?.let { nasKey(item.type, item.tmdbId) to it } }
                        if (states.isNotEmpty()) _nas.value = _nas.value + states
                        return pages.map { (item, _) -> item.copy(provider = providerOf[item.tmdbId]) }.distinctBy { it.tmdbId }
                    }
                    // „Na topie w tym tygodniu”: trendy tygodnia z TMDB (ze wszystkich serwisów), z logo Waszego serwisu.
                    // Gdy trendy nie przyjdą – popularne z Seerr, a na końcu popularne w Waszych serwisach.
                    fun ranked(type: MediaType, known: List<MediaItem>): List<MediaItem>? {
                        val providerOf = known.associate { it.tmdbId to it.provider }
                        // Bez tytułów przed premierą (np. zapowiadane hity, których jeszcze nie da się obejrzeć).
                        val today = java.time.LocalDate.now().toString()
                        return runCatching { tmdb.trending(type) }.getOrNull()
                            ?.filter { it.releaseDate != null && it.releaseDate <= today }
                            ?.takeIf { it.isNotEmpty() }
                            ?.map { it.copy(provider = providerOf[it.tmdbId]) }
                    }
                    movies = (ranked(MediaType.MOVIE, tmdbMovies) ?: fromSeerr(MediaType.MOVIE, tmdbMovies))?.let { withProviders(it, s.providers) } ?: tmdbMovies
                    shows = (ranked(MediaType.TV, tmdbShows) ?: fromSeerr(MediaType.TV, tmdbShows))?.let { withProviders(it, s.providers) } ?: tmdbShows
                    // Polskie okładki tam, gdzie TMDB je ma.
                    movies = runCatching { polish.apply(movies) }.getOrDefault(movies)
                    shows = runCatching { polish.apply(shows) }.getOrDefault(shows)
                    if (s.providers.isNotEmpty()) becauseMovies = runCatching { because(MediaType.MOVIE, s.providers) }.getOrNull()
                        ?.let { b -> b.copy(items = runCatching { polish.apply(b.items) }.getOrDefault(b.items)) }
                    if (s.providers.isNotEmpty()) becauseShows = runCatching { because(MediaType.TV, s.providers) }.getOrNull()
                        ?.let { b -> b.copy(items = runCatching { polish.apply(b.items) }.getOrDefault(b.items)) }
                    if (movies.isEmpty() && shows.isEmpty()) problems += "TMDB nie odpowiada – sprawdź klucz i połączenie."
                    // Bez odpowiedzi zostaje to, co było – a za chwilę próbujemy znowu.
                    if (movies.isEmpty() || shows.isEmpty()) tmdbDown = true
                    if (movies.isEmpty()) { movies = previous.movies; becauseMovies = becauseMovies ?: previous.becauseMovies }
                    if (shows.isEmpty()) { shows = previous.shows; becauseShows = becauseShows ?: previous.becauseShows }
                }
            }
            var resume = emptyList<EmbyItem>()
            var embyMovies = emptyList<EmbyItem>()
            var embyShows = emptyList<EmbyItem>()
            emby(s.embyUrl)?.let { emby ->
                runCatching {
                    resume = emby.resume()
                    embyMovies = emby.latest(movies = true)
                    embyShows = emby.latest(movies = false)
                }.onFailure {
                    problems += "$EMBY_PROBLEM: ${it.message}"
                    embyDown = true
                    resume = previous.embyResume
                    embyMovies = previous.embyMovies
                    embyShows = previous.embyShows
                }
            }
            Feeds(movies, shows, resume, embyMovies, embyShows, becauseMovies, becauseShows, problems, loading = false)
        }
        noteResult(tmdb = tmdbDown, emby = embyDown)
        if (!tmdbDown) {
            lastRefreshAt = lastTryAt
            lastShowsAt = lastTryAt
        }
        result.problems.forEach { pl.dom.launcher.util.ErrorLog.add("Seriale i filmy", it) }
        _feeds.value = result
        runCatching { refreshNas() }
    }

    suspend fun search(text: String): List<MediaItem> = withContext(Dispatchers.IO) {
        // Z Seerr (od razu ze stanem NAS), a gdy nie działa – z TMDB.
        val fromSeerr = seerr(settings.current().seerrUrl)?.let { client ->
            runCatching { client.search(text) }.getOrNull()?.also { list ->
                val states = list.mapNotNull { (item, st) -> st?.let { nasKey(item.type, item.tmdbId) to it } }
                if (states.isNotEmpty()) _nas.value = _nas.value + states
            }?.map { it.first }
        }
        val found = (fromSeerr?.takeIf { it.isNotEmpty() } ?: tmdb.search(text))
            .let { list -> runCatching { withProviders(list, settings.current().providers, limit = 24) }.getOrDefault(list) }
        runCatching { polish.apply(found) }.getOrDefault(found)
    }

    /** Test połączenia z TMDB (null = działa, inaczej opis problemu). */
    suspend fun testTmdb(): String? = withContext(Dispatchers.IO) {
        if (!hasTmdbKey) return@withContext "Brak klucza TMDB"
        runCatching { tmdb.providers() }.exceptionOrNull()?.let { "TMDB: " + (it.message ?: "brak odpowiedzi") }
    }

    /** Test połączenia z Emby (null = działa). */
    suspend fun testEmby(): String? = withContext(Dispatchers.IO) {
        val client = emby(settings.current().embyUrl) ?: return@withContext "Brak adresu albo klucza Emby"
        runCatching { client.resume() }.exceptionOrNull()?.let { "Emby: " + (it.message ?: "brak odpowiedzi") }
    }

    /** Polskie okładki dla obserwowanych seriali i listy „Do obejrzenia”. */
    private suspend fun updateLibraryPosters() {
        val lib = library.state.value
        val shows = lib.shows.associate { it.tmdbId to polish.posterFor(MediaType.TV, it.tmdbId) }
        val list = lib.watchlist.associate { (it.type to it.tmdbId) to polish.posterFor(it.type, it.tmdbId) }
        library.update { current ->
            current.copy(
                shows = current.shows.map { s -> shows[s.tmdbId]?.let { s.copy(posterPath = it) } ?: s },
                watchlist = current.watchlist.map { w -> list[w.type to w.tmdbId]?.let { w.copy(posterPath = it) } ?: w },
            )
        }
    }

    /** Szczegóły do ekranu podglądu, z serwisem, w którym tytuł jest dostępny. */
    suspend fun details(type: MediaType, tmdbId: Int): MediaDetails = withContext(Dispatchers.IO) {
        val details = tmdb.details(type, tmdbId)
        val mineIds = settings.current().providers.map { it.id }.toSet()
        val ours = details.offersFlatrate.firstOrNull { it.first in mineIds }
        val provider = ours?.second ?: details.offersFlatrate.firstOrNull()?.second
        // „Dostępne też: Max · wypożyczenie: Apple TV, Google Play · kupno: …”
        val otherFlat = details.offersFlatrate.filter { it.first !in mineIds && it.second != provider }.map { it.second }.distinct()
        val parts = listOfNotNull(
            otherFlat.take(3).joinToString(", ").ifBlank { null },
            details.offersRent.distinct().take(3).joinToString(", ").ifBlank { null }?.let { "wypożyczenie: $it" },
            details.offersBuy.distinct().take(3).joinToString(", ").ifBlank { null }?.let { "kupno: $it" },
        )
        details.copy(
            item = details.item.copy(provider = provider),
            alsoAvailable = parts.joinToString(" · ").ifBlank { null },
        )
    }

    suspend fun collection(id: Int): Pair<String, List<MediaItem>> = withContext(Dispatchers.IO) {
        val (name, parts) = tmdb.collection(id)
        name to runCatching { polish.apply(parts) }.getOrDefault(parts)
    }

    /** Film obejrzany: trafia do historii i znika z listy „Do obejrzenia”. */
    suspend fun markMovieWatched(tmdbId: Int, title: String? = null, posterPath: String? = null) {
        val known = library.state.value.watchlist.firstOrNull { it.tmdbId == tmdbId && it.type == MediaType.MOVIE }
        val (t, p) = when {
            title != null -> title to posterPath
            known != null -> known.title to known.posterPath
            else -> withContext(Dispatchers.IO) { tmdb.item(MediaType.MOVIE, tmdbId).let { it.title to it.posterPath } }
        }
        val now = System.currentTimeMillis()
        library.update { lib ->
            lib.copy(
                history = listOf(WatchedItem(tmdbId, MediaType.MOVIE, t, p, now)) + lib.history.filterNot { it.tmdbId == tmdbId && it.type == MediaType.MOVIE },
                watchlist = lib.watchlist.filterNot { it.tmdbId == tmdbId && it.type == MediaType.MOVIE },
            )
        }
    }

    suspend fun unmarkMovieWatched(tmdbId: Int) = library.update { lib ->
        lib.copy(history = lib.history.filterNot { it.tmdbId == tmdbId && it.type == MediaType.MOVIE })
    }

    /** „Nie interesuje mnie” – tytuł znika z polecanych. */
    suspend fun hide(type: MediaType, tmdbId: Int, title: String) = library.update { lib ->
        if (lib.isHidden(type, tmdbId)) lib else lib.copy(hidden = lib.hidden + HiddenItem(tmdbId, type, title))
    }

    suspend fun unhide(type: MediaType, tmdbId: Int) = library.update { lib ->
        lib.copy(hidden = lib.hidden.filterNot { it.tmdbId == tmdbId && it.type == type })
    }

    /**
     * „Bo oglądaliście X”: propozycje TMDB do ostatnio obejrzanego filmu / ostatnio oglądanego serialu,
     * tylko od 2015, tylko w Waszych serwisach i bez tego, co już znacie albo ukryliście.
     */
    private fun because(type: MediaType, providers: List<StreamingProvider>): Because? {
        val lib = library.state.value
        val seed = if (type == MediaType.MOVIE) {
            lib.history.firstOrNull { it.type == MediaType.MOVIE }?.let { it.tmdbId to it.title }
        } else {
            lib.shows.filter { it.started }.maxByOrNull { it.watchedAt }?.let { it.tmdbId to it.name }
        } ?: return null
        val candidates = runCatching { tmdb.recommendations(type, seed.first) }.getOrDefault(emptyList())
            .filter { (it.releaseDate ?: "") >= Tmdb.MIN_DATE }
            .filterNot { lib.isHidden(type, it.tmdbId) || lib.isOnWatchlist(type, it.tmdbId) || lib.isWatched(type, it.tmdbId) || (type == MediaType.TV && lib.isFollowed(it.tmdbId)) }
            .take(20)
        val items = candidates.mapNotNull { item ->
            val av = runCatching { tmdb.availability(type, item.tmdbId, providers) }.getOrNull() ?: return@mapNotNull null
            if (av.mine) item.copy(provider = av.provider) else null
        }
        return if (items.isEmpty()) null else Because(seed.second, items)
    }

    suspend fun season(tmdbId: Int, season: Int): List<SeasonEpisode> = withContext(Dispatchers.IO) { tmdb.season(tmdbId, season) }

    suspend fun providers(): List<StreamingProvider> = withContext(Dispatchers.IO) { tmdb.providers() }

    /** Dodaje serial do obserwowanych. caughtUp = jesteście na bieżąco (obejrzane do ostatniego odcinka). */
    suspend fun follow(tmdbId: Int, caughtUp: Boolean = true) {
        val (details, availability) = withContext(Dispatchers.IO) {
            tmdb.tvDetails(tmdbId) to (runCatching { tmdb.availability(MediaType.TV, tmdbId, settings.current().providers) }.getOrNull() ?: Availability(null, false))
        }
        val provider = availability.provider
        val plPoster = runCatching { polish.posterFor(MediaType.TV, tmdbId) }.getOrNull()
        library.update { lib ->
            if (lib.isFollowed(tmdbId)) return@update lib
            val show = FollowedShow(
                tmdbId = tmdbId,
                name = details.name,
                posterPath = plPoster ?: details.posterPath,
                backdropPath = details.backdropPath,
                provider = provider,
                watched = if (caughtUp) details.lastAired?.copy(airDate = null) ?: Episode(0, 0) else Episode(0, 0),
                watchedAt = System.currentTimeMillis(),
                seasons = details.seasons,
                lastAired = details.lastAired,
                nextAir = details.nextAir,
                ended = details.ended,
                updatedAt = System.currentTimeMillis(),
                firstAirDate = details.firstAirDate,
                mine = availability.mine,
                checkedAt = System.currentTimeMillis(),
            )
            lib.copy(shows = lib.shows + show, watchlist = lib.watchlist.filterNot { it.type == MediaType.TV && it.tmdbId == tmdbId })
        }
    }

    suspend fun unfollow(tmdbId: Int) = library.update { lib -> lib.copy(shows = lib.shows.filterNot { it.tmdbId == tmdbId }) }

    /** „Oznacz jako obejrzany” – przesuwa serial o jeden odcinek dalej. */
    suspend fun markNextWatched(tmdbId: Int) {
        val now = System.currentTimeMillis()
        library.update { lib ->
            lib.copy(shows = lib.shows.map { s -> if (s.tmdbId == tmdbId) s.nextToWatch?.let { s.copy(watched = it, watchedAt = now) } ?: s else s })
        }
        runCatching { updateNextInfo(tmdbId) }
    }

    suspend fun setWatched(tmdbId: Int, season: Int, episode: Int) {
        val now = System.currentTimeMillis()
        library.update { lib ->
            lib.copy(shows = lib.shows.map { s ->
                if (s.tmdbId == tmdbId) s.copy(watched = Episode(season.coerceAtLeast(0), episode.coerceAtLeast(0)), watchedAt = now) else s
            })
        }
        runCatching { updateNextInfo(tmdbId) }
    }

    /**
     * Kadr i tytuł następnego odcinka oraz czas nadrobienia wszystkich wydanych odcinków
     * (z list odcinków sezonów w TMDB; brak długości odcinka = 45 min).
     */
    private suspend fun updateNextInfo(tmdbId: Int) = withContext(Dispatchers.IO) {
        val show = library.state.value.shows.firstOrNull { it.tmdbId == tmdbId } ?: return@withContext
        val next = show.nextToWatch
        val last = show.lastAired
        if (next == null || last == null || !show.hasNewEpisode) {
            library.update { lib -> lib.copy(shows = lib.shows.map { s -> if (s.tmdbId == tmdbId) s.copy(nextFor = null, catchUpMinutes = null) else s }) }
            return@withContext
        }
        // Wszystkie sezony do nadrobienia (wcześniej liczyły się tylko 4 pierwsze – stąd za mały czas).
        val seasons = (next.season..last.season).take(60)
        val episodes = seasons.chunked(6).flatMap { batch ->
            coroutineScope {
                batch.map { n -> async { runCatching { tmdb.season(tmdbId, n) }.getOrDefault(emptyList()) } }.awaitAll().flatten()
            }
        }
        val nextEp = episodes.firstOrNull { it.season == next.season && it.number == next.number }
        val pending = episodes.filter { Episode(it.season, it.number) >= next && Episode(it.season, it.number) <= last }
        // Brak długości odcinka: średnia z pozostałych odcinków serialu, a jak nic nie wiadomo – 45 min.
        val typical = pending.mapNotNull { it.runtime }.takeIf { it.isNotEmpty() }?.average()?.toInt() ?: 45
        val minutes = pending.sumOf { it.runtime ?: typical }
        library.update { lib ->
            lib.copy(shows = lib.shows.map { s ->
                if (s.tmdbId != tmdbId) s
                else s.copy(nextFor = next, nextName = nextEp?.name?.takeIf { it.isNotBlank() }, nextStill = nextEp?.stillPath, catchUpMinutes = minutes.takeIf { it > 0 })
            })
        }
    }

    suspend fun addToWatchlist(type: MediaType, tmdbId: Int) {
        if (library.state.value.isOnWatchlist(type, tmdbId)) return
        val (item, availability) = withContext(Dispatchers.IO) {
            tmdb.item(type, tmdbId) to (runCatching { tmdb.availability(type, tmdbId, settings.current().providers) }.getOrNull() ?: Availability(null, false))
        }
        val now = System.currentTimeMillis()
        val plPoster = runCatching { polish.posterFor(type, tmdbId) }.getOrNull()
        library.update { lib ->
            if (lib.isOnWatchlist(type, tmdbId)) lib
            else lib.copy(
                watchlist = lib.watchlist + WatchItem(
                    tmdbId, type, item.title, plPoster ?: item.posterPath, item.backdropPath, availability.provider, now,
                    releaseDate = item.releaseDate, mine = availability.mine, checkedAt = now,
                ),
            )
        }
    }

    suspend fun removeFromWatchlist(type: MediaType, tmdbId: Int) = library.update { lib ->
        lib.copy(watchlist = lib.watchlist.filterNot { it.type == type && it.tmdbId == tmdbId })
    }

    private suspend fun updateShowDetails(d: TvDetails) = library.update { lib ->
        lib.copy(shows = lib.shows.map { s ->
            if (s.tmdbId != d.tmdbId) s
            else s.copy(
                name = d.name, posterPath = s.posterPath ?: d.posterPath, backdropPath = d.backdropPath ?: s.backdropPath,
                seasons = d.seasons, lastAired = d.lastAired, nextAir = d.nextAir, ended = d.ended,
                updatedAt = System.currentTimeMillis(), firstAirDate = d.firstAirDate ?: s.firstAirDate,
            )
        })
    }

    /**
     * Sprawdza w TMDB, czy pozycje z listy „Do obejrzenia” są już w Waszych serwisach.
     * Gdy coś stało się gotowe do oglądania (pojawiło się w serwisie albo nadszedł dzień premiery),
     * dostaje znaczek „Nowe na …” i wysyłamy dymek na telewizor.
     */
    private suspend fun checkAvailability(providers: List<StreamingProvider>) {
        if (providers.isEmpty()) return
        val now = System.currentTimeMillis()
        val day = 24 * 3600_000L
        val due = library.state.value.toWatch().filter { !availabilityCheckedThisRun || now - checkedAtOf(it) > day }
        availabilityCheckedThisRun = true
        val today = java.time.LocalDate.now().toString()
        fun released(date: String?, at: Long): Boolean {
            if (date == null) return true
            val then = if (at > 0) java.time.Instant.ofEpochMilli(at).atZone(java.time.ZoneId.systemDefault()).toLocalDate().toString() else today
            return date <= then
        }
        for (entry in due) {
            val av = runCatching { tmdb.availability(entry.type, entry.tmdbId, providers) }.getOrNull() ?: continue
            val checkedAt = checkedAtOf(entry)
            val wasReady = entry.mine && released(entry.releaseDate, checkedAt)
            val isReady = av.mine && released(entry.releaseDate, now)
            val becameReady = isReady && !wasReady
            // Jeszcze nie do obejrzenia u Was: film – premiera w kinach / na VOD, serial – kanał premiery.
            val release = if (!isReady && entry.type == MediaType.MOVIE) runCatching { tmdb.movieRelease(entry.tmdbId) }.getOrNull() else null
            val network = if (!isReady && entry.type == MediaType.TV) runCatching { tmdb.tvNetwork(entry.tmdbId) }.getOrNull() else null
            library.update { lib ->
                if (entry.followed) {
                    lib.copy(shows = lib.shows.map { s ->
                        if (s.tmdbId != entry.tmdbId) s
                        else s.copy(provider = av.provider, mine = av.mine, checkedAt = now, newSince = if (becameReady) now else s.newSince, network = network ?: s.network)
                    })
                } else {
                    lib.copy(watchlist = lib.watchlist.map { w ->
                        if (w.tmdbId != entry.tmdbId || w.type != entry.type) w
                        else w.copy(
                            provider = av.provider, mine = av.mine, checkedAt = now, newSince = if (becameReady) now else w.newSince,
                            release = release ?: w.release, network = network ?: w.network,
                        )
                    })
                }
            }
            if (becameReady) {
                val what = if (entry.type == MediaType.MOVIE) "Film" else "Serial"
                onNews?.invoke("Nowe na ${av.provider}", "$what „${entry.title}” jest już do obejrzenia na ${av.provider}.")
            }
        }
    }

    private fun checkedAtOf(entry: ToWatch): Long {
        val lib = library.state.value
        return if (entry.followed) lib.shows.firstOrNull { it.tmdbId == entry.tmdbId }?.checkedAt ?: 0
        else lib.watchlist.firstOrNull { it.tmdbId == entry.tmdbId && it.type == entry.type }?.checkedAt ?: 0
    }

    @Volatile private var embyClient: Pair<String, Emby>? = null

    // ---------- Bezpośrednie linki ----------

    val deepLinks = DeepLinks(context.filesDir) { tmdb }

    /** Numery tytułu w Netflixie / Disney+ (Wikidata). */
    suspend fun deepIds(type: MediaType, tmdbId: Int): DeepLinks.Ids = withContext(Dispatchers.IO) {
        runCatching { deepLinks.ids(type, tmdbId) }.getOrDefault(DeepLinks.Ids())
    }

    /** Emby: id serwera i pozycji do otwarcia – film, a dla serialu następny odcinek (albo sam serial). */
    suspend fun embyTarget(type: MediaType, tmdbId: Int): Pair<String?, String>? = withContext(Dispatchers.IO) {
        val client = emby(settings.current().embyUrl) ?: return@withContext null
        runCatching {
            val found = client.findByTmdb(type == MediaType.MOVIE, tmdbId) ?: return@runCatching null
            val item = if (type == MediaType.TV) client.nextUp(found) ?: found else found
            client.serverId() to item
        }.getOrNull()
    }

    /** Emby: id serwera (dla pozycji z „Kontynuuj”). */
    suspend fun embyServerId(): String? = withContext(Dispatchers.IO) { emby(settings.current().embyUrl)?.let { runCatching { it.serverId() }.getOrNull() } }
    @Volatile private var seerrClient: Pair<String, Seerr>? = null

    private fun seerr(url: String): Seerr? {
        val key = secrets.get(SecretStore.SEERR_KEY)
        if (url.isBlank() || key.isNullOrBlank()) return null
        val id = "$url|$key"
        seerrClient?.let { (cachedId, client) -> if (cachedId == id) return client }
        return Seerr(url, key).also { seerrClient = id to it }
    }

    // ---------- Seerr / NAS ----------

    private val _nas = MutableStateFlow<Map<String, NasState>>(emptyMap())
    /** Stan tytułów na NAS-ie (klucz [nasKey]): zamówione, pobierane, dostępne. */
    val nas: StateFlow<Map<String, NasState>> = _nas.asStateFlow()

    private val _recentNas = MutableStateFlow<List<MediaItem>>(emptyList())
    /** Nieobejrzane z NAS-a, od najnowszego – rząd „Gotowe do oglądania”. */
    val recentNas: StateFlow<List<MediaItem>> = _recentNas.asStateFlow()
    private val recentCache = HashMap<String, MediaItem>()

    val hasSeerr: Boolean get() = !secrets.get(SecretStore.SEERR_KEY).isNullOrBlank()

    /** Odświeża stany z Seerr (co kilka minut, częściej gdy coś się pobiera). */
    suspend fun refreshNas() = withContext(Dispatchers.IO) {
        val client = seerr(settings.current().seerrUrl) ?: run { _nas.value = emptyMap(); _recentNas.value = emptyList(); return@withContext }
        val states = runCatching { client.states() }
            .onFailure { pl.dom.launcher.util.ErrorLog.add("Seerr", "Nie mogę pobrać stanu NAS: ${it.message}") }
            .getOrNull() ?: return@withContext
        _nas.value = states
        // Wszystko z NAS-a, czego jeszcze nie oglądaliście: filmy spoza historii, seriale niezaczęte.
        val lib = library.state.value
        val watched = lib.history.map { nasKey(it.type, it.tmdbId) }.toSet() +
            lib.shows.filter { it.started }.map { nasKey(MediaType.TV, it.tmdbId) } +
            lib.hidden.map { nasKey(it.type, it.tmdbId) }
        val fresh = states.entries
            .filter { it.value.status == 5 && it.key !in watched }
            .sortedByDescending { it.value.addedAt }
            .take(20)
        _recentNas.value = fresh.mapNotNull { (key, _) ->
            recentCache[key] ?: runCatching {
                val (t, id) = key.split(':')
                val item = tmdb.basic(MediaType.valueOf(t), id.toInt())
                runCatching { polish.apply(listOf(item)).first() }.getOrDefault(item)
            }.getOrNull()?.also { recentCache[key] = it }
        }
    }

    /** Stan jednego tytułu i jego sezonów (do podglądu). */
    suspend fun nasDetails(type: MediaType, tmdbId: Int): Pair<NasState?, Map<Int, Int>>? = withContext(Dispatchers.IO) {
        val client = seerr(settings.current().seerrUrl) ?: return@withContext null
        runCatching { client.details(type, tmdbId) }.getOrNull()
    }

    /** Zamówienie na NAS (Seerr akceptuje samo); tytuł trafia też do „Do obejrzenia”. Null = OK, inaczej opis błędu. */
    suspend fun requestNas(type: MediaType, tmdbId: Int, seasons: List<Int>? = null): String? {
        val client = seerr(settings.current().seerrUrl) ?: return "Seerr nie jest skonfigurowany – wpisz adres i klucz na stronie w telefonie."
        val error = withContext(Dispatchers.IO) { runCatching { client.request(type, tmdbId, seasons) }.exceptionOrNull() }
        if (error != null) {
            pl.dom.launcher.util.ErrorLog.add("Seerr", "Zamówienie nie przeszło: ${error.message}")
            return "Nie udało się zamówić: ${error.message}"
        }
        val lib = library.state.value
        if (!lib.isOnWatchlist(type, tmdbId) && !(type == MediaType.TV && lib.isFollowed(tmdbId))) {
            runCatching { addToWatchlist(type, tmdbId) }
        }
        _nas.value = _nas.value + (nasKey(type, tmdbId) to NasState(2))
        runCatching { refreshNas() }
        return null
    }

    /** Anuluje zamówienie na NAS. Null = OK, inaczej opis błędu. */
    suspend fun cancelNas(type: MediaType, tmdbId: Int): String? {
        val client = seerr(settings.current().seerrUrl) ?: return "Seerr nie jest skonfigurowany."
        val wasDownloading = _nas.value[nasKey(type, tmdbId)]?.downloading == true
        val error = withContext(Dispatchers.IO) {
            runCatching {
                // Emby widzi pliki na NAS-ie niezależnie od Seerr.
                val onNas = emby(settings.current().embyUrl)?.findByTmdb(type == MediaType.MOVIE, tmdbId) != null
                if (onNas) throw HttpException(0, "tytuł jest już w Emby – nic nie skasowałem.")
                client.cancel(type, tmdbId, wasDownloading)
            }.exceptionOrNull()
        }
        if (error != null) {
            pl.dom.launcher.util.ErrorLog.add("Seerr", "Anulowanie nie przeszło: ${error.message}")
            return "Nie udało się anulować: ${error.message}"
        }
        _nas.value = _nas.value - nasKey(type, tmdbId)
        runCatching { refreshNas() }
        return null
    }

    suspend fun testSeerr(): String? = withContext(Dispatchers.IO) {
        val client = seerr(settings.current().seerrUrl) ?: return@withContext "Wpisz adres i klucz API"
        runCatching { client.version() }.fold({ null }, { "Brak połączenia: ${it.message}" })
    }

    /** Profil Emby, z którego Dom bierze dane (w trybie gościa – profil gościa). */
    @Volatile var embyProfile: String? = null
        set(value) {
            if (field != value) {
                field = value
                embyClient = null
                // Inny profil = inne dane; starych nie pokazujemy nawet na chwilę.
                _feeds.value = _feeds.value.copy(embyResume = emptyList(), embyMovies = emptyList(), embyShows = emptyList())
            }
        }

    private fun emby(url: String): Emby? {
        val key = secrets.get(SecretStore.EMBY_KEY)
        if (url.isBlank() || key.isNullOrBlank()) return null
        val id = "$url|$key|${embyProfile.orEmpty()}"
        embyClient?.let { (cachedId, client) -> if (cachedId == id) return client }
        return Emby(url, key, embyProfile).also { embyClient = id to it }
    }

    /** Profile w Emby (strona w telefonie). */
    suspend fun embyProfiles(): List<String> = withContext(Dispatchers.IO) {
        emby(settings.current().embyUrl)?.let { runCatching { it.userNames() }.getOrNull() }.orEmpty()
    }

    /** Przeplata listy z kilku serwisów, żeby żaden nie zdominował rzędu. */
    private fun roundRobin(lists: List<List<MediaItem>>): List<MediaItem> {
        val out = LinkedHashMap<Int, MediaItem>()
        val max = lists.maxOfOrNull { it.size } ?: 0
        for (i in 0 until max) for (list in lists) list.getOrNull(i)?.let { out.putIfAbsent(it.tmdbId, it) }
        return out.values.take(48)
    }

    companion object {
        const val FULL_REFRESH_MS = 24 * 3600_000L
        const val SHOWS_REFRESH_MS = 6 * 3600_000L
        const val RETRY_MS = 60_000L
        private const val EMBY_PROBLEM = "Nie mogę połączyć się z Emby"
    }
}
