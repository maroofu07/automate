package app.locationreply.mobile

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Foreground Service for extended offline hardware GPS satellite locking (22 seconds)
 * and reliable Dual-SIM SMS dispatch across Android 7 through Android 15+.
 *
 * - Strictly enforces Android 10–15+ background location & foreground service type rules:
 *   never assumes FOREGROUND_SERVICE_TYPE_SHORT_SERVICE grants background GPS access.
 * - Catches SecurityException explicitly on all FGS and location calls.
 * - Distinctly labels [Live GPS], [Last Known GPS (<age>)], and [Cached GPS (<age>)].
 * - Queues concurrent incoming triggers and stops safely via stopSelfResult(latestStartId)
 *   so simultaneous requests never cancel or drop each other.
 * - Releases WakeLock and hardware/fused location listeners cleanly on every exit path.
 */
class LocationService : Service() {

    private enum class FgsStartResult {
        LOCATION_FGS,
        SHORT_SERVICE_ONLY,
        FAILED
    }

    companion object {
        private const val TAG = "LocationService"
        private const val CHANNEL_ID = "location_reply_channel"
        private const val NOTIFICATION_ID = 1001
        private const val GPS_TIMEOUT_MS = 22000L
    }

    private lateinit var fusedLocationClient: FusedLocationProviderClient
    private var wakeLock: PowerManager.WakeLock? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var activeHardwareListener: LocationListener? = null
    private var activeCts: CancellationTokenSource? = null
    private val isLookupRunning = AtomicBoolean(false)
    private val pendingTargets = ConcurrentHashMap<String, Int>()
    @Volatile
    private var latestStartId: Int = -1

    override fun onCreate() {
        super.onCreate()
        fusedLocationClient = LocationServices.getFusedLocationProviderClient(this)
        createNotificationChannel()
        val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager
        wakeLock = try {
            powerManager?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LocationReply:GpsWakeLock")?.apply {
                setReferenceCounted(false)
            }
        } catch (e: Exception) {
            null
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        val targetNumber = intent?.getStringExtra("target_number")
        val subId = intent?.getIntExtra("sub_id", -1) ?: -1
        val fromForeground = intent?.getBooleanExtra("from_foreground", false) ?: false

        try {
            wakeLock?.acquire(30000L)
        } catch (ignored: Exception) {}

        val hasFine = ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val hasLocationPerm = hasFine || hasCoarse
        val hasBgLocation = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

        val notification = buildForegroundNotification()
        val fgsResult = startForegroundSafely(notification, hasLocationPerm, hasBgLocation, fromForeground)

        if (targetNumber.isNullOrEmpty()) {
            stopSelfIfIdle()
            return START_NOT_STICKY
        }

        pendingTargets[targetNumber] = subId

        // Live GPS polling is ONLY allowed when foreground/background location permission is granted
        // AND the foreground service actually obtained LOCATION_FGS.
        // Never assume FOREGROUND_SERVICE_TYPE_SHORT_SERVICE grants background GPS access!
        val canAccessLiveLocation = hasLocationPerm && (hasBgLocation || fromForeground) && fgsResult == FgsStartResult.LOCATION_FGS

        if (!canAccessLiveLocation) {
            val denialReason = when {
                !hasLocationPerm -> "Location permission denied"
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !hasBgLocation && !fromForeground ->
                    "Background location permission denied"
                else -> "Location foreground service restricted by OS"
            }
            Log.w(TAG, "Cannot start live background GPS ($denialReason; fgsResult=$fgsResult). Sending cached/status fallback.")
            PrefsHelper.appendLog(this, "Live GPS unavailable ($denialReason) -> using cached/status fallback")
            if (!isLookupRunning.get()) {
                val locManager = getSystemService(Context.LOCATION_SERVICE) as? LocationManager
                val isGpsEnabled = try { locManager?.isProviderEnabled(LocationManager.GPS_PROVIDER) ?: false } catch (e: Exception) { false }
                fallbackToLastKnownLocationForAll(
                    isGpsEnabled = isGpsEnabled,
                    hasLocationPerm = hasLocationPerm,
                    allowOsLastKnown = hasLocationPerm && (hasBgLocation || fromForeground),
                    explicitReason = denialReason
                )
            }
            return START_NOT_STICKY
        }

        // If a GPS lookup is already in progress for an earlier request, let it finish and reply to all queued senders
        if (isLookupRunning.compareAndSet(false, true)) {
            fetchLocationAndReply(fromForeground)
        } else {
            PrefsHelper.appendLog(this, "Joined active GPS lookup queue -> $targetNumber")
        }

        return START_NOT_STICKY
    }

