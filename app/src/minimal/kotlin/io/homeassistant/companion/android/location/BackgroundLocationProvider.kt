package io.homeassistant.companion.android.location

import android.location.LocationManager
import android.os.Build
import io.homeassistant.companion.android.common.util.SdkVersion

/**
 * Picks the provider used for the low-power background "heartbeat" request.
 *
 * Network based fixes are the cheapest, then the platform fused provider (Android 12+, a system
 * component and not Google Play Services), and finally GPS as a last resort. The passive provider
 * is never returned here because it is always registered separately and never wakes the radios.
 *
 * @param availableProviders names returned by [LocationManager.getAllProviders]
 * @return the provider to use or `null` if no active provider exists on the device
 */
fun selectBackgroundProvider(
    availableProviders: Collection<String>,
    isFusedSupported: Boolean = SdkVersion.isAtLeast(Build.VERSION_CODES.S),
): String? {
    val candidates = buildList {
        add(LocationManager.NETWORK_PROVIDER)
        if (isFusedSupported) add(FUSED_PROVIDER_NAME)
        add(LocationManager.GPS_PROVIDER)
    }
    return candidates.firstOrNull { it in availableProviders }
}

/** Value of `LocationManager.FUSED_PROVIDER`, duplicated so it can be referenced below API 31. */
private const val FUSED_PROVIDER_NAME = "fused"
