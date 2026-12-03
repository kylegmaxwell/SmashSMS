package com.smashsms.filter

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Telephony
import android.util.Log
import androidx.core.content.ContextCompat
import com.smashsms.data.AllowedSender
import com.smashsms.data.CustomKeyword
import com.smashsms.data.QuarantinedMessage
import com.smashsms.data.RuleStatsTracker
import com.smashsms.data.SmashSmsDatabase
import com.smashsms.service.SpamNotificationListenerService
import com.smashsms.shizuku.ShizukuHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs

object RecentMessageScanner {
    private const val TAG = "RecentMessageScanner"
    const val DEFAULT_LOOKBACK_MS = 24L * 60L * 60L * 1000L
    internal const val DEDUP_WINDOW_MS = 60_000L

    data class SmsCandidate(
        val id: Long,
        val sender: String,
        val body: String,
        val timestamp: Long,
    )

    sealed interface ScanDecision {
        data class QuarantineNew(
            val candidate: SmsCandidate,
            val matchedRule: String,
        ) : ScanDecision

        data class DeleteExistingOnly(
            val candidate: SmsCandidate,
            val existing: QuarantinedMessage,
        ) : ScanDecision
    }

    data class ScanSummary(
        val scannedSmsCount: Int,
        val quarantinedSmsCount: Int,
        val deletedSmsCount: Int,
        val dismissedNotificationsCount: Int,
        val newlyQuarantinedNotificationsCount: Int,
        val missingSmsPermission: Boolean = false,
        val shizukuAvailable: Boolean = false,
    ) {
        val totalNewSpamCount: Int
            get() = quarantinedSmsCount + newlyQuarantinedNotificationsCount
    }

    internal fun planScanDecisions(
        candidates: List<SmsCandidate>,
        allowedSenders: List<AllowedSender>,
        customKeywords: List<CustomKeyword>,
        existingQuarantined: List<QuarantinedMessage>,
        isContact: (String) -> Boolean,
        dedupWindowMs: Long = DEDUP_WINDOW_MS,
    ): List<ScanDecision> {
        val decisions = mutableListOf<ScanDecision>()
        val seenInBatch = existingQuarantined.toMutableList()
        val contactCache = HashMap<String, Boolean>()

        for (candidate in candidates) {
            val sender = candidate.sender.trim()
            val body = candidate.body
            if (sender.isEmpty() || body.isBlank()) continue

            val normalizedSender = AllowedSender.normalize(sender)
            val contactMatch = contactCache.getOrPut(normalizedSender.ifEmpty { sender }) {
                isContact(sender)
            }
            if (contactMatch) continue

            if (allowedSenders.any { it.matches(sender) }) continue

            val match = SpamDetector.detect(body, customKeywords)
            if (!match.isSpam) continue
            val matchedRule = match.matchedRule ?: "Unknown"

            val existing = seenInBatch.firstOrNull {
                AllowedSender.normalize(it.sender) == normalizedSender &&
                    it.body == body &&
                    abs(it.timestamp - candidate.timestamp) <= dedupWindowMs
            }

            if (existing != null) {
                if (!existing.deletedFromTelephony) {
                    decisions += ScanDecision.DeleteExistingOnly(
                        candidate = candidate.copy(sender = sender),
                        existing = existing,
                    )
                }
            } else {
                val normalizedCandidate = candidate.copy(sender = sender)
                decisions += ScanDecision.QuarantineNew(
                    candidate = normalizedCandidate,
                    matchedRule = matchedRule,
                )
                seenInBatch += QuarantinedMessage(
                    sender = sender,
                    body = body,
                    timestamp = candidate.timestamp,
                    matchedRule = matchedRule,
                    source = SOURCE_SCAN_24H,
                    deletedFromTelephony = true,
                )
            }
        }
        return decisions
    }

    suspend fun scanRecentMessages(
        context: Context,
        lookbackMs: Long = DEFAULT_LOOKBACK_MS,
        nowMs: Long = System.currentTimeMillis(),
    ): ScanSummary = withContext(Dispatchers.IO) {
        val cutoffTimestamp = (nowMs - lookbackMs).coerceAtLeast(0L)
        val hasReadSms = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_SMS,
        ) == PackageManager.PERMISSION_GRANTED
        val shizukuAvailable = ShizukuHelper.hasPermission()

        var scannedCount = 0
        var quarantinedCount = 0
        var deletedCount = 0

