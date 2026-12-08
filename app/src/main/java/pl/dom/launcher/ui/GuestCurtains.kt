package pl.dom.launcher.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.Surface
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Button
import androidx.tv.material3.OutlinedButton
import androidx.tv.material3.Text
import org.json.JSONObject
import pl.dom.launcher.LauncherApp

/** Godziny do wyboru przy „Otworzyć rano o…?”. */
private val CurtainTimes = (12..24).map { half -> "${half / 2}:${if (half % 2 == 0) "00" else "30"}" } // 6:00 … 12:00 co pół godziny

/**
 * Tryb gościa: kafelek „Zasłony” (po prawej, w miejscu domku).
 * Otwarte → „Zamknij zasłony”. Zamknięte → „Otworzyć rano o…?” – godzinę zapisuje w HA
 * (input_datetime + input_boolean), a otwiera automatyzacja w HA, raz.
 */
@Composable
fun GuestCurtains(modifier: Modifier = Modifier) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val app = remember { LauncherApp.from(context) }
    val settings by app.settings.flow.collectAsStateWithLifecycle(initialValue = null)
    val states by app.ha.states.collectAsStateWithLifecycle()
    val config = settings?.ha ?: return
    val cover = config.curtainCover ?: return
    val coverState = states[cover]?.state
    val planOn = config.curtainPlan?.let { states[it]?.state == "on" } == true
    val planTime = config.curtainTime?.let { states[it]?.state }?.take(5)?.removePrefix("0")
    var note by remember { mutableStateOf<String?>(null) }

    fun call(domain: String, service: String, entity: String, data: JSONObject? = null) {
        if (!app.ha.callService(domain, service, entity, data)) note = "Brak połączenia z Home Assistantem"
    }

    var index by remember { mutableStateOf(CurtainTimes.indexOf("7:30")) }
    var editing by remember { mutableStateOf(false) }

    Column(
        modifier
            .width(340.dp)
            .background(Palette.Card.copy(alpha = 0.85f), RoundedCornerShape(16.dp))
            .padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        when (coverState) {
            "open", "opening" -> {
                Text(if (coverState == "opening") "Zasłony się otwierają…" else "Zasłony są otwarte", fontSize = 14.sp, color = Palette.Text)
                Button(onClick = { call("cover", "close_cover", cover) }) { Text("Zamknij teraz", fontSize = 12.sp) }
            }
            "closed", "closing" -> {
                val canPlan = config.curtainTime != null && config.curtainPlan != null
                if (planOn && planTime != null) {
                    Text("Zasłony otworzą się o $planTime", fontSize = 14.sp, color = Palette.Amber)
                    Text("Tylko raz – na kolejny dzień ustawcie godzinę znowu.", fontSize = 10.sp, color = Palette.Soft)
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedButton(onClick = { config.curtainPlan?.let { call("input_boolean", "turn_off", it) } }) { Text("Odwołaj", fontSize = 12.sp) }
                        OutlinedButton(onClick = { call("cover", "open_cover", cover) }) { Text("Otwórz teraz", fontSize = 12.sp) }
                    }
                } else if (!canPlan) {
                    Text(if (coverState == "closing") "Zasłony się zamykają…" else "Zasłony są zamknięte", fontSize = 14.sp, color = Palette.Text)
                    Button(onClick = { call("cover", "open_cover", cover) }) { Text("Otwórz teraz", fontSize = 12.sp) }
                } else {
                    Text("O której rano otworzyć zasłony?", fontSize = 14.sp, color = Palette.Text)
                    // OK na godzinie włącza zmianę; wtedy góra/dół zmienia godzinę, OK albo Wstecz kończy.
                    Text("▲", fontSize = 12.sp, color = if (editing) Palette.Amber else Color.Transparent)
                    Surface(
                        onClick = { editing = !editing },
                        modifier = Modifier
                            .width(150.dp)
                            .onFocusChanged { if (!it.isFocused) editing = false }
                            .onPreviewKeyEvent { e ->
                                if (!editing) return@onPreviewKeyEvent false
                                when (e.key) {
                                    Key.DirectionUp -> { if (e.type == KeyEventType.KeyDown) index = (index - 1).coerceAtLeast(0); true }
                                    Key.DirectionDown -> { if (e.type == KeyEventType.KeyDown) index = (index + 1).coerceAtMost(CurtainTimes.lastIndex); true }
                                    Key.DirectionLeft, Key.DirectionRight -> true
                                    Key.Back, Key.Escape -> { if (e.type == KeyEventType.KeyUp) editing = false; true }
                                    else -> false
                                }
                            },
                        shape = ClickableSurfaceDefaults.shape(shape = RoundedCornerShape(12.dp)),
                        colors = ClickableSurfaceDefaults.colors(
                            containerColor = Color.Black.copy(alpha = 0.25f),
                            contentColor = Palette.Text,
                            focusedContainerColor = if (editing) Palette.Amber else Palette.Text,
                            focusedContentColor = if (editing) Palette.OnAmber else Palette.Bg,
                        ),
                        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.05f),
                    ) {
                        Box(Modifier.fillMaxWidth().padding(vertical = 10.dp), contentAlignment = Alignment.Center) {
                            Text(CurtainTimes[index], fontSize = 26.sp, fontWeight = FontWeight.Medium)
                        }
                    }
                    Text("▼", fontSize = 12.sp, color = if (editing) Palette.Amber else Color.Transparent)
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(onClick = {
                            val (h, m) = CurtainTimes[index].split(':')
                            val time = "%02d:%s:00".format(h.toInt(), m)
                            call("input_datetime", "set_datetime", config.curtainTime, JSONObject().put("time", time))
                            call("input_boolean", "turn_on", config.curtainPlan)
                        }) { Text("Ustaw", fontSize = 12.sp) }
                        OutlinedButton(onClick = { call("cover", "open_cover", cover) }) { Text("Otwórz teraz", fontSize = 12.sp) }
                    }
                }
            }
            null, "unavailable", "unknown" -> Text("Zasłony są teraz niedostępne", fontSize = 12.sp, color = Palette.Soft)
            else -> {
                // Np. zatrzymane w połowie – można je domknąć.
                Text("Zasłony są częściowo otwarte", fontSize = 14.sp, color = Palette.Text)
                Button(onClick = { call("cover", "close_cover", cover) }) { Text("Zamknij teraz", fontSize = 12.sp) }
            }
        }
        note?.let { Text(it, fontSize = 10.sp, color = Palette.Amber) }
    }
}
