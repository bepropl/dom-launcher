package pl.dom.launcher

import android.app.Application
import android.content.Context
import pl.dom.launcher.data.AppsRepository
import pl.dom.launcher.data.SecretStore
import pl.dom.launcher.data.SettingsRepository
import pl.dom.launcher.update.Updater
import pl.dom.launcher.media.MediaRepository
import pl.dom.launcher.ha.HomeAssistant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Wspólne obiekty dla całej aplikacji: ustawienia, zaszyfrowane klucze i lista aplikacji. */
class LauncherApp : Application() {
    lateinit var settings: SettingsRepository
        private set
    lateinit var secrets: SecretStore
        private set
    lateinit var apps: AppsRepository
        private set
    lateinit var updater: Updater
        private set
    lateinit var media: MediaRepository
        private set
    lateinit var ha: HomeAssistant
        private set
    lateinit var travel: pl.dom.launcher.data.Travel
        private set

    /** Zadania w tle niezależne od ekranu (np. odświeżenie po zmianach z telefonu). */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onCreate() {
        super.onCreate()
        // Awarie trafiają do dziennika problemów (widać go na stronie w telefonie).
        pl.dom.launcher.util.ErrorLog.init(this)
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { pl.dom.launcher.util.ErrorLog.add("Awaria launchera", pl.dom.launcher.util.ErrorLog.crashText(error)) }
            previous?.uncaughtException(thread, error)
        }
        settings = SettingsRepository(this)
        secrets = SecretStore(this)
        apps = AppsRepository(this)
        updater = Updater(this)
        media = MediaRepository(this, settings, secrets, apps)
        travel = pl.dom.launcher.data.Travel(settings, secrets, media)
        ha = HomeAssistant(settings, secrets, scope).also { it.start() }
        scope.launch { runCatching { travel.clean() } }
        // Tryb gościa musi być znany także wtedy, gdy ekran Doma nie jest otwarty (dymki z powiadomieniami).
        scope.launch { settings.flow.collect { pl.dom.launcher.ui.GuestMode.apply(it) } }
        scope.launch { media.followOwner() }
        media.onNews = { title, message ->
            ha.show(pl.dom.launcher.ha.HaNotification(title = title, message = message, seconds = 12))
        }
    }

    companion object {
        fun from(context: Context): LauncherApp = context.applicationContext as LauncherApp
    }
}
