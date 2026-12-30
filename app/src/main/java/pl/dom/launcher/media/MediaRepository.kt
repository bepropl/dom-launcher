package pl.dom.launcher.media

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.update
import pl.dom.launcher.data.LauncherSettings
import pl.dom.launcher.util.attempt
import pl.dom.launcher.util.parallel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import pl.dom.launcher.data.AppsRepository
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
    /** Co jest w bibliotece Emby (klucze [nasKey]) – działa też na telewizorze bez Seerr. */
    val inEmby: Set<String> = emptySet(),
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
    private val apps: AppsRepository,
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

    private var providerCacheFor = ""
    private val providerFile = java.io.File(context.filesDir, "provider_cache.json")
    /** klucz [nasKey] → (nazwa serwisu albo "" = nie u Was, kiedy sprawdzone). */
    private val providerCache: MutableMap<String, Pair<String, Long>> = java.util.concurrent.ConcurrentHashMap<String, Pair<String, Long>>().apply {
        runCatching {
            val o = org.json.JSONObject(providerFile.readText())
            providerCacheFor = o.optString(FOR)
            o.keys().forEach { k -> o.optJSONArray(k)?.let { put(k, it.optString(0) to it.optLong(1)) } }
        }
    }

    /** Odpowiedź „jest u Was” zależy od wybranych serwisów – po ich zmianie sprawdzamy od nowa. */
    @Synchronized
    private fun useProvidersOf(mine: List<StreamingProvider>) {
        val sign = signOf(mine)
        if (sign == providerCacheFor) return
        providerCache.clear()
        providerCacheFor = sign
    }

    private fun signOf(list: List<StreamingProvider>) = list.map { it.id }.sorted().joinToString(",")

    @Volatile private var allProviders: List<StreamingProvider> = emptyList()
    /** Z jakich serwisów powstał obecny ranking (tryb gościa: zmienia się po zainstalowaniu aplikacji). */
    @Volatile private var rankedFor: String? = null

    /**
     * Serwisy do oglądania na tym telewizorze. Zwykle te zaznaczone w telefonie; w trybie gościa i w podróży tylko te,
     * których aplikacja jest tu zainstalowana (a gdy nic nie zaznaczono – wszystkie zainstalowane).
     */
    private suspend fun services(s: LauncherSettings): List<StreamingProvider> {
        if (!s.limited) return s.providers
        kotlinx.coroutines.withTimeoutOrNull(10_000) { apps.apps.first { it.isNotEmpty() } }
        val list = s.providers.ifEmpty {
            allProviders.ifEmpty { withContext(Dispatchers.IO) { tmdb.providers() }.also { allProviders = it } }
        }
        return list.filter { apps.findByName(it.name) != null }
    }

    private suspend fun servicesHere(): List<StreamingProvider> = settings.current().let { s -> attempt { services(s) } ?: s.providers }

    @Synchronized
    private fun saveProviderCache() = runCatching {
        val o = org.json.JSONObject().put(FOR, providerCacheFor)
        providerCache.forEach { (k, v) -> o.put(k, org.json.JSONArray().put(v.first).put(v.second)) }
        providerFile.writeText(o.toString())
    }

    /** Dopisuje serwis (jeśli to któryś z Waszych) do tytułów, które go nie mają; wynik pamięta 3 dni. */
    private suspend fun withProviders(items: List<MediaItem>, mine: List<StreamingProvider>, limit: Int = 80, days: Int = 3): List<MediaItem> {
        if (mine.isEmpty()) return items
        useProvidersOf(mine)
        val now = System.currentTimeMillis()
        val ttl = days * 24 * 3600_000L
        val todo = items.filter { it.provider == null }.take(limit)
            .filter { providerCache[nasKey(it.type, it.tmdbId)]?.let { c -> now - c.second > ttl } ?: true }
        if (todo.isNotEmpty()) {
            todo.parallel { item ->
                val av = tmdb.availability(item.type, item.tmdbId, mine)
                providerCache[nasKey(item.type, item.tmdbId)] = (if (av.mine) av.provider.orEmpty() else "") to now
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
    private val refreshes = pl.dom.launcher.util.Coalesce(refreshLock)
    private val cache = FeedsCache(context.filesDir)
    private val restoreLock = Mutex()
    private var restored = false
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
     * W podróży rzadziej (co 3 dni i co 24 h), żeby oszczędzać dane.
     */
    suspend fun refreshIfDue() {
        restore()
        val now = System.currentTimeMillis()
        val s = settings.current()
        val fullEvery = if (s.travel) TRAVEL_REFRESH_MS else FULL_REFRESH_MS
        val showsEvery = if (s.travel) FULL_REFRESH_MS else SHOWS_REFRESH_MS
        // Tryb gościa i podróżny: doszła albo zniknęła aplikacja serwisu – ranking trzeba ułożyć od nowa.
        if (s.limited && hasTmdbKey && rankedFor != null && attempt { signOf(services(s)) }?.let { it != rankedFor } == true) {
            refresh()
            return
        }
        when {
            // Odświeżenie już trwa – powrót do Doma w tym czasie nie dokłada drugiego.
            now - lastRefreshAt > fullEvery && refreshLock.isLocked -> return
            now - lastRefreshAt > fullEvery && now - lastTryAt > RETRY_MS -> refresh()
            now - lastShowsAt > showsEvery -> {
                refreshShows()
                refreshEmbyResume()
            }
            else -> {
                refreshEmbyResume()
                if (hasSeerr && _nas.value.isEmpty()) runCatching { refreshNas() }
            }
        }
    }

    /** Po nieudanym odświeżeniu (np. brak sieci tuż po włączeniu telewizora) próbuje jeszcze raz. */
    suspend fun retryIfFailed() {
        if (System.currentTimeMillis() - lastTryAt < retryWait) return
        when {
            tmdbFailed -> refresh()
            // Gość: od Emby zależy też ranking.
            embyFailed -> if (settings.current().guestMode) refresh() else refreshEmby()
        }
    }

    /** Same listy z Emby (NAS mógł być wyłączony przy pełnym odświeżeniu) – bez pytania TMDB. */
    private suspend fun refreshEmby() = refreshLock.withLock {
        val problem = refreshEmbyLists(settings.current())
        noteResult(tmdb = tmdbFailed, emby = problem != null)
        if (problem == null) _feeds.update { f -> f.copy(problems = f.problems.filterNot { it.startsWith(EMBY_PROBLEM) }) }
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
        updateFollowedShows()
        lastShowsAt = System.currentTimeMillis()
    }

    /** Szczegóły wszystkich obserwowanych seriali naraz i jeden zapis listy (zamiast zapisu po każdym serialu). */
    private suspend fun updateFollowedShows() {
        val details = library.state.value.shows.parallel { tmdb.tvDetails(it.tmdbId) }.filterNotNull().associateBy { it.tmdbId }
        if (details.isEmpty()) return
        library.update { lib -> lib.copy(shows = lib.shows.map { s -> details[s.tmdbId]?.let { withDetails(s, it) } ?: s }) }
        // Kadr następnego odcinka i czas nadrabiania – także przy starcie.
        val next = library.state.value.shows.filter { it.started && it.hasNewEpisode }
            .parallel { show -> show.tmdbId to nextInfo(show) }.filterNotNull().toMap()
        library.update { lib -> lib.copy(shows = lib.shows.map { s -> next[s.tmdbId]?.invoke(s) ?: s }) }
    }

    /** Tylko „Kontynuuj” z Emby – jedno szybkie zapytanie w sieci domowej. */
    private suspend fun refreshEmbyResume() {
        if (refreshLock.isLocked) return
        val s = settings.current()
        val resume = withContext(Dispatchers.IO) { emby(s)?.let { runCatching { it.resumeFor(s) }.getOrNull() } } ?: return
        if (stillFor(s)) _feeds.update { it.copy(embyResume = resume) }
    }

    /** Pełne odświeżenie. Prośby, które przyjdą, zanim się zacznie, załatwia jedno wykonanie. */
    suspend fun refresh() {
        restore()
        refreshes.run { refreshAll() }
    }

    /** Czyje są listy: inny profil Emby = inne dane (nie mieszamy ich nawet w pamięci podręcznej). */
    private fun owner(s: LauncherSettings) = when {
        s.travel -> "podróż"
        s.guestMode -> "gość|${s.guestEmbyProfile}"
        else -> ""
    }

    /** Czy przez czas pytania serwera nie zmienił się profil (wtedy wyniku nie pokazujemy). */
    private suspend fun stillFor(s: LauncherSettings) = owner(settings.current()) == owner(s)

    /** „Kontynuuj”: gość widzi tylko to, co zaczął na profilu gości; bez wybranego profilu – nic. */
    private fun Emby.resumeFor(s: LauncherSettings): List<EmbyItem> = if (s.guestMode && s.guestEmbyProfile.isBlank()) emptyList() else resume()

    /** Koniec „Naszego wyjazdu” (albo wejście w tryb podróżny): z telewizora znikają listy i wszystko z NAS-a. */
    suspend fun forgetLists() {
        library.clear()
        val s = settings.current()
        withContext(Dispatchers.IO) {
            // Zapisany ranking podróżny nie ma nic o Was i przydaje się bez internetu; domowy kasujemy.
            if (cache.load(owner(s), null) == null) cache.clear()
        }
    }

    /** Pilnuje zmiany trybu gościa i jego profilu: inny profil = inne dane, starych nie pokazujemy nawet na chwilę. */
    suspend fun followOwner() {
        settings.flow.map(::owner).distinctUntilChanged().drop(1).collect {
            _feeds.value = Feeds(loading = true)
            _recentNas.value = emptyList()
            attempt { refresh() }
        }
    }

    /** Raz po starcie: ostatnio zapisane listy od razu na ekran. */
    suspend fun restore() = restoreLock.withLock {
        if (restored) return@withLock
        restored = true
        val saved = withContext(Dispatchers.IO) { cache.load(owner(settings.current()), secrets.get(SecretStore.EMBY_KEY)) } ?: return@withLock
        _feeds.value = saved.feeds
        _recentNas.value = saved.recentNas
        rankedFor = saved.rankedFor
        // Android potrafi zamknąć Doma podczas filmu – po powrocie w ciągu godziny nie pobieramy wszystkiego od nowa.
        // W podróży zapisane listy wystarczają także po wyłączeniu telewizora.
        if (System.currentTimeMillis() - saved.savedAt in 0..(if (settings.current().travel) TRAVEL_REFRESH_MS else FRESH_MS)) {
            lastRefreshAt = saved.savedAt
            lastShowsAt = saved.savedAt
        }
    }

    private suspend fun refreshAll() = coroutineScope {
        _feeds.update { it.copy(loading = true) }
        val s = settings.current()
        // Każda część trafia na ekran, gdy tylko jest gotowa – Emby i NAS nie czekają na TMDB.
        val emby = async { refreshEmbyLists(s) }
        val nasJob = launch { attempt { refreshNas() } }
        val own = launch { if (hasTmdbKey) attempt { refreshLibrary(s) } }
        val lists = async {
            // Ranking gościa pokazuje też to, co jest w Emby, więc najpierw trzeba to wiedzieć.
            if (s.guestMode) { emby.await(); nasJob.join() }
            refreshLists(s)
        }
        val (tmdbDown, listProblems) = lists.await()
        val embyProblem = emby.await()
        own.join()
        nasJob.join()
        val problems = listProblems + listOfNotNull(embyProblem)
        noteResult(tmdb = tmdbDown, emby = embyProblem != null)
        if (!tmdbDown) {
            lastRefreshAt = lastTryAt
            lastShowsAt = lastTryAt
        }
        problems.forEach { pl.dom.launcher.util.ErrorLog.add("Seriale i filmy", it) }
        _feeds.update { it.copy(problems = problems, loading = false) }
        // Obejrzane i ukryte mogły się w międzyczasie zmienić.
        attempt { refreshNas() }
        if (!tmdbDown && stillFor(s)) saveCache(owner(s))
    }

    private suspend fun saveCache(owner: String) = withContext(Dispatchers.IO) {
        attempt { cache.save(owner, _feeds.value, _recentNas.value, secrets.get(SecretStore.EMBY_KEY), rankedFor) }
    }

    /** Listy z Emby; zwraca opis problemu albo null. */
    private suspend fun refreshEmbyLists(s: LauncherSettings): String? = withContext(Dispatchers.IO) {
        val client = emby(s)
        if (client == null) {
            _feeds.update { it.copy(embyResume = emptyList(), embyMovies = emptyList(), embyShows = emptyList(), inEmby = emptySet()) }
            return@withContext null
        }
        runCatching {
            val resume = client.resumeFor(s)
            if (stillFor(s)) _feeds.update { it.copy(embyResume = resume) }
            val movies = client.latest(movies = true)
            val shows = client.latest(movies = false)
            val all = client.library()
            if (stillFor(s)) _feeds.update { it.copy(embyMovies = movies, embyShows = shows, inEmby = all) }
        }.exceptionOrNull()?.let { "$EMBY_PROBLEM: ${it.message}" }
    }

    /** Wasze listy: nowe odcinki, dostępność, okładki, linki. */
    private suspend fun refreshLibrary(s: LauncherSettings) {
        updateFollowedShows()
        // Lista „Do obejrzenia”: przy starcie launchera i potem raz na 24 h.
        // W podróży nie: listy przyjechały z salonu i tam wrócą, a dostępność w kamperze jest inna.
        if (!s.travel) attempt { checkAvailability(s.providers) }
        attempt { updateLibraryPosters() }
        // Linki do tytułów w Netflixie / Disney+ – z wyprzedzeniem, żeby „Oglądaj” działało od razu.
        val lib = library.state.value
        (lib.shows.map { MediaType.TV to it.tmdbId to it.provider } + lib.watchlist.map { it.type to it.tmdbId to it.provider })
            .filter { (_, p) -> p?.lowercase()?.let { "netflix" in it || "disney" in it } == true }
            .chunked(4).forEach { batch -> batch.parallel { (key, _) -> deepLinks.ids(key.first, key.second) } }
    }

    /** „Na topie” i „Bo oglądaliście…”; zwraca, czy TMDB zawiodło, i komunikaty. */
    private suspend fun refreshLists(s: LauncherSettings): Pair<Boolean, List<String>> {
        if (!hasTmdbKey) {
            _feeds.update { it.copy(movies = emptyList(), shows = emptyList(), becauseMovies = null, becauseShows = null) }
            return false to listOf("Wpisz klucz TMDB na stronie konfiguracji w telefonie (zębatka → kod QR).")
        }
        val seerrClient = seerr(s.seerrUrl)
        val offline = "Lista pojawi się, gdy będzie internet."
        val nothingYet = _feeds.value.let { it.movies.isEmpty() && it.shows.isEmpty() }
        val mine = attempt { services(s) } ?: return true to (if (s.travel && nothingYet) listOf(offline) else emptyList())
        rankedFor = signOf(mine)
        if (mine.isEmpty() && seerrClient == null && !(s.guestMode && emby(s) != null)) {
            return false to listOf(
                if (s.travel && s.providers.isNotEmpty()) "Na tym telewizorze nie ma aplikacji z zaznaczonych serwisów."
                else if (s.travel) "Na tym telewizorze nie ma jeszcze aplikacji z filmami. Ranking pojawi się, gdy zainstalujesz np. Netflixa."
                else "Zaznacz swoje serwisy streamingowe na stronie konfiguracji w telefonie.",
            )
        }
        return coroutineScope {
            launch { withContext(Dispatchers.IO) { refreshLogos() } }
            val movies = async { refreshRanking(MediaType.MOVIE, s, mine, seerrClient) }
            val shows = async { refreshRanking(MediaType.TV, s, mine, seerrClient) }
            val down = !movies.await() or !shows.await()
            val empty = _feeds.value.let { it.movies.isEmpty() && it.shows.isEmpty() }
            down to (if (down && empty) listOf(if (s.travel) offline else "TMDB nie odpowiada – sprawdź klucz i połączenie.") else emptyList())
        }
    }

    /**
     * „Na topie w tym tygodniu”: trendy tygodnia z TMDB (ze wszystkich serwisów), z logo Waszego serwisu.
     * Gdy trendy nie przyjdą, zostaje poprzednia lista, a gdy jej nie ma – popularne z Seerr albo z Waszych serwisów.
     * Tryb gościa: dłuższy ranking, bo ekran zostawia z niego tylko to, co da się tu obejrzeć ([watchable]).
     * False = trendy się nie wczytały i trzeba spróbować znowu.
     */
    private suspend fun refreshRanking(type: MediaType, s: LauncherSettings, mine: List<StreamingProvider>, seerrClient: Seerr?): Boolean = withContext(Dispatchers.IO) {
        fun show(list: List<MediaItem>) = _feeds.update { if (type == MediaType.MOVIE) it.copy(movies = list) else it.copy(shows = list) }
        // Z TMDB: popularne w Waszych serwisach (z nazwą serwisu do logo na karcie).
        val known = async { roundRobin(mine.parallel { p -> tmdb.discover(type, p) }.map { it.orEmpty() }) }
        // Bez tytułów przed premierą (np. zapowiadane hity, których jeszcze nie da się obejrzeć).
        val today = java.time.LocalDate.now().toString()
        val trending = attempt { tmdb.trending(type, pages = if (s.limited) 5 else 2) }?.filter { it.releaseDate != null && it.releaseDate <= today }?.takeIf { it.isNotEmpty() }
        val current = _feeds.value.let { if (type == MediaType.MOVIE) it.movies else it.shows }
        if (trending != null || current.isEmpty()) {
            val providerOf = known.await().associate { it.tmdbId to it.provider }
            val base = trending ?: seerrClient?.let { popularInSeerr(type, it) } ?: known.await()
            val all = withProviders(base.map { it.copy(provider = it.provider ?: providerOf[it.tmdbId]) }, mine, limit = 100, days = if (s.travel) 14 else 3)
            // Dla wielu tytułów nie wiadomo, gdzie są (TMDB przerywa) – zostaje poprzednia lista i próbujemy znowu.
            val unknown = all.count { it.provider == null && !providerCache.containsKey(nasKey(it.type, it.tmdbId)) }
            if (s.limited && mine.isNotEmpty() && unknown > all.size / 4) return@withContext false
            // Gość widzi tylko to, co obejrzy na tym telewizorze – dla reszty nie szukamy okładek.
            val named = if (s.limited) all.watchable({ true }, ::onNas) else all
            // Polskie okładki tam, gdzie TMDB je ma.
            if (stillFor(s) && (named.isNotEmpty() || s.limited)) show(attempt { polish.apply(named) } ?: named)
        }
        if (mine.isNotEmpty() && trending != null && !s.limited) {
            val b = attempt { because(type, mine) }?.let { b -> b.copy(items = attempt { polish.apply(b.items) } ?: b.items) }
            _feeds.update { if (type == MediaType.MOVIE) it.copy(becauseMovies = b) else it.copy(becauseShows = b) }
        }
        trending != null
    }

    /** Popularne z Seerr (zapas, gdy TMDB nie odda trendów). */
    private fun popularInSeerr(type: MediaType, client: Seerr): List<MediaItem>? {
        val pages = (1..3).flatMap { page -> runCatching { client.discover(type, page, Tmdb.MIN_DATE) }.getOrDefault(emptyList()) }
        val states = pages.mapNotNull { (item, st) -> st?.let { nasKey(item.type, item.tmdbId) to it } }
        if (states.isNotEmpty()) _nas.update { it + states }
        return pages.map { it.first }.distinctBy { it.tmdbId }.takeIf { it.isNotEmpty() }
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
            .let { list -> attempt { withProviders(list, services(settings.current()), limit = 24) } ?: list }
        attempt { polish.apply(found) } ?: found
    }

    /** Test połączenia z TMDB (null = działa, inaczej opis problemu). */
    suspend fun testTmdb(): String? = withContext(Dispatchers.IO) {
        if (!hasTmdbKey) return@withContext "Brak klucza TMDB"
        runCatching { tmdb.providers() }.exceptionOrNull()?.let { "TMDB: " + (it.message ?: "brak odpowiedzi") }
    }

    /** Test połączenia z Emby (null = działa). */
    suspend fun testEmby(): String? = withContext(Dispatchers.IO) {
        val client = emby(settings.current()) ?: return@withContext "Brak adresu albo klucza Emby"
        runCatching { client.resume() }.exceptionOrNull()?.let { "Emby: " + (it.message ?: "brak odpowiedzi") }
    }

    /** Polskie okładki dla obserwowanych seriali i listy „Do obejrzenia”. */
    private suspend fun updateLibraryPosters() {
        val lib = library.state.value
        val found = polish.postersFor((lib.shows.map { MediaType.TV to it.tmdbId } + lib.watchlist.map { it.type to it.tmdbId }).distinct())
        library.update { current ->
            current.copy(
                shows = current.shows.map { s -> found[MediaType.TV to s.tmdbId]?.let { s.copy(posterPath = it) } ?: s },
                watchlist = current.watchlist.map { w -> found[w.type to w.tmdbId]?.let { w.copy(posterPath = it) } ?: w },
            )
        }
    }

    /** Szczegóły do ekranu podglądu, z serwisem, w którym tytuł jest dostępny. */
    suspend fun details(type: MediaType, tmdbId: Int): MediaDetails = withContext(Dispatchers.IO) {
        val details = tmdb.details(type, tmdbId)
        val s = settings.current()
        val mineIds = (attempt { services(s) } ?: emptyList()).map { it.id }.toSet()
        val ours = details.offersFlatrate.firstOrNull { it.first in mineIds }
        // Tryb gościa i podróżny: tylko to, co da się włączyć na tym telewizorze.
        if (s.limited) return@withContext details.copy(item = details.item.copy(provider = ours?.second))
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
    private suspend fun because(type: MediaType, providers: List<StreamingProvider>): Because? {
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
        val items = candidates.parallel { item ->
            val av = tmdb.availability(type, item.tmdbId, providers)
            if (av.mine) item.copy(provider = av.provider) else null
        }.filterNotNull()
        return if (items.isEmpty()) null else Because(seed.second, items)
    }

    suspend fun season(tmdbId: Int, season: Int): List<SeasonEpisode> = withContext(Dispatchers.IO) { tmdb.season(tmdbId, season) }

    suspend fun providers(): List<StreamingProvider> = withContext(Dispatchers.IO) { tmdb.providers() }

    /** Dodaje serial do obserwowanych. caughtUp = jesteście na bieżąco (obejrzane do ostatniego odcinka). */
    suspend fun follow(tmdbId: Int, caughtUp: Boolean = true) {
        val (details, availability) = withContext(Dispatchers.IO) {
            tmdb.tvDetails(tmdbId) to (runCatching { tmdb.availability(MediaType.TV, tmdbId, servicesHere()) }.getOrNull() ?: Availability(null, false))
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
    private suspend fun updateNextInfo(tmdbId: Int) {
        val show = library.state.value.shows.firstOrNull { it.tmdbId == tmdbId } ?: return
        val change = nextInfo(show)
        library.update { lib -> lib.copy(shows = lib.shows.map { s -> if (s.tmdbId == tmdbId) change(s) else s }) }
    }

    /** Pobiera sezony do nadrobienia i zwraca zmianę do zapisania przy serialu. */
    private suspend fun nextInfo(show: FollowedShow): (FollowedShow) -> FollowedShow {
        val next = show.nextToWatch
        val last = show.lastAired
        if (next == null || last == null || !show.hasNewEpisode) return { it.copy(nextFor = null, catchUpMinutes = null) }
        // Wszystkie sezony do nadrobienia (wcześniej liczyły się tylko 4 pierwsze – stąd za mały czas).
        val episodes = (next.season..last.season).take(60).parallel { n -> tmdb.season(show.tmdbId, n) }.flatMap { it.orEmpty() }
        val nextEp = episodes.firstOrNull { it.season == next.season && it.number == next.number }
        val pending = episodes.filter { Episode(it.season, it.number) >= next && Episode(it.season, it.number) <= last }
        // Brak długości odcinka: średnia z pozostałych odcinków serialu, a jak nic nie wiadomo – 45 min.
        val typical = pending.mapNotNull { it.runtime }.takeIf { it.isNotEmpty() }?.average()?.toInt() ?: 45
        val minutes = pending.sumOf { it.runtime ?: typical }
        return { s ->
            s.copy(nextFor = next, nextName = nextEp?.name?.takeIf { it.isNotBlank() }, nextStill = nextEp?.stillPath, catchUpMinutes = minutes.takeIf { it > 0 })
        }
    }

    suspend fun addToWatchlist(type: MediaType, tmdbId: Int) {
        if (library.state.value.isOnWatchlist(type, tmdbId)) return
        val (item, availability) = withContext(Dispatchers.IO) {
            tmdb.item(type, tmdbId) to (runCatching { tmdb.availability(type, tmdbId, servicesHere()) }.getOrNull() ?: Availability(null, false))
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

    private fun withDetails(s: FollowedShow, d: TvDetails) = s.copy(
        name = d.name, posterPath = s.posterPath ?: d.posterPath, backdropPath = d.backdropPath ?: s.backdropPath,
        seasons = d.seasons, lastAired = d.lastAired, nextAir = d.nextAir, ended = d.ended,
        updatedAt = System.currentTimeMillis(), firstAirDate = d.firstAirDate ?: s.firstAirDate,
    )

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
        class Result(val entry: ToWatch, val av: Availability, val becameReady: Boolean, val release: ReleaseInfo?, val network: String?)
        val results = due.parallel { entry ->
            val av = tmdb.availability(entry.type, entry.tmdbId, providers)
            val wasReady = entry.mine && released(entry.releaseDate, checkedAtOf(entry))
            val isReady = av.mine && released(entry.releaseDate, now)
            // Jeszcze nie do obejrzenia u Was: film – premiera w kinach / na VOD, serial – kanał premiery.
            val release = if (!isReady && entry.type == MediaType.MOVIE) attempt { tmdb.movieRelease(entry.tmdbId) } else null
            val network = if (!isReady && entry.type == MediaType.TV) attempt { tmdb.tvNetwork(entry.tmdbId) } else null
            Result(entry, av, isReady && !wasReady, release, network)
        }.filterNotNull()
        if (results.isEmpty()) return
        val shows = results.filter { it.entry.followed }.associateBy { it.entry.tmdbId }
        val list = results.filterNot { it.entry.followed }.associateBy { it.entry.type to it.entry.tmdbId }
        library.update { lib ->
            lib.copy(
                shows = lib.shows.map { s ->
                    val r = shows[s.tmdbId] ?: return@map s
                    s.copy(provider = r.av.provider, mine = r.av.mine, checkedAt = now, newSince = if (r.becameReady) now else s.newSince, network = r.network ?: s.network)
                },
                watchlist = lib.watchlist.map { w ->
                    val r = list[w.type to w.tmdbId] ?: return@map w
                    w.copy(
                        provider = r.av.provider, mine = r.av.mine, checkedAt = now, newSince = if (r.becameReady) now else w.newSince,
                        release = r.release ?: w.release, network = r.network ?: w.network,
                    )
                },
            )
        }
        results.filter { it.becameReady }.forEach { r ->
            val what = if (r.entry.type == MediaType.MOVIE) "Film" else "Serial"
            onNews?.invoke("Nowe na ${r.av.provider}", "$what „${r.entry.title}” jest już do obejrzenia na ${r.av.provider}.")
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
    suspend fun embyTarget(type: MediaType, tmdbId: Int, episode: Episode? = null): Pair<String?, String>? = withContext(Dispatchers.IO) {
        val client = emby(settings.current()) ?: return@withContext null
        runCatching {
            val found = client.findByTmdb(type == MediaType.MOVIE, tmdbId) ?: return@runCatching null
            val item = when {
                type == MediaType.MOVIE -> found
                else -> episode?.let { client.episode(found, it.season, it.number) } ?: client.nextUp(found) ?: found
            }
            client.serverId() to item
        }.getOrNull()
    }

    /** Emby: id serwera (dla pozycji z „Kontynuuj”). */
    suspend fun embyServerId(): String? = withContext(Dispatchers.IO) { emby(settings.current())?.let { runCatching { it.serverId() }.getOrNull() } }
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
    private val recentCache = java.util.concurrent.ConcurrentHashMap<String, MediaItem>()

    val hasSeerr: Boolean get() = secrets.has(SecretStore.SEERR_KEY)

    /** Stan tytułu na NAS-ie. Bez Seerr (telewizor gościa) liczy się to, co jest w bibliotece Emby. */
    fun nasState(type: MediaType, tmdbId: Int): NasState? = nasStateFrom(_nas.value, _feeds.value, type, tmdbId)

    fun nasStateFrom(states: Map<String, NasState>, feeds: Feeds, type: MediaType, tmdbId: Int): NasState? {
        val key = nasKey(type, tmdbId)
        return states[key] ?: if (!hasSeerr && key in feeds.inEmby) NasState(5) else null
    }

    private fun onNas(item: MediaItem) = nasState(item.type, item.tmdbId)?.available == true

    @Volatile private var lastNasAt = 0L
    @Volatile private var lastRequestAt = 0L

    /**
     * Stan NAS-a, gdy Dom jest na ekranie: co 30 s, gdy coś się pobiera albo zostało zamówione w ostatniej
     * pół godzinie, inaczej co 5 min (tytuł, którego nie da się znaleźć, nie może pytać bez końca).
     */
    suspend fun refreshNasIfDue() {
        if (!hasSeerr) return
        val now = System.currentTimeMillis()
        val busy = _nas.value.values.any { it.downloading } || now - lastRequestAt < 30 * 60_000L
        if (now - lastNasAt >= (if (busy) 30_000L else 5 * 60_000L)) refreshNas()
    }

    /** Odświeża stany z Seerr. */
    suspend fun refreshNas() = withContext(Dispatchers.IO) {
        lastNasAt = System.currentTimeMillis()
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
        _recentNas.value.forEach { recentCache.putIfAbsent(nasKey(it.type, it.tmdbId), it) }
        val missing = fresh.map { it.key }.filter { !recentCache.containsKey(it) }.parallel { key ->
            val (t, id) = key.split(':')
            tmdb.basic(MediaType.valueOf(t), id.toInt())
        }.filterNotNull()
        (attempt { polish.apply(missing) } ?: missing).forEach { recentCache[nasKey(it.type, it.tmdbId)] = it }
        _recentNas.value = fresh.mapNotNull { recentCache[it.key] }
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
        lastRequestAt = System.currentTimeMillis()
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
                val onNas = emby(settings.current())?.findByTmdb(type == MediaType.MOVIE, tmdbId) != null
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

    /** Klient Emby dla tego telewizora (w trybie gościa – na profilu gościa). */
    private fun emby(s: LauncherSettings): Emby? {
        if (s.travel) return null
        val url = s.embyUrl
        val key = secrets.get(SecretStore.EMBY_KEY)
        if (url.isBlank() || key.isNullOrBlank()) return null
        val profile = s.guestEmbyProfile.takeIf { s.guestMode && it.isNotBlank() }
        val id = "$url|$key|${profile.orEmpty()}"
        embyClient?.let { (cachedId, client) -> if (cachedId == id) return client }
        return Emby(url, key, profile).also { embyClient = id to it }
    }

    /** Profile w Emby (strona w telefonie). */
    suspend fun embyProfiles(): List<String> = withContext(Dispatchers.IO) {
        emby(settings.current())?.let { runCatching { it.userNames() }.getOrNull() }.orEmpty()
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
        /** Pełne odświeżenie w trybie podróżnym. */
        const val TRAVEL_REFRESH_MS = 3 * FULL_REFRESH_MS
        const val RETRY_MS = 60_000L
        const val FRESH_MS = 3600_000L
        private const val FOR = "_dla"
        private const val EMBY_PROBLEM = "Nie mogę połączyć się z Emby"
    }
}

/** Zostawia tylko to, co da się obejrzeć na tym telewizorze: w zainstalowanej aplikacji serwisu albo z NAS-a. */
fun List<MediaItem>.watchable(installed: (String) -> Boolean, onNas: (MediaItem) -> Boolean): List<MediaItem> =
    filter { it.provider?.let(installed) == true || onNas(it) }
