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
private val CurtainTimes = listOf("6:30", "7:00", "7:30", "8:00", "8:30", "9:00", "9:30", "10:00")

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

    Column(
        modifier
            .width(340.dp)
            .background(Palette.Card.copy(alpha = 0.85f), RoundedCornerShape(16.dp))
            .padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("Zasłony", fontSize = 18.sp, fontWeight = FontWeight.Medium, color = Palette.Text)
        when (coverState) {
            "open", "opening" -> {
                Text(if (coverState == "opening") "Otwierają się…" else "Są otwarte", fontSize = 11.sp, color = Palette.Soft)
                Button(onClick = { call("cover", "close_cover", cover) }) { Text("Zamknij zasłony", fontSize = 12.sp) }
            }
            "closed", "closing" -> {
                if (planOn && planTime != null) {
                    Text("Otworzą się o $planTime", fontSize = 14.sp, color = Palette.Amber)
                    Text("Tylko raz – na kolejny dzień ustawcie godzinę znowu.", fontSize = 10.sp, color = Palette.Soft)
                    OutlinedButton(onClick = { config.curtainPlan?.let { call("input_boolean", "turn_off", it) } }) {
                        Text("Odwołaj", fontSize = 12.sp)
                    }
                } else if (config.curtainTime == null || config.curtainPlan == null) {
                    Text("Są zamknięte", fontSize = 11.sp, color = Palette.Soft)
                } else {
                    Text("Otworzyć rano o…?", fontSize = 13.sp, color = Palette.Text)
                    CurtainTimes.chunked(4).forEach { line ->
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            line.forEach { t ->
                                OutlinedButton(onClick = {
                                    val (h, m) = t.split(':')
                                    val time = "%02d:%s:00".format(h.toInt(), m)
                                    call("input_datetime", "set_datetime", config.curtainTime, JSONObject().put("time", time))
                                    call("input_boolean", "turn_on", config.curtainPlan)
                                }) { Text(t, fontSize = 12.sp) }
                            }
                        }
                    }
                }
            }
            null, "unavailable", "unknown" -> Text("Zasłony są teraz niedostępne", fontSize = 11.sp, color = Palette.Soft)
            else -> {
                // Np. zatrzymane w połowie – można je domknąć.
                Text("Częściowo otwarte", fontSize = 11.sp, color = Palette.Soft)
                Button(onClick = { call("cover", "close_cover", cover) }) { Text("Zamknij zasłony", fontSize = 12.sp) }
            }
        }
        note?.let { Text(it, fontSize = 10.sp, color = Palette.Amber) }
    }
}
