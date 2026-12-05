package app.locationreply.mobile

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.PowerManager
import android.provider.Telephony
import android.telephony.SmsMessage
import android.telephony.SubscriptionManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * High-reliability BroadcastReceiver for incoming SMS triggers across Android 7 to Android 15.
 *
 * 1. Supports comma-separated triggers (e.g. "#LOCATE, locate, stall") with optional '#' prefix.
 * 2. Safely extracts valid positive Dual-SIM subscriptionId (never confuses slot index 0 with subId).
 * 3. Per-sender cooldown so texting from another device is never blocked by earlier tests.
 * 4. Launches LocationService (location|shortService FGS) for 22s cold GPS lock, and seamlessly
 *    falls back to bounded goAsync() + hardware GPS + cached coordinates if OS blocks background FGS.
 */
class SmsRequestReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "SmsRequestReceiver"
        private val lastTriggerBySender = ConcurrentHashMap<String, Long>()
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) {
            return
        }

        val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val wakeLock = try {
            powerManager?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LocationReply:SmsWakeLock")?.apply {
                acquire(15000L)
            }
        } catch (e: Exception) {
            null
        }

        val pendingResult = goAsync()

        Thread {
            try {
                handleIncomingSms(context, intent)
            } catch (e: Exception) {
                Log.e(TAG, "Error handling incoming SMS broadcast", e)
                PrefsHelper.appendLog(context, "Receiver error: ${e.message}")
            } finally {
                if (wakeLock?.isHeld == true) {
                    try { wakeLock.release() } catch (ignored: Exception) {}
                }
                pendingResult.finish()
            }
        }.start()
    }

    private fun extractSubscriptionId(intent: Intent): Int {
        val keys = listOf(
            "android.telephony.extra.SUBSCRIPTION_INDEX",
            "subscription",
            "sub_id"
        )
        for (key in keys) {
            if (intent.hasExtra(key)) {
                val intVal = intent.getIntExtra(key, -1)
                if (intVal > 0 && intVal != SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
                    return intVal
                }
                val longVal = intent.getLongExtra(key, -1L)
                if (longVal > 0L && longVal <= Int.MAX_VALUE) {
                    return longVal.toInt()
                }
            }
        }
        return -1
    }

    private fun handleIncomingSms(context: Context, intent: Intent) {
        PrefsHelper.sync(context)
        val prefs = PrefsHelper.get(context)
        val isEnabled = prefs.getBoolean("service_enabled", true)

        val triggerRaw = prefs.getString("trigger_keyword", "#LOCATE") ?: "#LOCATE"
        val triggerList = triggerRaw
            .split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .ifEmpty { listOf("#LOCATE") }

        val whitelistOnly = prefs.getBoolean("whitelist_only", false)
        val whitelistNumbers = prefs.getString("whitelist_numbers", "")
            ?.split(",")
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?: emptyList()
        val cooldownSec = prefs.getInt("cooldown_seconds", 10).coerceIn(5, 300)
        val cooldownMs = cooldownSec * 1000L
        val subId = extractSubscriptionId(intent)

        val messages: Array<SmsMessage>? = Telephony.Sms.Intents.getMessagesFromIntent(intent)
        if (messages.isNullOrEmpty()) return

        // Group incoming SMS parts by sender to assemble concatenated/multipart SMS from iPhone or Android
        val groupedMessages = messages.groupBy { it.originatingAddress ?: "" }

        for ((senderNumber, parts) in groupedMessages) {
            if (!SmsDispatcher.isValidReplyableAddress(senderNumber)) {
                Log.w(TAG, "Ignoring invalid or alphanumeric sender address: '$senderNumber'")
                PrefsHelper.appendLog(context, "Ignored: invalid/alphanumeric sender ($senderNumber)")
                continue
            }
            val messageBody = parts.joinToString(separator = "") { it.messageBody ?: "" }.trim()

            Log.i(TAG, "Incoming SMS from $senderNumber (subId=$subId): $messageBody")
            PrefsHelper.appendLog(context, "SMS received from $senderNumber (SIM subId=$subId)")

            if (!isEnabled) {
                Log.d(TAG, "Location reply service is paused in app settings.")
                PrefsHelper.appendLog(context, "Ignored: Auto-Reply switch is paused")
                continue
            }

            // Strict exact-match whitelist check (zero partial suffix matching):
            // - Normalizes complete international numbers & Indian +91 <-> 10-digit equivalence.
            // - Rejects 6-digit partial matches and alphanumeric IDs.
            // - Rejects EVERY sender when whitelist is enabled with no valid complete numbers.
            if (whitelistOnly) {
                val normalizedWhitelist = whitelistNumbers
                    .mapNotNull { SmsDispatcher.normalizeForWhitelist(it) }
                    .toSet()
                if (normalizedWhitelist.isEmpty()) {
                    Log.w(TAG, "Whitelist enabled but contains no valid complete numbers. Blocking $senderNumber.")
                    PrefsHelper.appendLog(context, "Ignored: Whitelist enabled with no valid numbers")
                    continue
                }
                val normalizedSender = SmsDispatcher.normalizeForWhitelist(senderNumber)
                if (normalizedSender == null || !normalizedWhitelist.contains(normalizedSender)) {
                    Log.w(TAG, "Sender $senderNumber is not in authorized whitelist. Ignoring.")
                    PrefsHelper.appendLog(context, "Ignored: $senderNumber not in whitelist")
                    continue
                }
            }

            // Persistent require_keyword_at_start preference (never hardcoded)
            val requireAtStart = prefs.getBoolean("require_keyword_at_start", false)
            val matches = triggerList.any { rawKeyword ->
                val cleanNoHash = rawKeyword.removePrefix("#").trim()
                val candidates = if (cleanNoHash.isNotEmpty() && cleanNoHash != rawKeyword) listOf(rawKeyword, cleanNoHash) else listOf(rawKeyword)
                candidates.any { candidate ->
                    if (requireAtStart) {
                        messageBody.startsWith(candidate, ignoreCase = !false)
                    } else {
                        messageBody.contains(candidate, ignoreCase = !false)
                    }
                }
            }

            if (!matches) {
                PrefsHelper.appendLog(context, "Ignored: text did not match triggers ($triggerRaw)")
                continue
            }

            val senderKey = SmsDispatcher.normalizeForCooldown(senderNumber)
            val currentTime = System.currentTimeMillis()
            val lastMemTime = lastTriggerBySender[senderKey] ?: 0L
            val lastPersistedTime = PrefsHelper.getLastTriggerTime(context, senderKey)
            val lastTime = maxOf(lastMemTime, lastPersistedTime)
            if (currentTime - lastTime < cooldownMs) {
                val remainingSec = ((cooldownMs - (currentTime - lastTime)) / 1000L).coerceAtLeast(1L)
                Log.w(TAG, "Cooldown active for $senderNumber ($remainingSec s remaining). Skipping duplicate.")
                PrefsHelper.appendLog(context, "Cooldown active for $senderNumber (${remainingSec}s remaining)")
                continue
            }
            lastTriggerBySender[senderKey] = currentTime
            PrefsHelper.recordTriggerTime(context, senderKey, currentTime)

            Log.i(TAG, "Trigger matched from $senderNumber (subId=$subId)! Acquiring GPS location...")
            PrefsHelper.appendLog(context, "Trigger matched! Acquiring GPS for $senderNumber...")

            val serviceIntent = Intent(context, LocationService::class.java).apply {
                putExtra("target_number", senderNumber)
                putExtra("sub_id", subId)
                putExtra("from_foreground", false)
            }
            var serviceStarted = false
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(serviceIntent)
                } else {
                    context.startService(serviceIntent)
                }
                serviceStarted = true
            } catch (e: SecurityException) {
                Log.w(TAG, "SecurityException starting ForegroundService: ${e.message}. Using receiver fallback.")
                PrefsHelper.appendLog(context, "Background FGS denied (SecurityException) -> using direct fallback")
            } catch (e: Exception) {
                Log.w(TAG, "Could not start ForegroundService (${e.javaClass.simpleName}): ${e.message}. Using receiver fallback.")
                PrefsHelper.appendLog(context, "Background FGS blocked -> running direct GPS fallback")
            }

            if (!serviceStarted) {
                processLocationAndReplyFallback(context, senderNumber, subId)
            }
        }
    }

    private fun processLocationAndReplyFallback(context: Context, targetNumber: String, subId: Int) {
        val prefs = PrefsHelper.get(context)
        val template = prefs.getString("reply_template", "Current location: {maps_url}") ?: "Current location: {maps_url}"
        val includeBattery = prefs.getBoolean("include_battery", true)

        val hasFine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val hasBgLocation = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

        if (!hasFine && !hasCoarse) {
            val cached = PrefsHelper.getLastLocation(context)
            val bat = SmsDispatcher.getBatteryPercentage(context)
            if (cached != null) {
                val age = PrefsHelper.formatLocationAge(cached.timeMs)
                sendFormattedReply(context, targetNumber, subId, cached.latitude, cached.longitude, cached.accuracy.toInt(), "Cached GPS ($age)", template, includeBattery)
            } else {
                val msg = "LocationReply: Location permission not granted on device (Bat: $bat%)."
                prefs.edit().putString("last_reply_preview", msg).apply()
                SmsDispatcher.sendSms(context, targetNumber, msg, subId)
            }
            return
        }

        // On Android 10+ (API 29+), background receiver execution cannot obtain live GPS without ACCESS_BACKGROUND_LOCATION.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !hasBgLocation) {
            PrefsHelper.appendLog(context, "Background location permission denied -> using cached/status fallback")
            val cached = PrefsHelper.getLastLocation(context)
            val bat = SmsDispatcher.getBatteryPercentage(context)
            if (cached != null) {
                val age = PrefsHelper.formatLocationAge(cached.timeMs)
                sendFormattedReply(context, targetNumber, subId, cached.latitude, cached.longitude, cached.accuracy.toInt(), "Cached GPS ($age)", template, includeBattery)
            } else {
                val msg = "Location request received (Background location permission denied, Bat: $bat%)."
                prefs.edit().putString("last_reply_preview", msg).apply()
                SmsDispatcher.sendSms(context, targetNumber, msg, subId)
            }
            return
        }

        val locManager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        val isGpsEnabled = try { locManager?.isProviderEnabled(LocationManager.GPS_PROVIDER) ?: false } catch (e: Exception) { false }
        val isNetEnabled = try { locManager?.isProviderEnabled(LocationManager.NETWORK_PROVIDER) ?: false } catch (e: Exception) { false }
        val isFusedEnabled = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            try { locManager?.isProviderEnabled(LocationManager.FUSED_PROVIDER) ?: false } catch (e: Exception) { false }

        // Fast-path: if all location providers are OFF, do not block receiver for 8 seconds
        if (!isGpsEnabled && !isNetEnabled && !isFusedEnabled) {
            PrefsHelper.appendLog(context, "All location providers OFF -> sending cached/status reply")
            sendCachedOrStatusFallback(context, targetNumber, subId, locManager, isGpsEnabled = false, template = template, includeBattery = includeBattery)
            return
        }

        val resultLocation = AtomicReference<Location?>(null)
        val latch = CountDownLatch(1)
        val cts = CancellationTokenSource()

        // Engine 1: Direct Hardware GPS & Network Listener (works 100% offline with Mobile Data OFF)
        val hwListener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                if (resultLocation.compareAndSet(null, location)) {
                    latch.countDown()
                }
            }
            @Deprecated("Deprecated in Java")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
            override fun onProviderEnabled(provider: String) {}
            override fun onProviderDisabled(provider: String) {}
        }

        try {
            if (locManager != null && hasFine && isGpsEnabled) {
                locManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 0L, 0f, hwListener, Looper.getMainLooper())
            }
            if (locManager != null && isNetEnabled) {
                locManager.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 0L, 0f, hwListener, Looper.getMainLooper())
            }
            if (locManager != null && isFusedEnabled) {
                locManager.requestLocationUpdates(LocationManager.FUSED_PROVIDER, 0L, 0f, hwListener, Looper.getMainLooper())
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "SecurityException requesting hardware location updates: ${e.message}")
            PrefsHelper.appendLog(context, "Background GPS blocked by OS (SecurityException)")
        } catch (e: Exception) {
            Log.w(TAG, "Hardware location updates failed: ${e.message}")
        }

        // Engine 2: Google Play Services Fused Location Client
        try {
            val fusedClient = LocationServices.getFusedLocationProviderClient(context)
            val priority = if (hasFine) Priority.PRIORITY_HIGH_ACCURACY else Priority.PRIORITY_BALANCED_POWER_ACCURACY
            fusedClient.getCurrentLocation(priority, cts.token)
                .addOnSuccessListener { loc: Location? ->
                    if (loc != null && resultLocation.compareAndSet(null, loc)) {
                        latch.countDown()
                    }
                }
        } catch (e: SecurityException) {
            Log.w(TAG, "SecurityException on FusedLocationProviderClient: ${e.message}")
        } catch (e: Exception) {
            Log.w(TAG, "Fused location client failed: ${e.message}")
        }

        // Wait up to 8 seconds (safely below Android's 10s BroadcastReceiver ANR limit)
        try {
            latch.await(8, TimeUnit.SECONDS)
        } catch (ignored: InterruptedException) {
        } finally {
            cts.cancel()
            try { locManager?.removeUpdates(hwListener) } catch (ignored: Exception) {}
        }

        val liveLoc = resultLocation.get()
        if (liveLoc != null) {
            PrefsHelper.saveLastLocation(context, liveLoc.latitude, liveLoc.longitude, liveLoc.accuracy, liveLoc.time)
            sendFormattedReply(context, targetNumber, subId, liveLoc.latitude, liveLoc.longitude, liveLoc.accuracy.toInt(), "Live GPS", template, includeBattery)
            return
        }

        sendCachedOrStatusFallback(context, targetNumber, subId, locManager, isGpsEnabled, template, includeBattery)
    }

    private fun sendCachedOrStatusFallback(
        context: Context,
        targetNumber: String,
        subId: Int,
        locManager: LocationManager?,
        isGpsEnabled: Boolean,
        template: String,
        includeBattery: Boolean
    ) {
        // Fallback 1: OS last known providers (explicitly labeled Last Known GPS, never Live GPS)
        val gpsLoc = try { locManager?.getLastKnownLocation(LocationManager.GPS_PROVIDER) } catch (e: SecurityException) { null }
        val netLoc = try { locManager?.getLastKnownLocation(LocationManager.NETWORK_PROVIDER) } catch (e: SecurityException) { null }
        val passiveLoc = try { locManager?.getLastKnownLocation(LocationManager.PASSIVE_PROVIDER) } catch (e: SecurityException) { null }
        val osBest = listOfNotNull(gpsLoc, netLoc, passiveLoc).maxByOrNull { it.time }

        // Fallback 2: Persistent PrefsHelper cache (explicitly labeled Cached GPS, never Live GPS)
        val cachedLoc = PrefsHelper.getLastLocation(context)

        if (osBest != null && (cachedLoc == null || osBest.time >= cachedLoc.timeMs)) {
            PrefsHelper.saveLastLocation(context, osBest.latitude, osBest.longitude, osBest.accuracy, osBest.time)
            val age = PrefsHelper.formatLocationAge(osBest.time)
            sendFormattedReply(context, targetNumber, subId, osBest.latitude, osBest.longitude, osBest.accuracy.toInt(), "Last Known GPS ($age)", template, includeBattery)
        } else if (cachedLoc != null) {
            val age = PrefsHelper.formatLocationAge(cachedLoc.timeMs)
            sendFormattedReply(context, targetNumber, subId, cachedLoc.latitude, cachedLoc.longitude, cachedLoc.accuracy.toInt(), "Cached GPS ($age)", template, includeBattery)
        } else {
            val bat = SmsDispatcher.getBatteryPercentage(context)
            val status = if (!isGpsEnabled) "GPS OFF" else "No satellite lock indoors"
            val msg = "Location request received ($status, Bat: $bat%)."
            PrefsHelper.get(context).edit().putString("last_reply_preview", msg).apply()
            SmsDispatcher.sendSms(context, targetNumber, msg, subId)
        }
    }

    private fun sendFormattedReply(
        context: Context,
        targetNumber: String,
        subId: Int,
        latitude: Double,
        longitude: Double,
        accuracyMeters: Int,
        sourceLabel: String,
        template: String,
        includeBattery: Boolean
    ) {
        val lat = String.format(Locale.US, "%.6f", latitude)
        val lng = String.format(Locale.US, "%.6f", longitude)
        val mapsUrl = "https://maps.google.com/?q=$lat,$lng"
        val batteryPct = SmsDispatcher.getBatteryPercentage(context)

        var replyText = template
            .replace("{maps_url}", mapsUrl)
            .replace("{lat}", lat)
            .replace("{lng}", lng)
            .replace("{accuracy}", "${accuracyMeters}m")
            .replace("{battery}", "$batteryPct%")

        if (includeBattery && !template.contains("{battery}")) {
            replyText += " (Bat: $batteryPct%)"
        }
        replyText += " [$sourceLabel]"

        PrefsHelper.get(context).edit().putString("last_reply_preview", replyText).apply()
        SmsDispatcher.sendSms(context, targetNumber, replyText, subId)
    }
}
