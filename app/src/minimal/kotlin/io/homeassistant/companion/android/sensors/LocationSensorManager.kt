package io.homeassistant.companion.android.sensors

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.Intent
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import androidx.core.content.getSystemService
import androidx.core.location.LocationListenerCompat
import androidx.core.location.LocationManagerCompat
import androidx.core.location.LocationRequestCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.timoptr.mdiicons.Mdi
import io.github.timoptr.mdiicons.generated.CrosshairsGps
import io.github.timoptr.mdiicons.generated.MapMarkerMultiple
import io.github.timoptr.mdiicons.generated.MapMarkerRadius
import io.github.timoptr.mdiicons.generated.Timer
import io.homeassistant.companion.android.common.R as commonR
import io.homeassistant.companion.android.common.bluetooth.BluetoothUtils
import io.homeassistant.companion.android.common.data.integration.UpdateLocation
import io.homeassistant.companion.android.common.data.prefs.PrefsRepository
import io.homeassistant.companion.android.common.data.servers.ServerManager
import io.homeassistant.companion.android.common.notifications.DeviceCommandData
import io.homeassistant.companion.android.common.sensors.ProvidesSensor
import io.homeassistant.companion.android.common.sensors.SensorManager
import io.homeassistant.companion.android.common.sensors.SensorManager.BasicSensor.Setting
import io.homeassistant.companion.android.common.sensors.SensorReceiverBase
import io.homeassistant.companion.android.common.sensors.SensorRepository
import io.homeassistant.companion.android.common.util.SdkVersion
import io.homeassistant.companion.android.database.location.LocationHistoryDao
import io.homeassistant.companion.android.database.location.LocationHistoryItem
import io.homeassistant.companion.android.database.location.LocationHistoryItemResult
import io.homeassistant.companion.android.database.location.LocationHistoryItemTrigger
import io.homeassistant.companion.android.database.sensor.Attribute
import io.homeassistant.companion.android.database.sensor.toSensorWithAttributes
import io.homeassistant.companion.android.location.HighAccuracyLocationService
import io.homeassistant.companion.android.location.extractLocation
import io.homeassistant.companion.android.location.selectBackgroundProvider
import io.homeassistant.companion.android.notifications.MessagingManager
import io.homeassistant.companion.android.sensors.LocationSensorManager.Companion.ACTION_REQUEST_ACCURATE_LOCATION_UPDATE
import io.homeassistant.companion.android.util.sensitive
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Location sensors for the `minimal` flavor, built only on the platform [LocationManager] (no Google
 * Play Services).
 *
 * Differences with the `full` flavor, all aimed at keeping battery usage as low as possible:
 * - Background tracking is a passive listener plus a single, slow, distance filtered request.
 * - There is no on-device geofencing: the Home Assistant server derives zones from the reported
 *   coordinates, so the zone sensor, `zone_entered`/`zone_exited` events and "zone only" reporting
 *   are not available.
 */
