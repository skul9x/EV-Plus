package com.evcs.favorites.focus

import android.app.Activity
import android.os.Bundle
import androidx.core.content.ContextCompat
import com.evcs.favorites.data.model.Station
import com.evcs.favorites.navigation.MapNavigator
import kotlinx.serialization.json.Json

/**
 * Lightweight translucent trampoline Activity launched from the Focus Mode notification's
 * "Đổi trạm" action. Satisfies Android 10–14 Background Activity Launch (BAL) restrictions
 * when `SYSTEM_ALERT_WINDOW` is denied by starting Google Maps navigation and promoting
 * `FocusModeForegroundService` from a valid foreground Activity context before finishing.
 */
class FocusModeRerouteTrampolineActivity : Activity() {

    companion object {
        private val json = Json {
            ignoreUnknownKeys = true
            isLenient = true
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val stationJson = intent?.getStringExtra(FocusModeForegroundService.EXTRA_NEW_STATION_JSON)
        if (!stationJson.isNullOrBlank()) {
            try {
                val newStation = json.decodeFromString(Station.serializer(), stationJson)
                val rerouteIntent = FocusModeForegroundService.createRerouteIntent(this, newStation)
                ContextCompat.startForegroundService(this, rerouteIntent)
                MapNavigator.navigate(
                    context = this,
                    latitude = newStation.latitude,
                    longitude = newStation.longitude,
                    stationName = newStation.name
                )
            } catch (_: Exception) {
                // Ignore malformed station payload and finish cleanly
            }
        }

        finish()
    }
}
