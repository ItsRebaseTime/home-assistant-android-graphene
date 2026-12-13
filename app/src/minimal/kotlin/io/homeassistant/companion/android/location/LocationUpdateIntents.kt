package io.homeassistant.companion.android.location

import android.content.Intent
import android.location.Location
import android.location.LocationManager
import android.os.Build
import androidx.core.content.IntentCompat

/**
 * Extracts the most recent [Location] delivered by [LocationManager] to a `PendingIntent`.
 *
 * Starting with Android 12 the platform may batch several fixes in [LocationManager.KEY_LOCATIONS],
 * in which case the newest one is returned. Otherwise the single [LocationManager.KEY_LOCATION_CHANGED]
 * extra is used.
 *
 * @return the newest location carried by the intent, or `null` if it does not carry any.
 */
fun Intent.extractLocation(): Location? {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val batch = IntentCompat.getParcelableArrayExtra(this, LocationManager.KEY_LOCATIONS, Location::class.java)
            ?.filterIsInstance<Location>()
            .orEmpty()
        batch.maxByOrNull { it.time }?.let { return it }
    }
    return IntentCompat.getParcelableExtra(this, LocationManager.KEY_LOCATION_CHANGED, Location::class.java)
}
