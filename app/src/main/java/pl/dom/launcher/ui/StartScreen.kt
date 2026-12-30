package pl.dom.launcher.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.activity.compose.BackHandler
import android.os.SystemClock
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.runtime.collectAsState
import pl.dom.launcher.media.nasKey
import pl.dom.launcher.LauncherApp
import kotlinx.coroutines.launch
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import kotlinx.coroutines.delay
import pl.dom.launcher.data.TvApp
import pl.dom.launcher.update.UpdateState
import pl.dom.launcher.media.Feeds
import pl.dom.launcher.media.Library
import pl.dom.launcher.media.MediaType
import pl.dom.launcher.media.TmdbImages
import androidx.compose.foundation.lazy.items

// Banery aplikacji, trochę mniejsze niż dawniej (110×62).
private val AppTileWidth = 98.dp
private val AppTileHeight = 55.dp

@Composable
fun StartScreen(
    favorites: List<TvApp>,
    onLaunch: (TvApp) -> Unit,
    onOpenAllApps: () -> Unit,
    onReorder: (List<String>) -> Unit,
    autoFocus: Boolean = false,
    allAppsFocus: FocusRequester? = null,
    onAutoFocused: () -> Unit = {},
    library: Library,
    feeds: Feeds,
    actions: MediaActions,
    updateState: UpdateState = UpdateState.Idle,
    /** Tryb gościa: same ulubione aplikacje – bez kart, „Wszystkich” i przestawiania. */
    guest: Boolean = false,
    /** Tryb podróżny: nad aplikacjami pusto, a przy „Naszym wyjeździe” ([lists]) nowe odcinki Waszych seriali. */
    travel: Boolean = false,
    lists: Boolean = !guest,
) {
    val firstApp = remember { FocusRequester() }
    // Po starcie fokus ląduje na pierwszej aplikacji, a nie w menu.
    LaunchedEffect(autoFocus, favorites.isNotEmpty()) {
        if (autoFocus && favorites.isNotEmpty()) {
            delay(150)
            runCatching { firstApp.requestFocus() }
            onAutoFocused()
        }
    }

    // Sortowanie: przytrzymanie OK na aplikacji → strzałki ◀ ▶ przesuwają ją, OK / Wstecz zapisuje.
    var moving by remember { mutableStateOf<String?>(null) }
    var movingSince by remember { mutableLongStateOf(0L) }
    var order by remember { mutableStateOf<List<TvApp>?>(null) }
    LaunchedEffect(favorites) { if (moving == null) order = null }
    val shown = order ?: favorites

    fun finishMove() {
        val current = order
        moving = null
        if (current != null && current.map { it.packageName } != favorites.map { it.packageName }) {
            onReorder(current.map { it.packageName })
        }
    }

    fun moveKey(event: KeyEvent): Boolean {
        val pkg = moving ?: return false
        val list = order ?: return false
        val delta = when (event.key) {
            Key.DirectionLeft -> -1
            Key.DirectionRight -> 1
            Key.DirectionUp, Key.DirectionDown -> {
                if (event.type == KeyEventType.KeyDown) finishMove()
                return true
            }
            else -> return false
        }
        if (event.type == KeyEventType.KeyDown) {
            val i = list.indexOfFirst { it.packageName == pkg }
            val j = i + delta
            if (i >= 0 && j in list.indices) {
                order = list.toMutableList().apply { add(j, removeAt(i)) }
            }
        }
        return true
    }

    BackHandler(enabled = moving != null) { finishMove() }

    Column(Modifier.fillMaxSize().padding(top = 12.dp)) {
      // Górna część zajmuje tylko wolne miejsce – rząd aplikacji na dole nigdy się nie spłaszcza.
      Column(Modifier.weight(1f).fillMaxWidth()) {
       if (travel) {
        val shows = if (lists) library.showsWithNewEpisodes().sortedByDescending { it.watchedAt } else emptyList()
        if (shows.isNotEmpty()) {
            HeroCards(
                "Nowe odcinki Waszych seriali", "${shows.size} do obejrzenia",
                shows.map { show ->
                    "show-${show.tmdbId}" to @Composable { big: Boolean, w: Dp, h: Dp -> FollowedShowCard(show, feeds, actions, w, h, big) }
                },
            )
        }
       } else if (!guest) {
        // Ostatnio oglądany serial na pierwszym miejscu – on dostaje dużą kartę.
        val shows = library.showsWithNewEpisodes().sortedByDescending { it.watchedAt }
        // Najwyżej 3 pozycje: jedna duża „Dalej” i dwie mniejsze obok (reszta w Serialach).
        val cards: List<Pair<String, @Composable (big: Boolean, w: Dp, h: Dp) -> Unit>> = shows.map { show ->
            "show-${show.tmdbId}" to @Composable { big: Boolean, w: Dp, h: Dp ->
                FollowedShowCard(show, feeds, actions, w, h, big)
            }
        } + feeds.embyResumeWithout(shows).map { item ->
            "emby-${item.id}" to @Composable { big: Boolean, w: Dp, h: Dp -> EmbyCard(item, actions, w, h, big) }
        }
        if (cards.isNotEmpty()) {
            val hint = when {
                cards.size > 3 && shows.isNotEmpty() -> "${shows.size} do obejrzenia · reszta w Serialach"
                shows.isNotEmpty() -> "${shows.size} do obejrzenia"
                else -> null
            }
            HeroCards("Nowe odcinki Waszych seriali", hint, cards)
        }
        if (shows.isEmpty() && feeds.embyResume.isEmpty()) {
            EmptyNote(
                feeds.problems.firstOrNull()
                    ?: "Brak nowych odcinków. Seriale obserwujesz w zakładce Seriale albo na stronie w telefonie.",
            )
        }

        ReadyRow(library, actions)
        // Reszta zostaje pusta – tu widać domek.
       } else {
        // Tryb gościa: po prawej (tam, gdzie zwykle stoi domek) – zasłony w pokoju.
        // Po lewej to, co gość zaczął w Emby (na profilu gości).
        Box(Modifier.fillMaxSize()) {
            if (feeds.embyResume.isNotEmpty()) {
                Box(Modifier.align(Alignment.CenterStart)) {
                    HeroCards(
                        "Kontynuuj", "zaczęte w Emby",
                        feeds.embyResume.map { item ->
                            "emby-${item.id}" to @Composable { big: Boolean, w: Dp, h: Dp -> EmbyCard(item, actions, w, h, big) }
                        },
                    )
                }
            }
            GuestCurtains(Modifier.align(Alignment.CenterEnd).padding(end = EdgePadding + 40.dp))
        }
       }
      }

        Box(Modifier.fillMaxWidth().padding(horizontal = EdgePadding), contentAlignment = Alignment.Center) {
            if (updateState is UpdateState.Available) {
                Text(
                    "Dostępna aktualizacja ${updateState.info.versionName} – zainstalujesz ją w panelu zębatki u góry",
                    fontSize = 10.sp,
                    color = Palette.Amber,
                )
            } else if (moving != null) {
                Text("Przesuwasz aplikację: ◀ ▶ zmienia miejsce, OK albo Wstecz zapisuje", fontSize = 10.sp, color = Palette.Amber)
            }
        }
        Spacer(Modifier.height(10.dp))

        LazyRow(
            // Tryb gościa: ulubione wyśrodkowane (w salonie od lewej, pod kartami).
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = if (guest) Arrangement.spacedBy(13.dp, Alignment.CenterHorizontally) else Arrangement.spacedBy(13.dp),
            contentPadding = PaddingValues(horizontal = EdgePadding + 6.dp, vertical = 8.dp),
        ) {
            itemsIndexed(shown, key = { _, app -> app.packageName }) { index, app ->
                val isMoving = app.packageName == moving
                AppCard(
                    app = app,
                    moving = isMoving,
                    modifier = Modifier
                        .size(AppTileWidth, AppTileHeight)
                        .then(if (index == 0) Modifier.focusRequester(firstApp) else Modifier)
                        .then(if (isMoving) Modifier.onPreviewKeyEvent(::moveKey) else Modifier),
                    onClick = {
                        when {
                            moving == null -> onLaunch(app)
                            SystemClock.uptimeMillis() - movingSince > 600 -> finishMove()
                        }
                    },
                    onLongClick = {
                        if (moving == null && !guest) {
                            order = shown
                            moving = app.packageName
                            movingSince = SystemClock.uptimeMillis()
                        }
                    },
                )
            }
            if (!guest) item(key = "all") {
                ActionCard(
                    modifier = Modifier.size(AppTileWidth, AppTileHeight).then(allAppsFocus?.let { Modifier.focusRequester(it) } ?: Modifier),
                    onClick = onOpenAllApps,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Wszystkie", fontSize = 11.sp, color = Palette.Text)
                    }
                }
            }
        }
    }
}

