package app.locationreply.mobile

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class CachedLocation(
    val latitude: Double,
    val longitude: Double,
    val accuracy: Float,
    val timeMs: Long
)

/**
 * Shared storage helper ensuring that MainActivity, SmsRequestReceiver,
 * LocationService, and SmsStatusReceiver all read and write from the EXACT SAME preferences file.
 * Uses Device Protected Storage Context so triggers can be received and answered
 * even before the user enters their PIN after a phone reboot (Direct Boot mode).
 */
object PrefsHelper {
    private const val PREFS_NAME = "location_reply_prefs"
    private const val KEY_ACTIVITY_LOG = "activity_log"
    private const val KEY_RETRIED_MESSAGES = "retried_sms_messages"
    private const val RETRY_RECORD_TTL_MS = 24L * 60L * 60L * 1000L
    private const val MAX_RETRY_RECORDS = 50

    fun get(context: Context): SharedPreferences {
        val storageContext = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            context.createDeviceProtectedStorageContext()
        } else {
            context
        }
        return storageContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    /**
     * Migrates or synchronizes any settings saved in standard credential storage
     * to device-protected storage so they are immediately available in the background.
     */
    fun sync(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                val directBoot = context.createDeviceProtectedStorageContext()
                val directPrefs = directBoot.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val standardPrefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

                if (standardPrefs.all.isNotEmpty() && directPrefs.all.isEmpty()) {
                    val editor = directPrefs.edit()
                    for ((k, v) in standardPrefs.all) {
                        when (v) {
                            is Boolean -> editor.putBoolean(k, v)
                            is String -> editor.putString(k, v)
                            is Int -> editor.putInt(k, v)
                            is Long -> editor.putLong(k, v)
                            is Float -> editor.putFloat(k, v)
                        }
                    }
                    editor.apply()
                }
            } catch (ignored: Exception) {
                // Silently ignore sync failure (e.g., locked Direct Boot state)
            }
        }
    }

    fun saveLastLocation(context: Context, lat: Double, lng: Double, accuracy: Float, timeMs: Long) {
        try {
            get(context).edit()
                .putString("cached_lat", lat.toString())
                .putString("cached_lng", lng.toString())
                .putFloat("cached_accuracy", accuracy)
                .putLong("cached_time", timeMs)
                .apply()
        } catch (ignored: Exception) {
        }
    }

    fun getLastLocation(context: Context): CachedLocation? {
        return try {
            val prefs = get(context)
            val lat = prefs.getString("cached_lat", null)?.toDoubleOrNull() ?: return null
            val lng = prefs.getString("cached_lng", null)?.toDoubleOrNull() ?: return null
            val accuracy = prefs.getFloat("cached_accuracy", 50f)
            val timeMs = prefs.getLong("cached_time", 0L)
            CachedLocation(lat, lng, accuracy, timeMs)
        } catch (e: Exception) {
            null
        }
    }

    fun formatLocationAge(timeMs: Long): String {
        if (timeMs <= 0L) return "cached"
        val diffSec = ((System.currentTimeMillis() - timeMs) / 1000L).coerceAtLeast(0L)
        return when {
            diffSec < 60L -> "just now"
            diffSec < 3600L -> "${diffSec / 60L}m ago"
            diffSec < 86400L -> "${diffSec / 3600L}h ago"
            else -> "${diffSec / 86400L}d ago"
        }
    }

    @Synchronized
    fun appendLog(context: Context, message: String) {
        try {
            val prefs = get(context)
            val timeStr = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
            val entry = "[$timeStr] $message"
            val existing = prefs.getString(KEY_ACTIVITY_LOG, "") ?: ""
            val lines = if (existing.isBlank()) mutableListOf() else existing.split("\n").toMutableList()
            lines.add(0, entry)
            val trimmed = lines.take(15).joinToString("\n")
            prefs.edit().putString(KEY_ACTIVITY_LOG, trimmed).apply()
        } catch (ignored: Exception) {
        }
    }

    fun getLogs(context: Context): String {
        return try {
            get(context).getString(KEY_ACTIVITY_LOG, "") ?: ""
        } catch (e: Exception) {
            ""
        }
    }

    fun clearLogs(context: Context) {
        try {
            get(context).edit().putString(KEY_ACTIVITY_LOG, "").apply()
        } catch (ignored: Exception) {
        }
    }

    fun getLastTriggerTime(context: Context, senderKey: String): Long {
        return try {
            get(context).getLong("last_trigger_$senderKey", 0L)
        } catch (e: Exception) {
            0L
        }
    }

    fun recordTriggerTime(context: Context, senderKey: String, timeMs: Long) {
        try {
            get(context).edit().putLong("last_trigger_$senderKey", timeMs).apply()
        } catch (ignored: Exception) {
        }
    }

    /**
     * Atomically checks whether a messageId has already been retried and persists the record
     * so retries cannot create an infinite loop even across process kills/restarts.
     * Returns true ONLY for the first retry attempt; false if already retried.
     */
    @Synchronized
    fun tryMarkMessageRetried(context: Context, messageId: String): Boolean {
        if (messageId.isBlank()) return false
        return try {
            val prefs = get(context)
            val now = System.currentTimeMillis()
            val raw = prefs.getString(KEY_RETRIED_MESSAGES, "") ?: ""
            val activeEntries = LinkedHashMap<String, Long>()
            if (raw.isNotBlank()) {
                for (token in raw.split(",")) {
                    val sep = token.indexOf(':')
                    if (sep > 0) {
                        val id = token.substring(0, sep)
                        val ts = token.substring(sep + 1).toLongOrNull() ?: 0L
                        if (id.isNotBlank() && now - ts <= RETRY_RECORD_TTL_MS) {
                            activeEntries[id] = ts
                        }
                    }
                }
            }
            if (activeEntries.containsKey(messageId)) {
                return false
            }
            activeEntries[messageId] = now
            val trimmed = activeEntries.entries
                .sortedByDescending { it.value }
                .take(MAX_RETRY_RECORDS)
                .joinToString(",") { "${it.key}:${it.value}" }
            prefs.edit().putString(KEY_RETRIED_MESSAGES, trimmed).commit()
            true
        } catch (e: Exception) {
            false
        }
    }

    fun hasMessageBeenRetried(context: Context, messageId: String): Boolean {
        if (messageId.isBlank()) return false
        return try {
            val prefs = get(context)
            val now = System.currentTimeMillis()
            val raw = prefs.getString(KEY_RETRIED_MESSAGES, "") ?: ""
            if (raw.isBlank()) return false
            raw.split(",").any { token ->
                val sep = token.indexOf(':')
                if (sep <= 0) return@any false
                val id = token.substring(0, sep)
                val ts = token.substring(sep + 1).toLongOrNull() ?: 0L
                id == messageId && (now - ts <= RETRY_RECORD_TTL_MS)
            }
        } catch (e: Exception) {
            false
        }
    }
}
