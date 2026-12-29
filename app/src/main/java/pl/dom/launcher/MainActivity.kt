package pl.dom.launcher

import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import pl.dom.launcher.service.Interaction
import pl.dom.launcher.service.AppVisibility
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import pl.dom.launcher.data.LauncherSettings
import pl.dom.launcher.ui.GuestMode
import pl.dom.launcher.ui.LauncherScreen
import pl.dom.launcher.ui.LauncherTheme

class MainActivity : ComponentActivity() {

    /** Zwiększany przy każdym „Home”, żeby ekran wrócił na zakładkę Start. */
    private val goHome = MutableStateFlow(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            LauncherTheme {
                // Najpierw ustawienia i zapisane listy: inaczej na telewizorze gościa mignąłby zwykły ekran główny.
                val app = LauncherApp.from(this)
                val first by produceState<LauncherSettings?>(null) {
                    val s = app.settings.current()
                    GuestMode.on.value = s.guestMode
                    runCatching { app.media.restore() }
                    value = s
                }
                first?.let { LauncherScreen(goHomeSignal = goHome, initial = it) }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // Home, ikona aplikacji albo Button Mapper: zawsze wracamy na ekran Start.
        if (intent.action == Intent.ACTION_MAIN || intent.getBooleanExtra(EXTRA_GO_HOME, false)) {
            goHome.value++
        }
    }

    override fun onResume() {
        super.onResume()
        AppVisibility.launcherVisible = true
        // Gdy na ekranie jest Dom, wygaszacz telewizora się nie włącza – mamy własny, bezpieczny dla OLED.
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        Interaction.touch()
        // Odświeżamy listę aplikacji przy każdym powrocie (np. po instalacji nowej).
        val app = LauncherApp.from(this)
        lifecycleScope.launch { app.apps.refresh() }
        lifecycleScope.launch { app.updater.checkIfDue() }
        lifecycleScope.launch { app.media.refreshIfDue() }
    }

    override fun onPause() {
        AppVisibility.launcherVisible = false
        super.onPause()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode in OK_KEYS) {
            if (event.action == KeyEvent.ACTION_DOWN) pl.dom.launcher.service.OkGuard.held = true
            if (pl.dom.launcher.service.OkGuard.swallow) {
                if (event.action == KeyEvent.ACTION_UP) {
                    pl.dom.launcher.service.OkGuard.swallow = false
                    pl.dom.launcher.service.OkGuard.held = false
                }
                return true
            }
            if (event.action == KeyEvent.ACTION_UP) pl.dom.launcher.service.OkGuard.held = false
        }
        // Dymek z powiadomieniem: Wstecz albo OK go zamyka (i nic więcej nie robi).
        if (pl.dom.launcher.ui.PopupState.visible.value && event.keyCode in DISMISS_KEYS) {
            if (event.action == KeyEvent.ACTION_UP) pl.dom.launcher.ui.PopupState.visible.value = false
            Interaction.touch()
            return true
        }
        if (Interaction.idle.value) {
            // Pierwsze wciśnięcie tylko budzi ekran z trybu spoczynku.
            if (event.action == KeyEvent.ACTION_UP) Interaction.touch()
            return true
        }
        Interaction.touch()
        return super.dispatchKeyEvent(event)
    }

    companion object {
        private val OK_KEYS = setOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER)
        private val DISMISS_KEYS = setOf(
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
        )

        const val EXTRA_GO_HOME = "pl.dom.launcher.GO_HOME"
    }
}
