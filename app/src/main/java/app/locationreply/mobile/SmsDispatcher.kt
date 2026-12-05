package app.locationreply.mobile

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import android.util.Log
import androidx.core.content.ContextCompat
import java.util.UUID

/**
 * Robust SMS dispatcher supporting Dual SIM cards (Jio, Airtel, Vi, BSNL, Samsung One UI, etc.),
 * multipart SMS (> 160 characters), strict sender address validation, canonical phone normalization,
 * collision-free PendingIntent segment identities across process restarts, and full multipart
 * carrier delivery verification across Android 7 through Android 15+.
 */
object SmsDispatcher {
    private const val TAG = "SmsDispatcher"

    // Validates the ORIGINAL raw sender address BEFORE stripping characters:
    // Allows optional leading '+', digits, spaces, hyphens, parentheses, and dots ONLY.
    // Explicitly rejects alphabetic/alphanumeric sender IDs (e.g. VM-HDFCBK, AD-123456, INFO999).
    private val ALLOWED_RAW_PHONE_REGEX = Regex("^\\+?[0-9\\s().-]+\$")
    private val PURE_SHORT_CODE_REGEX = Regex("^[0-9]{5,6}\$")

    /**
     * Removes invisible Unicode directional/format marks (LRM, RLM, LRE, PDF, BOM) and normalizes NBSP
     * without stripping letters or invalid punctuation so validation inspects the true raw address.
     */
    private fun stripInvisibleMarks(raw: String): String {
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            if (Character.getType(ch).toByte() == Character.FORMAT) continue
            if (ch == 0x00A0.toChar()) {
                sb.append(' ')
            } else {
                sb.append(ch)
            }
        }
        return sb.toString().trim()
    }

    /**
     * Validates the ORIGINAL sender address BEFORE normalization.
     * Rejects empty addresses, alphanumeric sender IDs (e.g., VM-HDFCBK, AD-123456, INFO999),
     * invalid characters, mid-string '+', and malformed/too-short numbers.
     * Supports legitimate international E.164 (+7..15 digits), local numbers (7..15 digits),
     * and pure numeric short codes (5..6 digits).
     */
    fun isValidReplyableAddress(raw: String?): Boolean {
        if (raw.isNullOrBlank()) return false
        val trimmed = stripInvisibleMarks(raw)
        if (trimmed.isEmpty() || !ALLOWED_RAW_PHONE_REGEX.matches(trimmed)) {
            return false
        }
        val hasPlus = trimmed.startsWith("+")
        val rest = if (hasPlus) trimmed.substring(1) else trimmed
        if (rest.contains('+')) {
            return false
        }
        val digits = rest.filter { it.isDigit() }
        if (hasPlus) {
            return digits.length in 7..15 && !digits.startsWith("0")
        }
        if (PURE_SHORT_CODE_REGEX.matches(trimmed)) {
            return true
        }
        if (digits.startsWith("00") && digits.length >= 9) {
            val intlDigits = digits.substring(2)
            return intlDigits.length in 7..15 && !intlDigits.startsWith("0")
        }
        return digits.length in 7..15
    }

    /**
     * Normalizes a validated replyable address for SmsManager dispatch.
     * Returns null if the original address is invalid or alphanumeric.
     */
    fun normalizeForSmsSend(raw: String?): String? {
        if (!isValidReplyableAddress(raw)) return null
        val trimmed = stripInvisibleMarks(raw!!)
        val hasPlus = trimmed.startsWith("+")
        val digits = trimmed.filter { it.isDigit() }
        return when {
            hasPlus -> "+$digits"
            digits.startsWith("00") && digits.length >= 9 -> "+${digits.substring(2)}"
            else -> digits
        }
    }

    /**
     * Canonicalizes a COMPLETE phone number for strict exact-match whitelist comparison.
     * - Validates the original address BEFORE normalization (rejects alphanumeric IDs & invalid chars).
     * - Rejects short codes and partial numbers (< 7 digits or > 15 digits).
     * - Converts '00' international prefix to '+'.
     * - Normalizes Indian +91, 91+10d, 0+10d, and bare 10-digit numbers to '+91XXXXXXXXXX'.
     * - Preserves full E.164 '+<digits>' for all other international numbers.
     * - Returns null for any invalid or incomplete number.
     */
    fun normalizeForWhitelist(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val trimmed = stripInvisibleMarks(raw)
        if (trimmed.isEmpty() || !ALLOWED_RAW_PHONE_REGEX.matches(trimmed)) {
            return null
        }
        val hasPlus = trimmed.startsWith("+")
        val rest = if (hasPlus) trimmed.substring(1) else trimmed
        if (rest.contains('+')) {
            return null
        }

        var digits = rest.filter { it.isDigit() }
        var isInternational = hasPlus

        if (!isInternational && digits.startsWith("00") && digits.length >= 9) {
            isInternational = true
            digits = digits.substring(2)
        }

        if (digits.length !in 7..15) {
            return null
        }

        if (isInternational) {
            if (digits.startsWith("0")) return null
            return "+$digits"
        }

        // Strict full-number Indian +91 <-> 10-digit local equivalence:
        if (digits.length == 12 && digits.startsWith("91")) {
            return "+$digits"
        }
        if (digits.length == 11 && digits.startsWith("0") && !digits.startsWith("00")) {
            return "+91${digits.substring(1)}"
        }
        if (digits.length == 10 && !digits.startsWith("0")) {
            return "+91$digits"
        }

        return digits
    }

    /**
     * Canonical sender key for per-sender cooldown tracking so '+919876543210' and '9876543210'
     * share a single cooldown bucket.
     */
    fun normalizeForCooldown(raw: String?): String {
        return normalizeForWhitelist(raw) ?: normalizeForSmsSend(raw) ?: ""
    }

    fun sendSms(
        context: Context,
        targetNumber: String,
        text: String,
        subId: Int = -1,
        isRetry: Boolean = false,
        originalMessageId: String? = null
    ): Boolean {
        if (targetNumber == "LOCAL_TEST_DEVICE") {
            Log.i(TAG, "Simulated SMS to $targetNumber: $text")
            PrefsHelper.appendLog(context, "Local GPS test result ready")
            return true
        }

        // Validate ORIGINAL destination address BEFORE any normalization
        val cleanTarget = normalizeForSmsSend(targetNumber)
        if (cleanTarget == null) {
            Log.e(TAG, "Refusing to send SMS: invalid or alphanumeric address '$targetNumber'")
            PrefsHelper.appendLog(context, "Blocked SMS send: invalid/alphanumeric address '$targetNumber'")
            return false
        }

        val hasSendSms = ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED
        if (!hasSendSms) {
            Log.e(TAG, "Cannot send SMS: android.permission.SEND_SMS is not granted.")
            PrefsHelper.appendLog(context, "Error: SEND_SMS permission missing")
            return false
        }

        val messageId = UUID.randomUUID().toString()
        val rootMessageId = originalMessageId?.takeIf { it.isNotBlank() } ?: messageId

        return try {
            val (smsManager, usedSubId) = resolveSmsManager(context, if (isRetry) -1 else subId)
            val parts = smsManager.divideMessage(text)
            val totalParts = parts.size.coerceAtLeast(1)
            if (parts.size > 1) {
                val sentIntents = ArrayList<PendingIntent>(parts.size)
                for (i in parts.indices) {
                    sentIntents.add(createSentPendingIntent(context, cleanTarget, text, usedSubId, isRetry, rootMessageId, messageId, totalParts, i))
                }
                smsManager.sendMultipartTextMessage(cleanTarget, null, parts, sentIntents, null)
            } else {
                val sentIntent = createSentPendingIntent(context, cleanTarget, text, usedSubId, isRetry, rootMessageId, messageId, 1, 0)
                smsManager.sendTextMessage(cleanTarget, null, text, sentIntent, null)
            }
            Log.i(TAG, "SMS queued for $cleanTarget (msgId=${messageId.take(8)}, parts=$totalParts, usedSubId=$usedSubId, retry=$isRetry)")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Exception while queuing SMS to $cleanTarget (subId=$subId): ${e.message}", e)
            PrefsHelper.appendLog(context, "SMS dispatch error (${e.javaClass.simpleName}): ${e.message}")
            if (isRetry || !PrefsHelper.tryMarkMessageRetried(context, rootMessageId)) return false
            // Immediate synchronous fallback with pure default SmsManager (recorded persistently to prevent loops)
            try {
                val fallbackManager = getPureDefaultSmsManager(context)
                val fallbackMessageId = UUID.randomUUID().toString()
                val parts = fallbackManager.divideMessage(text)
                val totalParts = parts.size.coerceAtLeast(1)
                if (parts.size > 1) {
                    val sentIntents = ArrayList<PendingIntent>(parts.size)
                    for (i in parts.indices) {
                        sentIntents.add(createSentPendingIntent(context, cleanTarget, text, -1, true, rootMessageId, fallbackMessageId, totalParts, i))
                    }
                    fallbackManager.sendMultipartTextMessage(cleanTarget, null, parts, sentIntents, null)
                } else {
                    val sentIntent = createSentPendingIntent(context, cleanTarget, text, -1, true, rootMessageId, fallbackMessageId, 1, 0)
                    fallbackManager.sendTextMessage(cleanTarget, null, text, sentIntent, null)
                }
                true
            } catch (ex: Exception) {
                Log.e(TAG, "Fallback SMS send also failed: ${ex.message}", ex)
                PrefsHelper.appendLog(context, "Fallback SMS failed: ${ex.message}")
                false
            }
        }
    }

    private fun createSentPendingIntent(
        context: Context,
        targetNumber: String,
        text: String,
        subId: Int,
        isRetry: Boolean,
        originalMessageId: String,
        messageId: String,
        totalParts: Int,
        partIndex: Int
    ): PendingIntent {
        // Unique URI per (messageId, partIndex) guarantees a collision-free PendingIntent identity
        // under Android's Intent.filterEquals() matching even across process kills and restarts.
        val uniqueSegmentUri = Uri.Builder()
            .scheme("locationreply")
            .authority("sms-sent")
            .appendPath(messageId)
            .appendPath(partIndex.toString())
            .build()

        val intent = Intent(context, SmsStatusReceiver::class.java).apply {
            action = "app.locationreply.mobile.SMS_SENT"
            data = uniqueSegmentUri
            putExtra("target_number", targetNumber)
            putExtra("sms_text", text)
            putExtra("sub_id", subId)
            putExtra("is_retry", isRetry)
            putExtra("original_message_id", originalMessageId)
            putExtra("message_id", messageId)
            putExtra("total_parts", totalParts)
            putExtra("part_index", partIndex)
        }
        val reqCode = ("$messageId:$partIndex").hashCode() and 0x7FFFFFFF
        return PendingIntent.getBroadcast(
            context,
            reqCode,
            intent,
            PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun getPureDefaultSmsManager(context: Context): SmsManager {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.getSystemService(SmsManager::class.java)
                ?: @Suppress("DEPRECATION") SmsManager.getDefault()
        } else {
            @Suppress("DEPRECATION")
            SmsManager.getDefault()
        }
    }

    private fun resolveSmsManager(context: Context, subId: Int): Pair<SmsManager, Int> {
        val defaultSmsSubId = try {
            SubscriptionManager.getDefaultSmsSubscriptionId()
        } catch (e: Exception) {
            SubscriptionManager.INVALID_SUBSCRIPTION_ID
        }

        // Valid Android subscription IDs are strictly positive (> 0); never pass slot index 0
        val resolvedSubId = when {
            subId > 0 && subId != SubscriptionManager.INVALID_SUBSCRIPTION_ID -> subId
            defaultSmsSubId > 0 && defaultSmsSubId != SubscriptionManager.INVALID_SUBSCRIPTION_ID -> defaultSmsSubId
            else -> -1
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val baseManager = context.getSystemService(SmsManager::class.java)
            if (baseManager != null) {
                if (resolvedSubId > 0) {
                    return Pair(baseManager.createForSubscriptionId(resolvedSubId), resolvedSubId)
                }
                return Pair(baseManager, -1)
            }
        } else if (resolvedSubId > 0) {
            @Suppress("DEPRECATION")
            return Pair(SmsManager.getSmsManagerForSubscriptionId(resolvedSubId), resolvedSubId)
        }

        return Pair(getPureDefaultSmsManager(context), -1)
    }

    fun getBatteryPercentage(context: Context): Int {
        return try {
            val ifilter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
            val batteryStatus: Intent? = context.registerReceiver(null, ifilter)
            val level = batteryStatus?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = batteryStatus?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            if (level >= 0 && scale > 0) ((level.toFloat() / scale.toFloat()) * 100).toInt() else 0
        } catch (e: Exception) {
            0
        }
    }
}
