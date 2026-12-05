package app.locationreply.mobile

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.telephony.SmsManager
import android.util.Log
import java.util.concurrent.ConcurrentHashMap

/**
 * Receives real carrier confirmation from SmsManager for EVERY segment of single-part and
 * multipart outgoing SMS replies.
 *
 * - Tracks all original segments (0..totalParts-1) per unique message_id in a thread-safe map.
 * - Waits until ALL segment results are accounted for before deciding whether a retry is needed.
 * - Never retries when every segment succeeded.
 * - Never retries a partially delivered multipart SMS (prevents duplicate/corrupted SMS) and
 *   clearly reports partial delivery status.
 * - Retries via the default SIM ONLY on complete failure (0/N parts succeeded on a non-default SIM),
 *   persisting retry attempts via PrefsHelper so an infinite retry loop is impossible even across
 *   process restarts.
 */
class SmsStatusReceiver : BroadcastReceiver() {

    private data class MultipartDeliveryTracker(
        val totalParts: Int,
        val createdAtMs: Long = System.currentTimeMillis(),
        val succeededParts: MutableSet<Int> = mutableSetOf(),
        val failedParts: MutableMap<Int, String> = mutableMapOf()
    )

    companion object {
        private const val TAG = "SmsStatusReceiver"
        private const val TRACKER_TTL_MS = 120_000L
        private val deliveryTrackers = ConcurrentHashMap<String, MultipartDeliveryTracker>()

        private fun pruneStaleTrackers(nowMs: Long) {
            val iterator = deliveryTrackers.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (nowMs - entry.value.createdAtMs > TRACKER_TTL_MS) {
                    iterator.remove()
                }
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        val target = intent.getStringExtra("target_number") ?: return
        val text = intent.getStringExtra("sms_text") ?: ""
        val subId = intent.getIntExtra("sub_id", -1)
        val isRetry = intent.getBooleanExtra("is_retry", false)
        val totalParts = intent.getIntExtra("total_parts", 1).coerceAtLeast(1)
        val partIndex = intent.getIntExtra("part_index", 0).coerceIn(0, totalParts - 1)
        val messageId = intent.getStringExtra("message_id")?.takeIf { it.isNotBlank() }
            ?: "$target:$subId:$isRetry"
        val originalMessageId = intent.getStringExtra("original_message_id")?.takeIf { it.isNotBlank() }
            ?: messageId

        val nowMs = System.currentTimeMillis()
        pruneStaleTrackers(nowMs)

        val simNote = if (subId > 0) "SIM #$subId" else "default SIM"
        val retryNote = if (isRetry) ", retry" else ""
        val tracker = deliveryTrackers.computeIfAbsent(messageId) {
            MultipartDeliveryTracker(totalParts = totalParts, createdAtMs = nowMs)
        }

        var isComplete = false
        var finalSuccessPartsCount = 0
        var finalFailedPartsCount = 0

        synchronized(tracker) {
            // Ignore duplicate broadcasts for an already-accounted segment index
            if (tracker.succeededParts.contains(partIndex) || tracker.failedParts.containsKey(partIndex)) {
                return
            }

            if (resultCode == Activity.RESULT_OK) {
                tracker.succeededParts.add(partIndex)
                if (totalParts > 1) {
                    Log.d(TAG, "SMS part ${partIndex + 1}/$totalParts confirmed for $target ($simNote$retryNote, msgId=${messageId.take(8)})")
                }
            } else {
                val reason = when (resultCode) {
                    SmsManager.RESULT_ERROR_GENERIC_FAILURE -> "Generic failure (check SIM SMS balance/pack)"
                    SmsManager.RESULT_ERROR_NO_SERVICE -> "No cellular signal"
                    SmsManager.RESULT_ERROR_RADIO_OFF -> "Radio OFF / Airplane mode"
                    SmsManager.RESULT_ERROR_NULL_PDU -> "Null PDU"
                    else -> "Error code $resultCode"
                }
                tracker.failedParts[partIndex] = reason
                Log.e(TAG, "SMS part ${partIndex + 1}/$totalParts failed to $target (subId=$subId$retryNote, msgId=${messageId.take(8)}): $reason")
                PrefsHelper.appendLog(
                    context,
                    "SMS part ${partIndex + 1}/$totalParts failed ($reason, $simNote$retryNote)"
                )
            }

            val accountedParts = tracker.succeededParts.size + tracker.failedParts.size
            if (accountedParts >= tracker.totalParts) {
                isComplete = true
                finalSuccessPartsCount = tracker.succeededParts.size
                finalFailedPartsCount = tracker.failedParts.size
                deliveryTrackers.remove(messageId)
            }
        }

        // Wait until ALL segments are accounted for before reporting final status or deciding on retry
        if (!isComplete) return

        val partsLabel = if (totalParts > 1) "$totalParts/$totalParts parts" else "1 part"

        when {
            // 1. Every segment succeeded -> final success, never retry
            finalFailedPartsCount == 0 && finalSuccessPartsCount == totalParts -> {
                Log.i(TAG, "SMS confirmed completely sent ($partsLabel) to $target ($simNote$retryNote)")
                PrefsHelper.appendLog(
                    context,
                    "SMS reply delivered to carrier ($partsLabel, $simNote$retryNote) -> $target"
                )
            }

            // 2. Partial delivery -> some parts already succeeded; NEVER resend full SMS to avoid duplicates
            finalSuccessPartsCount > 0 && finalFailedPartsCount > 0 -> {
                Log.w(
                    TAG,
                    "SMS partial delivery for $target: $finalSuccessPartsCount/$totalParts parts succeeded, $finalFailedPartsCount failed ($simNote$retryNote). Skipping full resend to prevent duplicate SMS."
                )
                PrefsHelper.appendLog(
                    context,
                    "SMS partial delivery: $finalSuccessPartsCount/$totalParts parts sent, $finalFailedPartsCount failed ($simNote$retryNote) -> skipped full resend to avoid duplicates"
                )
            }

            // 3. Complete failure (0/N succeeded) -> safe to retry ONCE via default SIM if not already retried
            else -> {
                val canRetryOnDefaultSim = !isRetry && subId > 0 && text.isNotEmpty()
                if (canRetryOnDefaultSim && PrefsHelper.tryMarkMessageRetried(context, originalMessageId)) {
                    Log.w(TAG, "SMS failed completely (0/$totalParts parts on $simNote). Retrying once via default SIM -> $target")
                    PrefsHelper.appendLog(
                        context,
                        "SMS failed completely (0/$totalParts parts on $simNote) -> retrying once via default SIM..."
                    )
                    SmsDispatcher.sendSms(
                        context = context,
                        targetNumber = target,
                        text = text,
                        subId = -1,
                        isRetry = true,
                        originalMessageId = originalMessageId
                    )
                } else {
                    val retryStatus = if (isRetry || PrefsHelper.hasMessageBeenRetried(context, originalMessageId)) {
                        ", retry exhausted"
                    } else {
                        ""
                    }
                    Log.e(TAG, "SMS delivery failed permanently (0/$totalParts parts on $simNote$retryStatus) -> $target")
                    PrefsHelper.appendLog(
                        context,
                        "SMS delivery failed (0/$totalParts parts on $simNote$retryStatus) -> $target"
                    )
                }
            }
        }
    }
}