@Singleton
class LocationSensorManager @Inject constructor(
    @ApplicationContext override val applicationContext: Context,
    override val sensorRepository: SensorRepository,
    override val serverManager: ServerManager,
    private val prefsRepository: PrefsRepository,
    private val locationHistoryDao: LocationHistoryDao,
) : SensorManager {

    companion object {
        private const val SETTING_ACCURACY = "location_minimum_accuracy"
        private const val SETTING_ACCURATE_UPDATE_TIME = "location_minimum_time_updates"
        private const val SETTING_INCLUDE_SENSOR_UPDATE = "location_include_sensor_update"
        private const val SETTING_HIGH_ACCURACY_MODE = "location_ham_enabled"
        private const val SETTING_HIGH_ACCURACY_MODE_UPDATE_INTERVAL = "location_ham_update_interval"
        private const val SETTING_HIGH_ACCURACY_MODE_BLUETOOTH_DEVICES = "location_ham_only_bt_dev"

        const val MINIMUM_ACCURACY = 200
        private const val DEFAULT_MINIMUM_ACCURACY = 200
        private const val DEFAULT_UPDATE_INTERVAL_HA_SECONDS = 5
        private const val MINIMUM_UPDATE_INTERVAL_HA_SECONDS = 5

        /** Time between two background fixes, long on purpose to save battery. */
        private const val BACKGROUND_LOCATION_INTERVAL_MILLIS: Long = 5 * 60 * 1000L

        /** The device must have moved at least this far before a background fix is delivered. */
        private const val BACKGROUND_LOCATION_MIN_DISTANCE_METERS = 100f

        private const val PASSIVE_LOCATION_INTERVAL_MILLIS: Long = 30 * 1000L
        private const val DEFAULT_ACCURATE_UPDATE_TIME_MILLIS = 60000
        private const val ACCURATE_LOCATION_INTERVAL_MILLIS = 10000L
        private const val ACCURATE_LOCATION_MIN_INTERVAL_MILLIS = 5000L
        private const val ACCURATE_LOCATION_MAX_RETRIES = 5
        private const val ACCURATE_LOCATION_TIMEOUT_MILLIS = 60 * 1000L
        private const val ACCURATE_LOCATION_WAKE_LOCK_MILLIS = 10 * 60 * 1000L

        private val BLUETOOTH_SETTLE_DELAY = 5.seconds
        private val BLUETOOTH_CONNECTION_ACTIONS = setOf(
            "android.bluetooth.device.action.ACL_CONNECTED",
            "android.bluetooth.device.action.ACL_DISCONNECTED",
        )

        private const val HISTORY_DURATION = 60 * 60 * 48 * 1000L // 60(s) * 60(m) * 48(h) to millis

        const val ACTION_REQUEST_LOCATION_UPDATES =
            "io.homeassistant.companion.android.background.REQUEST_UPDATES"
        const val ACTION_REQUEST_ACCURATE_LOCATION_UPDATE =
            "io.homeassistant.companion.android.background.REQUEST_ACCURATE_UPDATE"
        const val ACTION_PROCESS_LOCATION =
            "io.homeassistant.companion.android.background.PROCESS_UPDATES"
        const val ACTION_PROCESS_HIGH_ACCURACY_LOCATION =
            "io.homeassistant.companion.android.background.PROCESS_HIGH_ACCURACY_UPDATES"
        const val ACTION_PROCESS_GEO =
            "io.homeassistant.companion.android.background.PROCESS_GEOFENCE"
        const val ACTION_FORCE_HIGH_ACCURACY =
            "io.homeassistant.companion.android.background.FORCE_HIGH_ACCURACY"

        @ProvidesSensor
        val backgroundLocation = SensorManager.BasicSensor(
            "location_background",
            "",
            commonR.string.basic_sensor_name_location_background,
            commonR.string.sensor_description_location_background,
            Mdi.MapMarkerMultiple,
            updateType = SensorManager.BasicSensor.UpdateType.LOCATION,
            settings = listOf(
                Setting.Number(SETTING_ACCURACY, DEFAULT_MINIMUM_ACCURACY),
                Setting.Toggle(SETTING_HIGH_ACCURACY_MODE, default = false),
                Setting.Number(SETTING_HIGH_ACCURACY_MODE_UPDATE_INTERVAL, DEFAULT_UPDATE_INTERVAL_HA_SECONDS),
                Setting.BluetoothDevices(SETTING_HIGH_ACCURACY_MODE_BLUETOOTH_DEVICES),
            ),
        )

        /** Not offered in the minimal flavor (no on-device geofencing), only kept so shared code compiles. */
        @ProvidesSensor
        val zoneLocation = SensorManager.BasicSensor(
            "zone_background",
            "",
            commonR.string.basic_sensor_name_location_zone,
            commonR.string.sensor_description_location_zone,
            Mdi.MapMarkerRadius,
            updateType = SensorManager.BasicSensor.UpdateType.LOCATION,
        )

        @ProvidesSensor
        val singleAccurateLocation = SensorManager.BasicSensor(
            "accurate_location",
            "",
            commonR.string.basic_sensor_name_location_accurate,
            commonR.string.sensor_description_location_accurate,
            Mdi.CrosshairsGps,
            updateType = SensorManager.BasicSensor.UpdateType.LOCATION,
            settings = listOf(
                Setting.Number(SETTING_ACCURACY, DEFAULT_MINIMUM_ACCURACY),
                Setting.Number(SETTING_ACCURATE_UPDATE_TIME, DEFAULT_ACCURATE_UPDATE_TIME_MILLIS),
                Setting.Toggle(SETTING_INCLUDE_SENSOR_UPDATE, default = false),
            ),
        )

        @ProvidesSensor
        val highAccuracyMode = SensorManager.BasicSensor(
            "high_accuracy_mode",
            "binary_sensor",
            commonR.string.basic_sensor_name_high_accuracy_mode,
            commonR.string.sensor_description_high_accuracy_mode,
            Mdi.CrosshairsGps,
            entityCategory = SensorManager.ENTITY_CATEGORY_DIAGNOSTIC,
            updateType = SensorManager.BasicSensor.UpdateType.INTENT,
        )

        @ProvidesSensor
        val highAccuracyUpdateInterval = SensorManager.BasicSensor(
            "high_accuracy_update_interval",
            "sensor",
            commonR.string.basic_sensor_name_high_accuracy_interval,
            commonR.string.sensor_description_high_accuracy_interval,
            Mdi.Timer,
            unitOfMeasurement = "seconds",
            entityCategory = SensorManager.ENTITY_CATEGORY_DIAGNOSTIC,
            updateType = SensorManager.BasicSensor.UpdateType.INTENT,
        )

        private var isBackgroundLocationSetup = false
        private val isAccurateRequestRunning = AtomicBoolean(false)

        private val handledFixes = ConcurrentHashMap<Int, String>()
        private var lastLocationSend = mutableMapOf<Int, Long>()
        private var lastUpdateLocation = mutableMapOf<Int, String?>()

        private var lastHighAccuracyMode = false
        private var lastHighAccuracyUpdateInterval = DEFAULT_UPDATE_INTERVAL_HA_SECONDS
        private var forceHighAccuracyModeOn = false
        private var forceHighAccuracyModeOff = false
        private var highAccuracyModeEnabled = false

        enum class LocationUpdateTrigger {
            HIGH_ACCURACY_LOCATION,
            BACKGROUND_LOCATION,
            SINGLE_ACCURATE_LOCATION,
        }

        /**
         * Builds an explicit-component [Intent] addressed to [LocationSensorReceiver] that triggers a
         * single accurate location update via [ACTION_REQUEST_ACCURATE_LOCATION_UPDATE].
         */
        fun createRequestAccurateLocationUpdateIntent(context: Context): Intent = Intent(
            context,
            LocationSensorReceiver::class.java,
        ).apply {
            action = ACTION_REQUEST_ACCURATE_LOCATION_UPDATE
        }

        suspend fun SensorRepository.setHighAccuracyModeSetting(enabled: Boolean) {
            updateSettingValue(
                backgroundLocation.id,
                SETTING_HIGH_ACCURACY_MODE,
                enabled.toString(),
            )
        }

        suspend fun SensorRepository.setHighAccuracyModeIntervalSetting(updateInterval: Int) {
            updateSettingValue(
                backgroundLocation.id,
                SETTING_HIGH_ACCURACY_MODE_UPDATE_INTERVAL,
                updateInterval.toString(),
            )
        }
    }

    private val ioScope: CoroutineScope = CoroutineScope(Dispatchers.IO + Job())

    private val locationManager: LocationManager?
        get() = applicationContext.getSystemService()

    fun onReceive(intent: Intent) {
        sensorWorkerScope.launch {
            when (intent.action) {
                Intent.ACTION_BOOT_COMPLETED,
                ACTION_REQUEST_LOCATION_UPDATES,
                -> refreshLocationTrackingSetup()

                ACTION_PROCESS_LOCATION,
                ACTION_PROCESS_HIGH_ACCURACY_LOCATION,
                -> handleLocationUpdate(intent)

                // Geofencing is not supported in the minimal flavor, nothing to process.
                ACTION_PROCESS_GEO -> Timber.d("Ignoring geofence action, not supported in minimal flavor")

                ACTION_REQUEST_ACCURATE_LOCATION_UPDATE -> requestSingleAccurateLocation()
                ACTION_FORCE_HIGH_ACCURACY -> handleForceHighAccuracy(intent)
                else -> Timber.w("Unknown intent action: ${intent.action}!")
            }
        }
    }

    private suspend fun handleForceHighAccuracy(intent: Intent) {
        when (val command = intent.extras?.getString("command")) {
            DeviceCommandData.TURN_ON, DeviceCommandData.TURN_OFF, MessagingManager.FORCE_ON -> {
                val turnOn = command != DeviceCommandData.TURN_OFF
                Timber.d("Forcing of high accuracy mode ${if (turnOn) "enabled" else "disabled"}")
                forceHighAccuracyModeOn = turnOn
                forceHighAccuracyModeOff = false
                sensorRepository.setHighAccuracyModeSetting(turnOn)
                setupBackgroundLocation()
            }

            MessagingManager.FORCE_OFF -> {
                Timber.d("High accuracy mode forced off")
                forceHighAccuracyModeOn = false
                forceHighAccuracyModeOff = true
                setupBackgroundLocation()
            }

            MessagingManager.HIGH_ACCURACY_SET_UPDATE_INTERVAL -> {
                if (lastHighAccuracyMode) {
                    restartHighAccuracyService(getHighAccuracyModeIntervalSetting())
                }
            }
        }
    }

    private suspend fun getHighAccuracyModeIntervalSetting(): Int {
        val sensorSettings = sensorRepository.getSettings(backgroundLocation.id)
        return sensorSettings.firstOrNull {
            it.name == SETTING_HIGH_ACCURACY_MODE_UPDATE_INTERVAL
        }?.value?.toIntOrNull()
            ?: DEFAULT_UPDATE_INTERVAL_HA_SECONDS
    }

    /** Starts, stops or restarts background location updates to match the current settings and permissions. */
    private suspend fun refreshLocationTrackingSetup() {
        if (!checkPermission(backgroundLocation.id)) {
            Timber.w("Not starting location reporting because of permissions.")
            return
        }

        try {
            if (!isEnabled(backgroundLocation)) {
                if (isBackgroundLocationSetup) {
                    removeBackgroundUpdateRequests()
                    stopHighAccuracyService()
                    isBackgroundLocationSetup = false
                }
            } else {
                // Registration state is lost with the process; re-registering the same PendingIntent replaces it.
                setupBackgroundLocation(true)
            }
        } catch (e: Exception) {
            Timber.e(e, "Issue setting up location tracking")
        }
    }

    private suspend fun setupBackgroundLocation(backgroundEnabled: Boolean? = null) {
        val isBackgroundEnabled = backgroundEnabled ?: isEnabled(backgroundLocation)
        if (!isBackgroundEnabled) return

        val updateIntervalHighAccuracySeconds = getHighAccuracyModeUpdateInterval()
        highAccuracyModeEnabled = getHighAccuracyModeState()

        if (!isBackgroundLocationSetup) {
            isBackgroundLocationSetup = true
            if (highAccuracyModeEnabled) {
                startHighAccuracyService(updateIntervalHighAccuracySeconds)
            } else {
                requestLocationUpdates()
            }
        } else if (highAccuracyModeEnabled != lastHighAccuracyMode ||
            updateIntervalHighAccuracySeconds != lastHighAccuracyUpdateInterval
        ) {
            if (highAccuracyModeEnabled) {
                Timber.d("High accuracy mode parameters changed. Enable high accuracy mode.")
                if (updateIntervalHighAccuracySeconds != lastHighAccuracyUpdateInterval) {
                    restartHighAccuracyService(updateIntervalHighAccuracySeconds)
                } else {
                    removeBackgroundUpdateRequests()
                    startHighAccuracyService(updateIntervalHighAccuracySeconds)
                }
            } else {
                Timber.d("High accuracy mode parameters changed. Disable high accuracy mode.")
                stopHighAccuracyService()
                requestLocationUpdates()
            }
        }

        val highAccuracyModeSettingEnabled = getHighAccuracyModeSetting()
        enableDisableSetting(
            backgroundLocation,
            SETTING_HIGH_ACCURACY_MODE_UPDATE_INTERVAL,
            highAccuracyModeSettingEnabled,
        )
        enableDisableSetting(
            backgroundLocation,
            SETTING_HIGH_ACCURACY_MODE_BLUETOOTH_DEVICES,
            highAccuracyModeSettingEnabled,
        )

        lastHighAccuracyMode = highAccuracyModeEnabled
        lastHighAccuracyUpdateInterval = updateIntervalHighAccuracySeconds
    }

    private suspend fun restartHighAccuracyService(intervalInSeconds: Int) {
        onSensorUpdated(
            highAccuracyUpdateInterval,
            intervalInSeconds,
            highAccuracyUpdateInterval.statelessIcon,
            emptyMap(),
        )
        SensorReceiver.updateAllSensors(applicationContext)
        HighAccuracyLocationService.restartService(applicationContext, intervalInSeconds)
    }

    private suspend fun startHighAccuracyService(intervalInSeconds: Int) {
        onSensorUpdated(
            highAccuracyMode,
            true,
            highAccuracyMode.statelessIcon,
            emptyMap(),
        )
        onSensorUpdated(
            highAccuracyUpdateInterval,
            intervalInSeconds,
            highAccuracyUpdateInterval.statelessIcon,
            emptyMap(),
        )
        SensorReceiver.updateAllSensors(applicationContext)
        HighAccuracyLocationService.startService(applicationContext, intervalInSeconds)
    }

    private suspend fun stopHighAccuracyService() {
        onSensorUpdated(
            highAccuracyMode,
            false,
            highAccuracyMode.statelessIcon,
            emptyMap(),
        )
        SensorReceiver.updateAllSensors(applicationContext)
        HighAccuracyLocationService.stopService(applicationContext)
    }

    private suspend fun getHighAccuracyModeUpdateInterval(): Int {
        var updateIntervalHighAccuracySecondsInt =
            getNumberSetting(backgroundLocation, SETTING_HIGH_ACCURACY_MODE_UPDATE_INTERVAL)
        if (updateIntervalHighAccuracySecondsInt < MINIMUM_UPDATE_INTERVAL_HA_SECONDS) {
            updateIntervalHighAccuracySecondsInt = DEFAULT_UPDATE_INTERVAL_HA_SECONDS

            sensorRepository.setHighAccuracyModeIntervalSetting(updateIntervalHighAccuracySecondsInt)
        }
        return updateIntervalHighAccuracySecondsInt
    }

    private suspend fun getHighAccuracyModeState(): Boolean {
        if (!getHighAccuracyModeSetting()) return false

        val shouldEnableHighAccuracyMode = shouldEnableHighAccuracyMode()

        // As soon as the high accuracy mode should be enabled, disable the force_on of high accuracy mode!
        if (shouldEnableHighAccuracyMode && forceHighAccuracyModeOn) {
            Timber.d("Forcing of high accuracy mode disabled, because high accuracy mode had to be enabled anyway.")
            forceHighAccuracyModeOn = false
        }

        // As soon as the high accuracy mode shouldn't be enabled, disable the force_off of high accuracy mode!
        if (!shouldEnableHighAccuracyMode && forceHighAccuracyModeOff) {
            Timber.d(
                "Forcing off of high accuracy mode disabled, because high accuracy mode had to be disabled anyway.",
            )
            forceHighAccuracyModeOff = false
        }

        return when {
            forceHighAccuracyModeOn -> true
            forceHighAccuracyModeOff -> false
            else -> shouldEnableHighAccuracyMode
        }
    }

    /**
     * High accuracy mode is only active while one of the configured Bluetooth devices is connected.
     * Without any configured device it is always active (once enabled in the settings).
     */
    private suspend fun shouldEnableHighAccuracyMode(): Boolean {
        val bluetoothDevicesSetting = getSetting(backgroundLocation, SETTING_HIGH_ACCURACY_MODE_BLUETOOTH_DEVICES)
        val configuredDevices = bluetoothDevicesSetting
            .split(", ")
            .mapNotNull { it.trim().ifBlank { null } }
            .toMutableList()

        if (configuredDevices.isEmpty()) return true

        val bluetoothDevices = BluetoothUtils.getBluetoothDevices(applicationContext)

        // If any of the stored devices aren't a Bluetooth device address, try to match them to a device
        var updatedBtDeviceNames = false
        configuredDevices.filter { !BluetoothAdapter.checkBluetoothAddress(it) }.forEach {
            val foundDevices = bluetoothDevices.filter { btDevice -> btDevice.name == it }
            if (foundDevices.isNotEmpty()) {
                configuredDevices.remove(it)
                foundDevices.forEach { btDevice ->
                    if (!configuredDevices.contains(btDevice.address)) {
                        configuredDevices.add(btDevice.address)
                    }
                }
                updatedBtDeviceNames = true
            }
        }
        if (updatedBtDeviceNames) {
            sensorRepository.updateSettingValue(
                backgroundLocation.id,
                SETTING_HIGH_ACCURACY_MODE_BLUETOOTH_DEVICES,
                configuredDevices.joinToString().replace("[", "").replace("]", ""),
            )
        }

        return bluetoothDevices.any { it.connected && configuredDevices.contains(it.address) }
    }

    private suspend fun getHighAccuracyModeSetting(): Boolean {
        return getToggleSetting(backgroundLocation, SETTING_HIGH_ACCURACY_MODE)
    }

    private fun removeBackgroundUpdateRequests() {
        Timber.d("Removing background location requests.")
        try {
            locationManager?.removeUpdates(getLocationUpdateIntent())
        } catch (e: SecurityException) {
            Timber.w(e, "Unable to remove background location requests")
        }
    }

    /**
     * Registers the low power background tracking:
     * - the passive provider, which costs nothing as it only reports fixes requested by other apps,
     * - one slow, distance filtered request on the cheapest provider so updates still arrive when no
     *   other app asks for the location.
     */
    @SuppressLint("MissingPermission")
    private suspend fun requestLocationUpdates() {
        if (!checkPermission(backgroundLocation.id)) {
            Timber.w("Not registering for location updates because of permissions.")
            return
        }
        val manager = locationManager
        if (manager == null) {
            Timber.w("Couldn't get LocationManager from context")
            return
        }
        Timber.d("Registering for location updates.")

        val intent = getLocationUpdateIntent()
        try {
            val providers = manager.getProviders(true)
            if (LocationManager.PASSIVE_PROVIDER in providers) {
                manager.requestLocationUpdates(
                    LocationManager.PASSIVE_PROVIDER,
                    PASSIVE_LOCATION_INTERVAL_MILLIS,
                    0f,
                    intent,
                )
            }
            val provider = selectBackgroundProvider(providers)
            if (provider != null) {
                Timber.d("Using $provider for background location updates")
                manager.requestLocationUpdates(
                    provider,
                    BACKGROUND_LOCATION_INTERVAL_MILLIS,
                    BACKGROUND_LOCATION_MIN_DISTANCE_METERS,
                    intent,
                )
            } else {
                Timber.w("No location provider available for background updates")
            }
        } catch (e: SecurityException) {
            Timber.e(e, "Missing location permission to register for updates")
        } catch (e: IllegalArgumentException) {
            Timber.e(e, "Location provider not usable to register for updates")
        }
    }

    private suspend fun handleLocationUpdate(intent: Intent) {
        Timber.d("Received location update.")
        val location = intent.extractLocation() ?: return
        val trigger = if (intent.action == ACTION_PROCESS_HIGH_ACCURACY_LOCATION) {
            LocationUpdateTrigger.HIGH_ACCURACY_LOCATION
        } else {
            LocationUpdateTrigger.BACKGROUND_LOCATION
        }
        val minAccuracy = getNumberSetting(backgroundLocation, SETTING_ACCURACY)
        if (location.accuracy > minAccuracy) {
            Timber.w(
                "Location accuracy didn't meet requirements, disregarding: ${sensitive { location.toString() }}",
            )
            logLocationUpdate(location, null, null, trigger, LocationHistoryItemResult.SKIPPED_ACCURACY)
        } else {
            HighAccuracyLocationService.updateNotificationAddress(applicationContext, location)
            getEnabledServers(backgroundLocation).forEach {
                ioScope.launch { sendLocationUpdate(location, it, trigger) }
            }
        }
    }

    override suspend fun getAvailableSensors(): List<SensorManager.BasicSensor> {
        return listOf(
            backgroundLocation,
            singleAccurateLocation,
            highAccuracyMode,
            highAccuracyUpdateInterval,
        )
    }

    private suspend fun sendLocationUpdate(location: Location, serverId: Int, trigger: LocationUpdateTrigger?) {
        Timber.d(
            """
                Last Location:
                Coords:${sensitive { "(${location.latitude}, ${location.longitude})" }}
                Accuracy: ${location.accuracy}
                Bearing: ${location.bearing}
            """.trimIndent(),
        )
        // The same fix can be delivered by several requests (passive listener and single accurate
        // request), only handle it once per server.
        val fixKey = "${location.time}_${location.latitude}_${location.longitude}"
        if (handledFixes.put(serverId, fixKey) == fixKey) {
            Timber.d("Fix already handled for server $serverId, ignoring duplicate delivery")
            return
        }

        val accuracy = location.accuracy.toInt().coerceAtLeast(0)
        val updateLocation = UpdateLocation(
            gps = listOf(location.latitude, location.longitude),
            gpsAccuracy = accuracy,
            locationName = null,
            inZones = null,
            speed = location.speed.toInt(),
            altitude = location.altitude.toInt(),
            course = location.bearing.toInt(),
            verticalAccuracy = if (SdkVersion.isAtLeast(Build.VERSION_CODES.O)) {
                location.verticalAccuracyMeters.toInt()
            } else {
                0
            },
        )
        val updateLocationString = updateLocation.gps.toString()

        val now = System.currentTimeMillis()

        if (now + 5000 < location.time && !highAccuracyModeEnabled) {
            Timber.d("Skipping location update that came from the future.")
            logLocationUpdate(location, updateLocation, serverId, trigger, LocationHistoryItemResult.SKIPPED_FUTURE)
            return
        }

        if (location.time < (lastLocationSend[serverId] ?: 0)) {
            Timber.d("Skipping old location update since time is before the last one we sent")
            logLocationUpdate(location, updateLocation, serverId, trigger, LocationHistoryItemResult.SKIPPED_NOT_LATEST)
            return
        }

        if (now - location.time >= 300000) {
            Timber.d("Skipping location update due to old timestamp ${location.time} compared to $now")
            logLocationUpdate(location, updateLocation, serverId, trigger, LocationHistoryItemResult.SKIPPED_OLD)
            return
        }

        if (lastUpdateLocation[serverId] == updateLocationString) {
            if (now < (lastLocationSend[serverId] ?: 0) + 900000) {
                Timber.d("Duplicate location received, not sending to HA")
                logLocationUpdate(
                    location,
                    updateLocation,
                    serverId,
                    trigger,
                    LocationHistoryItemResult.SKIPPED_DUPLICATE,
                )
                return
            }
        } else if (now < (lastLocationSend[serverId] ?: 0) + 5000 && !highAccuracyModeEnabled) {
            Timber.d("New location update not possible within 5 seconds, not sending to HA")
            logLocationUpdate(location, updateLocation, serverId, trigger, LocationHistoryItemResult.SKIPPED_DEBOUNCE)
            return
        }

        val geocodeIncludeLocation = getToggleSetting(
            GeocodeSensorManager.geocodedLocation,
            GeocodeSensorManager.SETTINGS_INCLUDE_LOCATION,
        )

        ioScope.launch {
            try {
                serverManager.integrationRepository(serverId).updateLocation(updateLocation)
                Timber.d("Location update sent successfully for $serverId")
                lastLocationSend[serverId] = now
                lastUpdateLocation[serverId] = updateLocationString
                logLocationUpdate(location, updateLocation, serverId, trigger, LocationHistoryItemResult.SENT)

                // Update Geocoded Location Sensor
                if (geocodeIncludeLocation) {
                    val intent = Intent(applicationContext, SensorReceiver::class.java)
                    intent.action = SensorReceiverBase.ACTION_UPDATE_SENSOR
                    intent.putExtra(
                        SensorReceiverBase.EXTRA_SENSOR_ID,
                        GeocodeSensorManager.geocodedLocation.id,
                    )
                    applicationContext.sendBroadcast(intent)
                }
            } catch (e: Exception) {
                Timber.e(e, "Could not update location for $serverId.")
                logLocationUpdate(location, updateLocation, serverId, trigger, LocationHistoryItemResult.FAILED_SEND)
            }
        }
    }

    private fun getLocationUpdateIntent(): PendingIntent {
        val intent = Intent(applicationContext, LocationSensorReceiver::class.java)
        intent.action = ACTION_PROCESS_LOCATION
        return PendingIntent.getBroadcast(
            applicationContext,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
        )
    }

    /**
     * Requests a few GPS fixes (network as fallback) until one meets the accuracy setting. This is
     * on demand only, so it does not affect the idle battery usage.
     */
    @SuppressLint("MissingPermission")
    private suspend fun requestSingleAccurateLocation() {
        if (!checkPermission(singleAccurateLocation.id)) {
            Timber.w("Not getting single accurate location because of permissions.")
            return
        }
        if (!isEnabled(singleAccurateLocation)) {
            Timber.w("Requested single accurate location but it is not enabled.")
            return
        }

        val now = System.currentTimeMillis()
        val fullSensor = sensorRepository.getFull(singleAccurateLocation.id).toSensorWithAttributes()
        val latestAccurateLocation =
            fullSensor?.attributes?.firstOrNull { it.name == "lastAccurateLocationRequest" }?.value?.toLongOrNull()
                ?: 0L

        val minAccuracy = getNumberSetting(singleAccurateLocation, SETTING_ACCURACY)
        val minTimeBetweenUpdates = getNumberSetting(singleAccurateLocation, SETTING_ACCURATE_UPDATE_TIME)

        // Only update accurate location at most once a minute
        if (now < latestAccurateLocation + minTimeBetweenUpdates) {
            Timber.d("Not requesting accurate location, last accurate location was too recent")
            return
        }
        sensorRepository.add(
            Attribute(singleAccurateLocation.id, "lastAccurateLocationRequest", now.toString(), "string"),
        )

        val manager = locationManager ?: return
        val providers = manager.getProviders(true)
            .filter { it == LocationManager.GPS_PROVIDER || it == LocationManager.NETWORK_PROVIDER }
        if (providers.isEmpty()) {
            Timber.w("No enabled provider available for single accurate location")
            return
        }
        if (!isAccurateRequestRunning.compareAndSet(false, true)) {
            Timber.d("A single accurate location request is already running")
            return
        }

        val request = LocationRequestCompat.Builder(ACCURATE_LOCATION_INTERVAL_MILLIS)
            .setQuality(LocationRequestCompat.QUALITY_HIGH_ACCURACY)
            .setMinUpdateIntervalMillis(ACCURATE_LOCATION_MIN_INTERVAL_MILLIS)
            .setMaxUpdates(ACCURATE_LOCATION_MAX_RETRIES)
            .build()

        val wakeLock = applicationContext.getSystemService<PowerManager>()
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HomeAssistant::AccurateLocation")
            ?.apply { acquire(ACCURATE_LOCATION_WAKE_LOCK_MILLIS) }

        val handler = Handler(Looper.getMainLooper())
        val listener = object : LocationListenerCompat {
            var numberCalls = 0
            private val timeout = Runnable {
                Timber.w("Single accurate location timed out without an accurate enough fix")
                finish()
            }

            fun start() {
                handler.postDelayed(timeout, ACCURATE_LOCATION_TIMEOUT_MILLIS)
            }

            override fun onLocationChanged(location: Location) {
                numberCalls++
                Timber.d("Got single accurate location update: ${sensitive { location.toString() }}")
                val accurateEnough = location.accuracy <= minAccuracy
                val lastTry = numberCalls >= ACCURATE_LOCATION_MAX_RETRIES
                when {
                    accurateEnough -> {
                        Timber.d("Location accurate enough, all done with high accuracy.")
                        sendAccurateLocation(location)
                        finish()
                    }

                    lastTry -> {
                        Timber.d("No location was accurate enough, sending our last location anyway")
                        if (location.accuracy <= minAccuracy * 2) sendAccurateLocation(location)
                        finish()
                    }

                    else -> Timber.w(
                        "Location not accurate enough on retry $numberCalls of $ACCURATE_LOCATION_MAX_RETRIES",
                    )
                }
            }

            override fun onProviderDisabled(provider: String) {
                Timber.w("Provider $provider disabled during single accurate location request")
            }

            private fun sendAccurateLocation(location: Location) {
                ioScope.launch {
                    getEnabledServers(singleAccurateLocation).forEach { serverId ->
                        sendLocationUpdate(location, serverId, LocationUpdateTrigger.SINGLE_ACCURATE_LOCATION)
                    }
                }
            }

            private fun finish() {
                handler.removeCallbacks(timeout)
                manager.removeUpdates(this)
                if (wakeLock?.isHeld == true) wakeLock.release()
                isAccurateRequestRunning.set(false)
            }
        }

        try {
            providers.forEach { provider ->
                LocationManagerCompat.requestLocationUpdates(
                    manager,
                    provider,
                    request,
                    listener,
                    Looper.getMainLooper(),
                )
            }
            listener.start()
        } catch (e: Exception) {
            Timber.e(e, "Failed to get location data for single accurate sensor")
            manager.removeUpdates(listener)
            if (wakeLock?.isHeld == true) wakeLock.release()
            isAccurateRequestRunning.set(false)
        }
    }

    override fun docsLink(): String {
        return "https://companion.home-assistant.io/docs/core/location"
    }

    override val name: Int
        get() = commonR.string.sensor_name_location

    override fun requiredPermissions(sensorId: String): Array<String> {
        return when {
            (SdkVersion.isAtLeast(Build.VERSION_CODES.S)) -> {
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_BACKGROUND_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                    // TODO drop this requirement https://github.com/home-assistant/android/issues/5931
                    Manifest.permission.BLUETOOTH_CONNECT,
                )
            }

            (SdkVersion.isAtLeast(Build.VERSION_CODES.Q)) -> {
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_BACKGROUND_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                    // TODO drop this requirement https://github.com/home-assistant/android/issues/5931
                    Manifest.permission.BLUETOOTH,
                )
            }

            else -> {
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                    // TODO drop this requirement https://github.com/home-assistant/android/issues/5931
                    Manifest.permission.BLUETOOTH,
                )
            }
        }
    }

    override suspend fun requestSensorUpdate(intent: Intent?) {
        super.requestSensorUpdate(intent)
        if (intent?.action in BLUETOOTH_CONNECTION_ACTIONS) {
            // The connection state reported by the Bluetooth stack can lag behind the broadcast, so
            // re-evaluate high accuracy mode once it has settled.
            ioScope.launch {
                delay(BLUETOOTH_SETTLE_DELAY)
                refreshLocationTrackingSetup()
            }
        }
    }

    override suspend fun requestSensorUpdate() {
        refreshLocationTrackingSetup()
        cleanupLocationHistory()
        if (getToggleSetting(singleAccurateLocation, SETTING_INCLUDE_SENSOR_UPDATE)) {
            if (isEnabled(singleAccurateLocation)) {
                applicationContext.sendBroadcast(createRequestAccurateLocationUpdateIntent(applicationContext))
            }
        }
    }

    private fun cleanupLocationHistory() = ioScope.launch {
        val historyEnabled = prefsRepository.isLocationHistoryEnabled()
        if (historyEnabled) {
            locationHistoryDao.deleteBefore(System.currentTimeMillis() - HISTORY_DURATION)
        } else {
            locationHistoryDao.deleteAll()
        }
    }

    private fun logLocationUpdate(
        location: Location?,
        updateLocation: UpdateLocation?,
        serverId: Int?,
        trigger: LocationUpdateTrigger?,
        result: LocationHistoryItemResult,
    ) = ioScope.launch {
        if (location == null || !prefsRepository.isLocationHistoryEnabled()) return@launch

        val historyTrigger = when (trigger) {
            LocationUpdateTrigger.HIGH_ACCURACY_LOCATION -> LocationHistoryItemTrigger.FLP_FOREGROUND
            LocationUpdateTrigger.BACKGROUND_LOCATION -> LocationHistoryItemTrigger.FLP_BACKGROUND
            LocationUpdateTrigger.SINGLE_ACCURATE_LOCATION -> LocationHistoryItemTrigger.SINGLE_ACCURATE_LOCATION
            null -> LocationHistoryItemTrigger.UNKNOWN
        }

        try {
            locationHistoryDao.add(
                LocationHistoryItem(
                    trigger = historyTrigger,
                    result = result,
                    latitude = if (updateLocation != null) updateLocation.gps?.getOrNull(0) else location.latitude,
                    longitude = if (updateLocation != null) updateLocation.gps?.getOrNull(1) else location.longitude,
                    locationName = updateLocation?.locationName,
                    inZones = updateLocation?.inZones.orEmpty(),
                    accuracy = updateLocation?.gpsAccuracy ?: location.accuracy.toInt(),
                    data = updateLocation?.toString(),
                    serverId = serverId,
                ),
            )
        } catch (e: Exception) {
            Timber.e(e, "Unable to add location to history")
        }
    }
}
