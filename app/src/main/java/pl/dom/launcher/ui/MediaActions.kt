package pl.dom.launcher.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import android.os.SystemClock
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.tv.material3.Button
import androidx.tv.material3.Text
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import pl.dom.launcher.LauncherApp
import pl.dom.launcher.media.EmbyItem
import pl.dom.launcher.media.FollowedShow
import pl.dom.launcher.media.Episode
import pl.dom.launcher.media.MediaDetails
import pl.dom.launcher.media.SeasonEpisode
import pl.dom.launcher.media.MediaItem
import pl.dom.launcher.media.MediaType
import pl.dom.launcher.media.WatchItem
import pl.dom.launcher.media.ToWatch
import java.time.LocalDate
import java.time.temporal.ChronoUnit

data class MenuAction(val label: String, val action: () -> Unit)
data class MenuRequest(val title: String, val actions: List<MenuAction>)

/**
 * Co się dzieje po wybraniu karty: OK otwiera aplikację serwisu (albo Emby),
 * przytrzymanie OK pokazuje menu z opcjami listy.
 */
class MediaActions(
    private val app: LauncherApp,
    private val scope: CoroutineScope,
    private val toast: (String) -> Unit,
    private val menu: (MenuRequest) -> Unit,
    private val openDetail: (DetailRequest) -> Unit = {},
) {
    private val media get() = app.media
    @Volatile private var menuOpenedAt = 0L

    /** Po przytrzymaniu OK karta nie może się jeszcze „kliknąć” przy puszczeniu przycisku. */
    private fun justOpenedMenu() = SystemClock.uptimeMillis() - menuOpenedAt < 1200

    private fun showMenu(request: MenuRequest) {
        menuOpenedAt = SystemClock.uptimeMillis()
        menu(request)
    }

    /** OK na karcie. */
    fun openProvider(provider: String?, title: String) {
        if (!justOpenedMenu()) launchProvider(provider, title)
    }

    /** OK na karcie z Emby – od razu ta pozycja w aplikacji Emby. */
    fun openEmby(item: EmbyItem? = null) {
        if (!justOpenedMenu()) launchEmby(embyItemId = item?.id)
    }

    /** Krótki komunikat na dole ekranu. */
    fun say(message: String) = toast(message)

    /** „Oglądaj w Emby” – tytuł jest na NAS-ie. */
    fun watchOnNas(type: MediaType, tmdbId: Int) {
        if (!justOpenedMenu()) launchEmby(type, tmdbId)
    }

    /**
     * „Pobierz na NAS”: zawsze pyta jeszcze raz (na pilocie łatwo kliknąć przypadkiem).
     * Przy serialu to samo okno służy do wyboru sezonów.
     * [seasons] – numery sezonów serialu, [seasonStatus] – stan sezonów w Seerr (5 = jest, 2/3 = zamówiony).
     */
    fun askNasRequest(type: MediaType, tmdbId: Int, title: String, seasons: List<Int> = emptyList(), seasonStatus: Map<Int, Int> = emptyMap()) {
        if (justOpenedMenu()) return
        if (!media.hasSeerr) {
            toast("Najpierw wpisz adres i klucz Seerr na stronie w telefonie (Połączenia)")
            return
        }
        val actions = if (type == MediaType.MOVIE) {
            listOf(
                MenuAction("Tak, pobierz") { requestNas(type, tmdbId, title, null) },
                MenuAction("Anuluj") {},
            )
        } else {
            val missing = seasons.filter { (seasonStatus[it] ?: 1) !in setOf(2, 3, 4, 5) }
            buildList {
                if (missing.size > 1 || (missing.size == 1 && seasons.size == 1)) {
                    add(MenuAction(if (missing.size == seasons.size) "Wszystkie sezony" else "Wszystkie brakujące sezony (${missing.size})") {
                        requestNas(type, tmdbId, title, if (missing.size == seasons.size) null else missing)
                    })
                }
                missing.forEach { n -> add(MenuAction("Tylko $n. sezon") { requestNas(type, tmdbId, title, listOf(n)) }) }
                if (missing.isEmpty()) add(MenuAction("Wszystkie sezony są już na NAS-ie albo zamówione") {})
                add(MenuAction("Anuluj") {})
            }
        }
        showMenu(MenuRequest("Pobrać „$title” na NAS?", actions))
    }

    /** „Anuluj pobieranie na NAS” – też z potwierdzeniem. */
    fun askNasCancel(type: MediaType, tmdbId: Int, title: String) {
        if (justOpenedMenu()) return
        showMenu(
            MenuRequest(
                "Anulować pobieranie „$title” na NAS?",
                listOf(
                    MenuAction("Tak, anuluj") {
                        toast("Sprawdzam, czy nic się jeszcze nie pobrało – to może potrwać do 2 minut")
                        run("Anulowano pobieranie „$title”") { media.cancelNas(type, tmdbId)?.let { throw IllegalStateException(it) } }
                    },
                    MenuAction("Nie") {},
                ),
            ),
        )
    }

    private fun requestNas(type: MediaType, tmdbId: Int, title: String, seasons: List<Int>?) {
        run("Zamówiono „$title” – pojawi się na NAS-ie po pobraniu") {
            media.requestNas(type, tmdbId, seasons)?.let { throw IllegalStateException(it) }
        }
    }

    /** Wyszukiwanie w zakładkach Filmy / Seriale (tylko dany rodzaj). */
    suspend fun search(text: String, type: MediaType): List<MediaItem> =
        media.search(text).filter { it.type == type }

    /** OK na plakacie – podgląd tytułu na cały ekran. */
    fun detail(type: MediaType, tmdbId: Int) {
        if (!justOpenedMenu()) {
            // Otwarte przytrzymaniem OK – reszta tego naciśnięcia nie trafi w „Oglądaj w …”.
            pl.dom.launcher.service.OkGuard.consumeRest()
            openDetail(DetailRequest(type, tmdbId))
        }
    }

    /** OK na karcie „Dalej”: otwiera serwis i zapamiętuje odcinek do pytania „Obejrzeliście…?”. */
    fun watchShow(show: FollowedShow) {
        if (justOpenedMenu()) return
        show.nextToWatch?.let { WatchPrompt.started(show.tmdbId, show.name, it) }
        // Serial z NAS-a (albo zaczęty w Emby) – Emby, a nie serwis streamingowy.
        if (onNasOrEmby(MediaType.TV, show.tmdbId)) launchEmby(MediaType.TV, show.tmdbId)
        else launchProvider(show.provider, show.name, MediaType.TV, show.tmdbId)
    }

    /** Przycisk „Oglądaj” w podglądzie: aplikacja serwisu, jeśli się da – od razu na stronie tytułu. */
    fun watch(provider: String?, title: String, show: FollowedShow? = null, type: MediaType? = null, tmdbId: Int? = null) {
        if (!GuestMode.active) show?.let { s -> if (s.started && s.hasNewEpisode) s.nextToWatch?.let { WatchPrompt.started(s.tmdbId, s.name, it) } }
        launchProvider(provider, title, type, tmdbId)
    }

    /** Czy tytuł jest na NAS-ie albo zaczęty w Emby. */
    fun onNasOrEmby(type: MediaType, tmdbId: Int): Boolean =
        media.nas.value[pl.dom.launcher.media.nasKey(type, tmdbId)]?.available == true ||
            media.feeds.value.embyResume.any { it.tmdbId == tmdbId && it.isMovie == (type == MediaType.MOVIE) }

    /** Przycisk „Obserwuj…” / „Obserwujecie ✓” w podglądzie – opcje w małym menu. */
    fun menuForFollow(tmdbId: Int, title: String, followed: Boolean) {
        showMenu(
            MenuRequest(
                title,
                if (followed) {
                    listOf(MenuAction("Przestań obserwować") { unfollow(tmdbId, title) })
                } else {
                    listOf(
                        MenuAction("Jesteśmy na bieżąco") { follow(tmdbId, title, caughtUp = true) },
                        MenuAction("Oglądamy od początku") { follow(tmdbId, title, caughtUp = false) },
                    )
                },
            ),
        )
    }

    fun explainFollowedOnList(started: Boolean) {
        toast(
            if (started) "Obserwowany serial jest w „Dalej”, gdy wyjdzie nowy odcinek"
            else "Niezaczęty obserwowany serial jest automatycznie na liście „Do obejrzenia”",
        )
    }

    fun answerWatchPrompt(p: WatchPrompt.Pending, watched: Boolean) {
        WatchPrompt.ask.value = null
        if (watched) run("Zapisano: ${p.episode.label} obejrzany") { media.setWatched(p.tmdbId, p.episode.season, p.episode.number) }
    }

    /** Przycisk „Obejrzany” w podglądzie filmu (przełącza). */
    fun toggleMovieWatched(item: MediaItem, watched: Boolean) =
        if (watched) run("Usunięto z obejrzanych") { media.unmarkMovieWatched(item.tmdbId) }
        else run("„${item.title}” w obejrzanych") { media.markMovieWatched(item.tmdbId, item.title, item.posterPath) }

    fun follow(tmdbId: Int, title: String, caughtUp: Boolean) =
        run("Obserwujecie „$title”") { media.follow(tmdbId, caughtUp = caughtUp) }

    fun unfollow(tmdbId: Int, title: String) =
        run("Usunięto „$title” z obserwowanych") { media.unfollow(tmdbId) }

    fun toggleWatchlist(type: MediaType, tmdbId: Int, title: String, onList: Boolean) =
        if (onList) run("Usunięto „$title” z listy") { media.removeFromWatchlist(type, tmdbId) }
        else run("Dodano „$title” do listy") { media.addToWatchlist(type, tmdbId) }

    /** OK na odcinku w podglądzie serialu. */
    fun menuForEpisode(d: MediaDetails, ep: SeasonEpisode) {
        if (GuestMode.active) {
            // Tryb gościa: bez oznaczania obejrzanych – OK po prostu włącza serial.
            if (!justOpenedMenu()) {
                if (onNasOrEmby(MediaType.TV, d.item.tmdbId)) launchEmby(MediaType.TV, d.item.tmdbId)
                else launchProvider(d.item.provider, d.item.title, MediaType.TV, d.item.tmdbId)
            }
            return
        }
        val episode = Episode(ep.season, ep.number)
        val followed = media.library.state.value.isFollowed(d.item.tmdbId)
        showMenu(
            MenuRequest(
                "${d.item.title} · ${episode.label}" + (if (ep.name.isNotBlank()) ": ${ep.name}" else ""),
                buildList {
                    add(MenuAction(d.item.provider?.let { "Oglądaj w $it" } ?: "Oglądaj") { watch(d.item.provider, d.item.title) })
                    add(MenuAction("Obejrzane do ${episode.labelUpTo} włącznie") {
                        run("Zapisano: obejrzane do ${episode.labelUpTo}") {
                            if (!followed) media.follow(d.item.tmdbId, caughtUp = false)
                            media.setWatched(d.item.tmdbId, ep.season, ep.number)
                        }
                    })
                    if (followed) {
                        val prev = if (ep.number > 1) Episode(ep.season, ep.number - 1) else null
                        add(MenuAction(prev?.let { "Obejrzane do ${it.labelUpTo} (bez tego)" } ?: "Ten sezon jeszcze nieobejrzany") {
                            run("Zapisano") {
                                if (prev != null) media.setWatched(d.item.tmdbId, prev.season, prev.number)
                                else media.setWatched(d.item.tmdbId, ep.season - 1, if (ep.season > 1) d.seasons[ep.season - 1] ?: 0 else 0)
                            }
                        })
                    }
                },
            ),
        )
    }

    /**
     * Otwiera serwis: Netflix i Disney+ od razu na stronie tytułu (numer z Wikidaty),
     * a gdy numeru nie ma albo aplikacja nie przyjmie linku – samą aplikację.
     */
    private fun launchProvider(provider: String?, title: String, type: MediaType? = null, tmdbId: Int? = null) {
        val target = provider?.let { app.apps.findByName(it) }
        when {
            target == null && provider != null -> { toast("Nie znalazłem aplikacji „$provider” na telewizorze"); return }
            target == null -> { toast("Nie wiem, gdzie jest „$title” – sprawdź serwisy w ustawieniach"); return }
        }
        val pkg = target!!.packageName
        val name = provider!!.lowercase()
        val deep = type != null && tmdbId != null && ("netflix" in name || "disney" in name)
        if (!deep) { app.apps.launch(pkg); return }
        scope.launch {
            val ids = kotlinx.coroutines.withTimeoutOrNull(4000) { media.deepIds(type!!, tmdbId!!) }
            val uri = when {
                "netflix" in name -> ids?.netflix?.let { "https://www.netflix.com/title/$it" }
                else -> ids?.disney?.let { "https://www.disneyplus.com/${if (type == MediaType.MOVIE) "movies" else "series"}/x/$it" }
            }
            if (uri == null || !openLink(pkg, uri, netflix = "netflix" in name)) app.apps.launch(pkg)
        }
    }

    /**
     * Emby: od razu film / następny odcinek (albo pozycja z „Kontynuuj”), a gdy się nie da – sama aplikacja.
     * Emby na Androida: emby://items/{serwer}/{pozycja}; Emby for Android TV: embyatv://tv.emby.embyatv/play/{pozycja}.
     */
    private fun launchEmby(type: MediaType? = null, tmdbId: Int? = null, embyItemId: String? = null) {
        val emby = app.apps.findByName("Emby")
        if (emby == null) { toast("Nie znalazłem aplikacji Emby na telewizorze"); return }
        if (embyItemId == null && (type == null || tmdbId == null)) { app.apps.launch(emby.packageName); return }
        scope.launch {
            val target = kotlinx.coroutines.withTimeoutOrNull(4000) {
                if (embyItemId != null) media.embyServerId() to embyItemId else media.embyTarget(type!!, tmdbId!!)
            }
            val uri = target?.let { (server, item) ->
                if (emby.packageName == "tv.emby.embyatv") "embyatv://tv.emby.embyatv/play/$item"
                else server?.let { "emby://items/$it/$item" }
            }
            if (uri == null || !openLink(emby.packageName, uri)) app.apps.launch(emby.packageName)
        }
    }

    /** Link w konkretnej aplikacji; false, gdy aplikacja go nie obsługuje. */
    private fun openLink(pkg: String, uri: String, netflix: Boolean = false): Boolean {
        val intent = android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(uri))
            .setPackage(pkg)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        if (netflix) intent.putExtra("source", "30")
        if (app.packageManager.resolveActivity(intent, 0) == null) return false
        return runCatching { app.startActivity(intent) }.isSuccess
    }

    /** Z menu karty: przy serialu najpierw pobiera listę sezonów. */
    private fun askNasRequestFor(type: MediaType, tmdbId: Int, title: String) {
        if (type == MediaType.MOVIE) { askNasRequest(type, tmdbId, title); return }
        scope.launch {
            val seasons = runCatching { media.details(type, tmdbId).seasons.keys.sorted() }.getOrDefault(emptyList())
            val status = media.nasDetails(type, tmdbId)?.second ?: emptyMap()
            menuOpenedAt = 0
            askNasRequest(type, tmdbId, title, seasons, status)
        }
    }

    private fun run(done: String, block: suspend () -> Unit) {
        scope.launch {
            runCatching { block() }
                .onSuccess { toast(done) }
                .onFailure { toast(it.message ?: "Coś poszło nie tak") }
        }
    }

    fun menuForShow(show: FollowedShow) {
        val next = show.nextToWatch
        showMenu(
            MenuRequest(
                show.name,
                buildList {
                    add(MenuAction(show.provider?.let { "Oglądaj w $it" } ?: "Oglądaj") { launchProvider(show.provider, show.name, MediaType.TV, show.tmdbId) })
                    if (next != null && show.hasNewEpisode) {
                        add(MenuAction("Obejrzany: ${next.label}") {
                            run("Zapisano: ${next.label} obejrzany") { media.markNextWatched(show.tmdbId) }
                        })
                    }
                    show.lastAired?.let { last ->
                        if (show.hasNewEpisode) {
                            add(MenuAction("Jesteśmy na bieżąco (do ${last.labelUpTo})") {
                                run("Zapisano") { media.setWatched(show.tmdbId, last.season, last.number) }
                            })
                        }
                    }
                    add(MenuAction("Przestań obserwować") { run("Usunięto „${show.name}” z obserwowanych") { media.unfollow(show.tmdbId) } })
                },
            ),
        )
    }

    /** Przytrzymanie OK na pozycji z listy „Do obejrzenia”. */
    fun menuForToWatch(entry: ToWatch) {
        showMenu(
            MenuRequest(
                entry.title,
                buildList {
                    val nas = media.nas.value[pl.dom.launcher.media.nasKey(entry.type, entry.tmdbId)]
                    if (nas?.available == true) add(MenuAction("Oglądaj w Emby (NAS)") { launchEmby(entry.type, entry.tmdbId) })
                    if (entry.ready) add(MenuAction("Oglądaj w ${entry.provider}") { launchProvider(entry.provider, entry.title, entry.type, entry.tmdbId) })
                    if (media.hasSeerr && nas == null && !entry.ready) add(MenuAction("Pobierz na NAS") { menuOpenedAt = 0; askNasRequestFor(entry.type, entry.tmdbId, entry.title) })
                    if (nas?.requested == true) add(MenuAction("Anuluj pobieranie na NAS") { menuOpenedAt = 0; askNasCancel(entry.type, entry.tmdbId, entry.title) })
                    add(MenuAction("Szczegóły i zwiastun") { openDetail(DetailRequest(entry.type, entry.tmdbId)) })
                    if (entry.type == MediaType.TV) {
                        add(MenuAction("Zaczęliśmy – obejrzane S01E01") {
                            run("„${entry.title}” przechodzi do „Dalej”") {
                                if (!entry.followed) media.follow(entry.tmdbId, caughtUp = false)
                                media.setWatched(entry.tmdbId, 1, 1)
                                media.removeFromWatchlist(MediaType.TV, entry.tmdbId)
                            }
                        })
                    } else {
                        add(MenuAction("Obejrzany") {
                            run("„${entry.title}” w obejrzanych") { media.markMovieWatched(entry.tmdbId, entry.title, entry.posterPath) }
                        })
                    }
                    add(MenuAction(if (entry.followed) "Usuń z listy (przestań obserwować)" else "Usuń z listy") {
                        run("Usunięto „${entry.title}” z listy") {
                            if (entry.followed) media.unfollow(entry.tmdbId)
                            media.removeFromWatchlist(entry.type, entry.tmdbId)
                        }
                    })
                },
            ),
        )
    }

    fun menuForWatchItem(item: WatchItem) {
        showMenu(
            MenuRequest(
                item.title,
                buildList {
                    val nas = media.nas.value[pl.dom.launcher.media.nasKey(item.type, item.tmdbId)]
                    if (nas?.available == true) add(MenuAction("Oglądaj w Emby (NAS)") { launchEmby(item.type, item.tmdbId) })
                    add(MenuAction(item.provider?.let { "Oglądaj w $it" } ?: "Oglądaj") { launchProvider(item.provider, item.title, item.type, item.tmdbId) })
                    if (media.hasSeerr && nas == null) add(MenuAction("Pobierz na NAS") { menuOpenedAt = 0; askNasRequestFor(item.type, item.tmdbId, item.title) })
                    if (nas?.requested == true) add(MenuAction("Anuluj pobieranie na NAS") { menuOpenedAt = 0; askNasCancel(item.type, item.tmdbId, item.title) })
                    if (item.type == MediaType.TV) {
                        add(MenuAction("Obserwuj serial (od początku)") {
                            run("Obserwujecie „${item.title}”") { media.follow(item.tmdbId, caughtUp = false) }
                        })
                    }
                    if (item.type == MediaType.MOVIE) {
                        add(MenuAction("Obejrzany") { run("„${item.title}” w obejrzanych") { media.markMovieWatched(item.tmdbId, item.title, item.posterPath) } })
                    }
                    add(MenuAction("Usuń z listy") {
                        run("Usunięto „${item.title}” z listy") { media.removeFromWatchlist(item.type, item.tmdbId) }
                    })
                },
            ),
        )
    }

    fun menuForItem(item: MediaItem) {
        val lib = media.library.state.value
        if (GuestMode.active) {
            // Tryb gościa: tylko oglądanie (bez list, obserwowania i NAS-u).
            val nas = media.nas.value[pl.dom.launcher.media.nasKey(item.type, item.tmdbId)]
            showMenu(
                MenuRequest(
                    item.title,
                    buildList {
                        if (nas?.available == true) add(MenuAction("Oglądaj w Emby (NAS)") { launchEmby(item.type, item.tmdbId) })
                        if (item.provider != null) add(MenuAction("Oglądaj w ${item.provider}") { launchProvider(item.provider, item.title, item.type, item.tmdbId) })
                        add(MenuAction("Szczegóły") { openDetail(DetailRequest(item.type, item.tmdbId)) })
                    },
                ),
            )
            return
        }
        showMenu(
            MenuRequest(
                item.title,
                buildList {
                    if (media.nas.value[pl.dom.launcher.media.nasKey(item.type, item.tmdbId)]?.available == true) {
                        add(MenuAction("Oglądaj w Emby (NAS)") { launchEmby(item.type, item.tmdbId) })
                    }
                    add(MenuAction(item.provider?.let { "Oglądaj w $it" } ?: "Oglądaj") { launchProvider(item.provider, item.title, item.type, item.tmdbId) })
                    if (lib.isOnWatchlist(item.type, item.tmdbId)) {
                        add(MenuAction("Usuń z „Do obejrzenia”") { run("Usunięto z listy") { media.removeFromWatchlist(item.type, item.tmdbId) } })
                    } else {
                        add(MenuAction("Dodaj do „Do obejrzenia”") { run("Dodano „${item.title}” do listy") { media.addToWatchlist(item.type, item.tmdbId) } })
                    }
                    if (item.type == MediaType.TV) {
                        if (lib.isFollowed(item.tmdbId)) {
                            add(MenuAction("Przestań obserwować") { run("Usunięto z obserwowanych") { media.unfollow(item.tmdbId) } })
                        } else {
                            add(MenuAction("Obserwuj – jesteśmy na bieżąco") { run("Obserwujecie „${item.title}”") { media.follow(item.tmdbId, caughtUp = true) } })
                            add(MenuAction("Obserwuj – oglądamy od początku") { run("Obserwujecie „${item.title}”") { media.follow(item.tmdbId, caughtUp = false) } })
                        }
                    } else if (!lib.isWatched(MediaType.MOVIE, item.tmdbId)) {
                        add(MenuAction("Obejrzany") { run("„${item.title}” w obejrzanych") { media.markMovieWatched(item.tmdbId, item.title, item.posterPath) } })
                    }
                    val nas = media.nas.value[pl.dom.launcher.media.nasKey(item.type, item.tmdbId)]
                    if (media.hasSeerr && (nas == null || nas.status == 4)) {
                        add(MenuAction(if (nas == null) "Pobierz na NAS" else "Pobierz resztę na NAS") { menuOpenedAt = 0; askNasRequestFor(item.type, item.tmdbId, item.title) })
                    }
                    if (nas?.requested == true) add(MenuAction("Anuluj pobieranie na NAS") { menuOpenedAt = 0; askNasCancel(item.type, item.tmdbId, item.title) })
                    add(MenuAction("Nie interesuje mnie") { run("„${item.title}” nie będzie już polecany") { media.hide(item.type, item.tmdbId, item.title) } })
                },
            ),
        )
    }

    fun menuForEmby(item: EmbyItem) {
        showMenu(MenuRequest(item.title, listOf(MenuAction("Otwórz w Emby") { launchEmby(embyItemId = item.id) })))
    }
}