        if (hasReadSms) {
            val candidates = queryInboxSince(context, cutoffTimestamp)
            scannedCount = candidates.size

            if (candidates.isNotEmpty()) {
                val db = SmashSmsDatabase.getInstance(context.applicationContext)
                RuleStatsTracker.syncVersionIfNeeded(context.applicationContext, db)
                val dao = db.quarantinedMessageDao()
                val ruleStatDao = db.ruleStatDao()
                val allowedSenders = db.allowedSenderDao().getAll()
                val customKeywords = db.customKeywordDao().getEnabled()
                val existingRecent = dao.getRecent((cutoffTimestamp - DEDUP_WINDOW_MS).coerceAtLeast(0L))

                val decisions = planScanDecisions(
                    candidates = candidates,
                    allowedSenders = allowedSenders,
                    customKeywords = customKeywords,
                    existingQuarantined = existingRecent,
                    isContact = { sender -> ContactChecker.isContact(context, sender) },
                )

                for (decision in decisions) {
                    when (decision) {
                        is ScanDecision.QuarantineNew -> {
                            val item = decision.candidate
                            val deleted = if (shizukuAvailable) {
                                ShizukuHelper.deleteSmsById(item.id)
                            } else {
                                false
                            }
                            dao.insert(
                                QuarantinedMessage(
                                    sender = item.sender,
                                    body = item.body,
                                    timestamp = item.timestamp,
                                    matchedRule = decision.matchedRule,
                                    source = SOURCE_SCAN_24H,
                                    deletedFromTelephony = deleted,
                                ),
                            )
                            ruleStatDao.incrementBlocked(decision.matchedRule, item.timestamp)
                            quarantinedCount++
                            if (deleted) deletedCount++
                        }
                        is ScanDecision.DeleteExistingOnly -> {
                            if (shizukuAvailable) {
                                val deleted = ShizukuHelper.deleteSmsById(decision.candidate.id)
                                if (deleted) {
                                    dao.updateDeliveryStatus(
                                        id = decision.existing.id,
                                        sender = decision.candidate.sender,
                                        source = decision.existing.source,
                                        deletedFromTelephony = true,
                                    )
                                    deletedCount++
                                }
                            }
                        }
                    }
                }
            }
        }

        val notificationSweep = SpamNotificationListenerService.sweepRecentActiveNotifications(cutoffTimestamp)

        ScanSummary(
            scannedSmsCount = scannedCount,
            quarantinedSmsCount = quarantinedCount,
            deletedSmsCount = deletedCount,
            dismissedNotificationsCount = notificationSweep.dismissedCount,
            newlyQuarantinedNotificationsCount = notificationSweep.newlyQuarantinedCount,
            missingSmsPermission = !hasReadSms,
            shizukuAvailable = shizukuAvailable,
        )
    }

    private fun queryInboxSince(context: Context, cutoffTimestamp: Long): List<SmsCandidate> {
        val results = mutableListOf<SmsCandidate>()
        try {
            context.contentResolver.query(
                Telephony.Sms.Inbox.CONTENT_URI,
                arrayOf(
                    Telephony.Sms._ID,
                    Telephony.Sms.ADDRESS,
                    Telephony.Sms.BODY,
                    Telephony.Sms.DATE,
                ),
                "${Telephony.Sms.DATE} >= ?",
                arrayOf(cutoffTimestamp.toString()),
                "${Telephony.Sms.DATE} DESC",
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndex(Telephony.Sms._ID)
                val addrIdx = cursor.getColumnIndex(Telephony.Sms.ADDRESS)
                val bodyIdx = cursor.getColumnIndex(Telephony.Sms.BODY)
                val dateIdx = cursor.getColumnIndex(Telephony.Sms.DATE)
                while (cursor.moveToNext()) {
                    val id = if (idIdx >= 0) cursor.getLong(idIdx) else continue
                    val sender = if (addrIdx >= 0) cursor.getString(addrIdx).orEmpty() else ""
                    val body = if (bodyIdx >= 0) cursor.getString(bodyIdx).orEmpty() else ""
                    val date = if (dateIdx >= 0) cursor.getLong(dateIdx) else 0L
                    if (sender.isNotBlank() && body.isNotBlank()) {
                        results += SmsCandidate(
                            id = id,
                            sender = sender,
                            body = body,
                            timestamp = date,
                        )
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed querying recent inbox SMS", e)
        }
        return results
    }

    const val SOURCE_SCAN_24H = "Scan (24h)"
}