    private fun startForegroundSafely(
        notification: Notification,
        hasLocationPerm: Boolean,
        hasBgLocation: Boolean,
        fromForeground: Boolean
    ): FgsStartResult {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            // Android 14+ (API 34+): FOREGROUND_SERVICE_TYPE_LOCATION from background requires ACCESS_BACKGROUND_LOCATION
            if (hasLocationPerm && (hasBgLocation || fromForeground)) {
                try {
                    startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
                    return FgsStartResult.LOCATION_FGS
                } catch (e: SecurityException) {
                    Log.w(TAG, "SecurityException starting LOCATION FGS on Android 14+: ${e.message}")
                    PrefsHelper.appendLog(this, "Location FGS denied (SecurityException) -> shortService fallback only")
                } catch (e: Exception) {
                    Log.w(TAG, "Location FGS unavailable (${e.javaClass.simpleName}): ${e.message}")
                }
            }
            // SHORT_SERVICE keeps the process alive only long enough to send cached/status SMS; does NOT grant GPS access
            return try {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE)
                FgsStartResult.SHORT_SERVICE_ONLY
            } catch (e: SecurityException) {
                Log.e(TAG, "SecurityException starting shortService FGS: ${e.message}")
                PrefsHelper.appendLog(this, "FGS restricted (SecurityException)")
                FgsStartResult.FAILED
            } catch (e: Exception) {
                Log.e(TAG, "shortService FGS failed: ${e.message}")
                PrefsHelper.appendLog(this, "FGS restricted (${e.javaClass.simpleName})")
                FgsStartResult.FAILED
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return try {
                if (hasLocationPerm && (hasBgLocation || fromForeground)) {
                    startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
                    FgsStartResult.LOCATION_FGS
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                    FgsStartResult.SHORT_SERVICE_ONLY
                }
            } catch (e: SecurityException) {
                Log.e(TAG, "SecurityException starting FGS on Android 10-13: ${e.message}")
                PrefsHelper.appendLog(this, "FGS restricted (SecurityException)")
                FgsStartResult.FAILED
            } catch (e: Exception) {
                Log.e(TAG, "Foreground service error: ${e.message}")
                PrefsHelper.appendLog(this, "FGS restricted (${e.javaClass.simpleName})")
                FgsStartResult.FAILED
            }
        } else {
            return try {
                startForeground(NOTIFICATION_ID, notification)
                if (hasLocationPerm) FgsStartResult.LOCATION_FGS else FgsStartResult.SHORT_SERVICE_ONLY
            } catch (e: Exception) {
                FgsStartResult.FAILED
            }
        }
    }

    override fun onTimeout(startId: Int) {
        if (isLookupRunning.compareAndSet(true, false)) {
            cleanupActiveRequests()
            val locManager = getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            val isGpsEnabled = try { locManager?.isProviderEnabled(LocationManager.GPS_PROVIDER) ?: false } catch (e: Exception) { false }
            val hasPerm =
                ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
            val hasBg = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED
            } else {
                true
            }
            fallbackToLastKnownLocationForAll(
                isGpsEnabled = isGpsEnabled,
                hasLocationPerm = hasPerm,
                allowOsLastKnown = hasPerm && hasBg,
                explicitReason = "GPS lookup timed out"
            )
        } else {
            cleanupActiveRequests()
            releaseWakeLock()
            stopSelfResult(startId)
        }
    }

    private fun fetchLocationAndReply(fromForeground: Boolean) {
        val hasFine = ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val hasBg = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

        if (!hasFine && !hasCoarse) {
            Log.e(TAG, "Location permission missing.")
            isLookupRunning.set(false)
            fallbackToLastKnownLocationForAll(
                isGpsEnabled = false,
                hasLocationPerm = false,
                allowOsLastKnown = false,
                explicitReason = "Location permission denied"
            )
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !hasBg && !fromForeground) {
            Log.w(TAG, "Background location permission missing; skipping live GPS polling.")
            isLookupRunning.set(false)
            fallbackToLastKnownLocationForAll(
                isGpsEnabled = false,
                hasLocationPerm = true,
                allowOsLastKnown = false,
                explicitReason = "Background location permission denied"
            )
            return
        }

        val locManager = getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        val isGpsEnabled = try { locManager?.isProviderEnabled(LocationManager.GPS_PROVIDER) ?: false } catch (e: Exception) { false }
        val isNetEnabled = try { locManager?.isProviderEnabled(LocationManager.NETWORK_PROVIDER) ?: false } catch (e: Exception) { false }
        val isFusedEnabled = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            try { locManager?.isProviderEnabled(LocationManager.FUSED_PROVIDER) ?: false } catch (e: Exception) { false }

        // Fast-path: if device Location toggle is completely OFF, don't waste 22s waiting for disabled hardware
        if (!isGpsEnabled && !isNetEnabled && !isFusedEnabled) {
            PrefsHelper.appendLog(this, "All location providers OFF -> sending cached/status reply immediately")
            isLookupRunning.set(false)
            fallbackToLastKnownLocationForAll(
                isGpsEnabled = false,
                hasLocationPerm = true,
                allowOsLastKnown = true,
                explicitReason = "GPS OFF"
            )
            return
        }

        // 1. Direct Hardware GPS / GNSS & Network Listener (Critical when Mobile Data is OFF)
        val hwListener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                if (isLookupRunning.compareAndSet(true, false)) {
                    cleanupActiveRequests()
                    PrefsHelper.saveLastLocation(this@LocationService, location.latitude, location.longitude, location.accuracy, location.time)
                    sendCoordinatesReplyToAll(location.latitude, location.longitude, location.accuracy.toInt(), "Live GPS")
                }
            }
            @Deprecated("Deprecated in Java")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
            override fun onProviderEnabled(provider: String) {}
            override fun onProviderDisabled(provider: String) {}
        }
        activeHardwareListener = hwListener

        var anyProviderStarted = false
        try {
            if (locManager != null && hasFine && isGpsEnabled) {
                locManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 0L, 0f, hwListener, Looper.getMainLooper())
                anyProviderStarted = true
            }
            if (locManager != null && isNetEnabled) {
                locManager.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 0L, 0f, hwListener, Looper.getMainLooper())
                anyProviderStarted = true
            }
            if (locManager != null && isFusedEnabled) {
                locManager.requestLocationUpdates(LocationManager.FUSED_PROVIDER, 0L, 0f, hwListener, Looper.getMainLooper())
                anyProviderStarted = true
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "SecurityException starting hardware location updates: ${e.message}")
            PrefsHelper.appendLog(this, "GPS listener blocked by OS (SecurityException)")
        } catch (e: Exception) {
            Log.w(TAG, "Direct GPS_PROVIDER request failed: ${e.message}")
        }

        // 2. Google Play Services Fused Location Provider (Fast when data/Wi-Fi available)
        val cts = CancellationTokenSource()
        activeCts = cts
        val priority = if (hasFine) Priority.PRIORITY_HIGH_ACCURACY else Priority.PRIORITY_BALANCED_POWER_ACCURACY
        try {
            fusedLocationClient.getCurrentLocation(priority, cts.token)
                .addOnSuccessListener { location: Location? ->
                    if (location != null && isLookupRunning.compareAndSet(true, false)) {
                        cleanupActiveRequests()
                        PrefsHelper.saveLastLocation(this@LocationService, location.latitude, location.longitude, location.accuracy, location.time)
                        sendCoordinatesReplyToAll(location.latitude, location.longitude, location.accuracy.toInt(), "Live GPS")
                    }
                }
                .addOnFailureListener { e ->
                    Log.w(TAG, "Fused location unavailable: ${e.message}")
                }
            anyProviderStarted = true
        } catch (e: SecurityException) {
            Log.e(TAG, "SecurityException on FusedLocationProviderClient: ${e.message}")
        } catch (e: Exception) {
            Log.w(TAG, "Fused location call failed: ${e.message}")
        }

        if (!anyProviderStarted) {
            if (isLookupRunning.compareAndSet(true, false)) {
                cleanupActiveRequests()
                fallbackToLastKnownLocationForAll(
                    isGpsEnabled = isGpsEnabled,
                    hasLocationPerm = true,
                    allowOsLastKnown = true,
                    explicitReason = "Location providers blocked by OS"
                )
            }
            return
        }

        // 3. Extended 22-second satellite acquisition window before falling back to cache
        mainHandler.postDelayed({
            if (isLookupRunning.compareAndSet(true, false)) {
                cleanupActiveRequests()
                fallbackToLastKnownLocationForAll(
                    isGpsEnabled = isGpsEnabled,
                    hasLocationPerm = true,
                    allowOsLastKnown = true,
                    explicitReason = null
                )
            }
        }, GPS_TIMEOUT_MS)
    }

    private fun drainPendingTargets(): List<Pair<String, Int>> {
        val snapshot = ArrayList<Pair<String, Int>>()
        val iterator = pendingTargets.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            snapshot.add(entry.key to entry.value)
            iterator.remove()
        }
        return snapshot
    }

    private fun fallbackToLastKnownLocationForAll(
        isGpsEnabled: Boolean,
        hasLocationPerm: Boolean,
        allowOsLastKnown: Boolean,
        explicitReason: String? = null
    ) {
        val locManager = getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        val osBest = if (hasLocationPerm && allowOsLastKnown) {
            val gpsLoc = try { locManager?.getLastKnownLocation(LocationManager.GPS_PROVIDER) } catch (e: SecurityException) { null }
            val netLoc = try { locManager?.getLastKnownLocation(LocationManager.NETWORK_PROVIDER) } catch (e: SecurityException) { null }
            val passiveLoc = try { locManager?.getLastKnownLocation(LocationManager.PASSIVE_PROVIDER) } catch (e: SecurityException) { null }
            listOfNotNull(gpsLoc, netLoc, passiveLoc).maxByOrNull { it.time }
        } else {
            null
        }

        val cached = PrefsHelper.getLastLocation(this)

        // Cached / last-known coordinates are ALWAYS labeled distinctly and NEVER as "Live GPS"
        if (osBest != null && (cached == null || osBest.time >= cached.timeMs)) {
            PrefsHelper.saveLastLocation(this, osBest.latitude, osBest.longitude, osBest.accuracy, osBest.time)
            val age = PrefsHelper.formatLocationAge(osBest.time)
            sendCoordinatesReplyToAll(osBest.latitude, osBest.longitude, osBest.accuracy.toInt(), "Last Known GPS ($age)")
        } else if (cached != null) {
            val age = PrefsHelper.formatLocationAge(cached.timeMs)
            sendCoordinatesReplyToAll(cached.latitude, cached.longitude, cached.accuracy.toInt(), "Cached GPS ($age)")
        } else {
            val statusNote = explicitReason ?: when {
                !hasLocationPerm -> "Location permission denied"
                !isGpsEnabled -> "GPS OFF"
                else -> "No satellite lock indoors"
            }
            val bat = SmsDispatcher.getBatteryPercentage(this)
            val msg = "Location request received ($statusNote, Bat: $bat%)."
            PrefsHelper.get(this).edit().putString("last_reply_preview", msg).apply()
            PrefsHelper.appendLog(this, "No coordinates ($statusNote) -> sending status SMS")
            for ((targetNumber, subId) in drainPendingTargets()) {
                SmsDispatcher.sendSms(this, targetNumber, msg, subId)
            }
            stopSelfIfIdle()
        }
    }

    private fun sendCoordinatesReplyToAll(
        latitude: Double,
        longitude: Double,
        accuracyMeters: Int,
        sourceLabel: String
    ) {
        val prefs = PrefsHelper.get(this)
        val template = prefs.getString("reply_template", "Current location: {maps_url}") ?: "Current location: {maps_url}"
        val includeBattery = prefs.getBoolean("include_battery", true)

        val lat = String.format(Locale.US, "%.6f", latitude)
        val lng = String.format(Locale.US, "%.6f", longitude)
        val mapsUrl = "https://maps.google.com/?q=$lat,$lng"
        val batteryPct = SmsDispatcher.getBatteryPercentage(this)

        var replyText = template
            .replace("{maps_url}", mapsUrl)
            .replace("{lat}", lat)
            .replace("{lng}", lng)
            .replace("{accuracy}", "${accuracyMeters}m")
            .replace("{battery}", "$batteryPct%")

        if (includeBattery && !template.contains("{battery}")) {
            replyText += " (Bat: $batteryPct%)"
        }

        if (sourceLabel.isNotEmpty()) {
            replyText += " [$sourceLabel]"
        }

        prefs.edit().putString("last_reply_preview", replyText).apply()
        PrefsHelper.appendLog(this, "GPS ready ($sourceLabel): $lat,$lng -> sending SMS")
        for ((targetNumber, subId) in drainPendingTargets()) {
            SmsDispatcher.sendSms(this, targetNumber, replyText, subId)
        }
        stopSelfIfIdle()
    }

    private fun stopSelfIfIdle() {
        if (!isLookupRunning.get() && pendingTargets.isEmpty()) {
            releaseWakeLock()
            val stopId = latestStartId
            if (stopId != -1) {
                stopSelfResult(stopId)
            } else {
                stopSelf()
            }
        }
    }

    private fun releaseWakeLock() {
        if (wakeLock?.isHeld == true) {
            try { wakeLock?.release() } catch (ignored: Exception) {}
        }
    }

    private fun cleanupActiveRequests() {
        mainHandler.removeCallbacksAndMessages(null)
        activeCts?.cancel()
        activeCts = null
        activeHardwareListener?.let { listener ->
            try {
                val locManager = getSystemService(Context.LOCATION_SERVICE) as? LocationManager
                locManager?.removeUpdates(listener)
            } catch (ignored: Exception) {}
        }
        activeHardwareListener = null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Location Reply Service",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Runs briefly in foreground to fetch location for SMS reply"
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildForegroundNotification(): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("LocationReply")
            .setContentText("Processing location inquiry...")
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    override fun onDestroy() {
        super.onDestroy()
        isLookupRunning.set(false)
        cleanupActiveRequests()
        releaseWakeLock()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