/** Jedna duża karta i dwie mniejsze obok. */
@Composable
private fun HeroCards(title: String, hint: String?, cards: List<Pair<String, @Composable (big: Boolean, w: Dp, h: Dp) -> Unit>>) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(Modifier.padding(start = EdgePadding + 4.dp)) { SectionTitle(title, hint) }
        Row(
            Modifier.padding(horizontal = EdgePadding + 4.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val (heroKey, hero) = cards.first()
            androidx.compose.runtime.key(heroKey) { hero(true, HeroCardWidth, HeroCardHeight) }
            val side = cards.drop(1).take(2)
            if (side.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    side.forEach { (key, card) ->
                        androidx.compose.runtime.key(key) { card(false, 128.dp, (HeroCardHeight - 12.dp) / 2) }
                    }
                }
            }
        }
    }
}

/**
 * „Gotowe do oglądania”: świeżo pobrane na NAS (7 dni) i tytuły z listy, które właśnie pojawiły się
 * w Waszym serwisie. Najwyżej 3, od najnowszego; gdy nic nowego nie ma – rzędu nie ma.
 */
@Composable
private fun ReadyRow(library: Library, actions: MediaActions) {
    val app = LauncherApp.from(androidx.compose.ui.platform.LocalContext.current)
    val fromNas by app.media.recentNas.collectAsState()
    val nasKeys = fromNas.map { nasKey(it.type, it.tmdbId) }.toSet()
    val fromServices = library.toWatch().filter { it.ready && it.isNew && nasKey(it.type, it.tmdbId) !in nasKeys }
    data class Entry(val key: String, val type: MediaType, val id: Int, val title: String, val image: String?, val badge: String, val sortAt: Long, val provider: String?)
    val all = (
        fromNas.map { m ->
            val at = app.media.nas.value[nasKey(m.type, m.tmdbId)]?.addedAt ?: 0L
            val fresh = System.currentTimeMillis() - at < 7 * 24 * 3600_000L
            Entry("nas-${m.type}-${m.tmdbId}", m.type, m.tmdbId, m.title, TmdbImages.backdrop(m.backdropPath) ?: TmdbImages.poster(m.posterPath), if (fresh) "Nowe na NAS" else "Na NAS", at, null)
        } + fromServices.map { t ->
            Entry("svc-${t.type}-${t.tmdbId}", t.type, t.tmdbId, t.title, TmdbImages.backdrop(t.backdropPath) ?: TmdbImages.poster(t.posterPath), "Nowe na ${t.provider}", t.newSince, t.provider)
        }
    ).sortedByDescending { it.sortAt }
    if (all.isEmpty()) return
    val hint = if (all.size > 3) "i ${all.size - 3} więcej" else null
    Column(Modifier.padding(top = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(Modifier.padding(start = EdgePadding + 4.dp)) { SectionTitle("Gotowe do oglądania", hint) }
        Row(
            Modifier.padding(horizontal = EdgePadding + 4.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            all.take(3).forEach { e ->
                androidx.compose.runtime.key(e.key) {
                    WideMediaCard(
                        title = e.title,
                        subtitle = if (e.type == MediaType.MOVIE) "Film" else "Serial",
                        imageUrl = e.image,
                        onClick = { actions.detail(e.type, e.id) },
                        onLongClick = { actions.detail(e.type, e.id) },
                        badge = e.badge,
                        serviceLogo = rememberServiceLogo(e.provider),
                    )
                }
            }
        }
    }
}