/** Okienko z opcjami (po przytrzymaniu OK na karcie). */
@Composable
fun ActionMenu(request: MenuRequest, onDismiss: () -> Unit) {
    val first = remember { FocusRequester() }
    // Menu otwiera się, gdy OK jest jeszcze wciśnięte. Puszczenie tego OK nie może
    // „kliknąć” pierwszej opcji – przyjmujemy wybór dopiero po nowym naciśnięciu OK.
    var armed by remember(request) { mutableStateOf(false) }
    val openedAt = remember(request) { SystemClock.uptimeMillis() }
    LaunchedEffect(request) {
        delay(50)
        runCatching { first.requestFocus() }
    }
    Dialog(onDismissRequest = onDismiss) {
        Column(
            Modifier
                .onPreviewKeyEvent { event ->
                    val ok = event.key == Key.DirectionCenter || event.key == Key.Enter || event.key == Key.NumPadEnter
                    if (!ok) return@onPreviewKeyEvent false
                    if (event.type == KeyEventType.KeyDown && event.nativeKeyEvent.repeatCount == 0 && SystemClock.uptimeMillis() - openedAt > 150) {
                        armed = true
                    }
                    !armed
                }
                .width(280.dp)
                .background(Palette.Card, RoundedCornerShape(12.dp))
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(request.title, fontSize = 12.sp, fontWeight = FontWeight.Medium, color = Palette.Muted, modifier = Modifier.padding(bottom = 4.dp))
            request.actions.forEachIndexed { index, action ->
                Button(
                    onClick = {
                        if (armed) {
                            onDismiss()
                            action.action()
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .then(if (index == 0) Modifier.focusRequester(first) else Modifier),
                ) { Text(action.label, fontSize = 11.sp) }
            }
        }
    }
}

/** „dziś”, „wczoraj”, „za 3 dni”, „26 listopada” – dla dat RRRR-MM-DD z TMDB. */
private val LongDate = java.time.format.DateTimeFormatter.ofPattern("d MMMM yyyy", java.util.Locale.forLanguageTag("pl-PL"))

private fun longDate(iso: String): String =
    runCatching { LocalDate.parse(iso).format(LongDate) }.getOrDefault(iso)

/** Linijka w podglądzie filmu: „W kinach: 12 grudnia 2026 · Na VOD: 20 lutego 2027 (data z USA)”. */
fun pl.dom.launcher.media.ReleaseInfo.detailLine(): String? {
    val parts = listOfNotNull(
        cinema?.let { "W kinach: ${longDate(it)}" + if (cinemaCountry == "US") " (data z USA)" else "" },
        digital?.let { "Na VOD: ${longDate(it)}" + if (digitalCountry == "US") " (data z USA)" else "" },
    )
    return parts.takeIf { it.isNotEmpty() }?.joinToString("  ·  ")
}

/** Krótko na plakat: co nastąpi najbliżej – „W kinach 12 grudnia”, „Na VOD za 3 dni”, „Teraz w kinach”. */
fun pl.dom.launcher.media.ReleaseInfo.cardLabel(): String? {
    val today = LocalDate.now().toString()
    val usa = { c: String? -> if (c == "US") " (USA)" else "" }
    return when {
        cinema != null && cinema > today -> "W kinach ${friendlyDate(cinema)}${usa(cinemaCountry)}"
        digital != null && digital > today -> "Na VOD ${friendlyDate(digital)}${usa(digitalCountry)}"
        digital == null && cinema != null -> "Teraz w kinach"
        else -> null
    }
}

fun friendlyDate(iso: String?): String? {
    val date = iso?.let { runCatching { LocalDate.parse(it) }.getOrNull() } ?: return null
    val days = ChronoUnit.DAYS.between(LocalDate.now(), date)
    return when {
        days == 0L -> "dziś"
        days == 1L -> "jutro"
        days == -1L -> "wczoraj"
        days in 2..6 -> "za $days dni"
        else -> date.format(java.time.format.DateTimeFormatter.ofPattern("d MMMM", java.util.Locale.forLanguageTag("pl-PL")))
    }
}
