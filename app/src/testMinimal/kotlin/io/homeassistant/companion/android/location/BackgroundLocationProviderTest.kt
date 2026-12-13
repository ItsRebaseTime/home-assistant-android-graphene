package io.homeassistant.companion.android.location

import android.location.LocationManager
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class BackgroundLocationProviderTest {

    @Test
    fun `Given network provider available then it is preferred`() {
        val providers = listOf(
            LocationManager.PASSIVE_PROVIDER,
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER,
            "fused",
        )

        assertEquals(LocationManager.NETWORK_PROVIDER, selectBackgroundProvider(providers, isFusedSupported = true))
    }

    @Test
    fun `Given no network provider and fused supported then fused is used`() {
        val providers = listOf(LocationManager.PASSIVE_PROVIDER, LocationManager.GPS_PROVIDER, "fused")

        assertEquals("fused", selectBackgroundProvider(providers, isFusedSupported = true))
    }

    @Test
    fun `Given fused not supported then fused is ignored and GPS is used`() {
        val providers = listOf(LocationManager.PASSIVE_PROVIDER, LocationManager.GPS_PROVIDER, "fused")

        assertEquals(LocationManager.GPS_PROVIDER, selectBackgroundProvider(providers, isFusedSupported = false))
    }

    @Test
    fun `Given only passive provider then no background provider is selected`() {
        assertNull(selectBackgroundProvider(listOf(LocationManager.PASSIVE_PROVIDER), isFusedSupported = true))
    }
}
