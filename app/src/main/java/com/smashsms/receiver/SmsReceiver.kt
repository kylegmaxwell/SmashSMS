package com.smashsms.receiver

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Telephony
import android.util.Log
import androidx.core.content.ContextCompat
import com.smashsms.data.AllowedSender
import com.smashsms.data.FilterPreferences
import com.smashsms.data.QuarantinedMessage
import com.smashsms.data.RuleStatsTracker
import com.smashsms.data.SmashSmsDatabase
import com.smashsms.filter.ContactChecker
import com.smashsms.filter.SpamDetector
import com.smashsms.filter.VerifiedBusinessDetector
import com.smashsms.shizuku.ShizukuHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.time.Duration.Companion.milliseconds

class SmsReceiver : BroadcastReceiver() {

    private data class CandidateSms(
        val sender: String,
        val body: String,
        val timestamp: Long,
    )

    internal data class TelephonySmsRow(
        val id: Long,
        val sender: String,
        val body: String,
        val timestamp: Long,
    )

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return

        val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent)
        if (messages.isNullOrEmpty()) return

        // Reassemble multi-part SMS PDUs grouped by originating sender.
        val groupedBodies = linkedMapOf<String, StringBuilder>()
        val timestamps = hashMapOf<String, Long>()
        for (sms in messages) {
            val sender = sms.originatingAddress?.trim().orEmpty()
            if (sender.isEmpty()) continue
            val bodyPart = sms.displayMessageBody ?: sms.messageBody ?: ""
            groupedBodies.getOrPut(sender) { StringBuilder() }.append(bodyPart)
            timestamps.putIfAbsent(sender, sms.timestampMillis)
        }

        val candidates = groupedBodies.mapNotNull { (sender, bodyBuilder) ->
            if (ContactChecker.isContact(context, sender)) {
                return@mapNotNull null
            }
            CandidateSms(
                sender = sender,
                body = bodyBuilder.toString(),
                timestamp = timestamps[sender] ?: System.currentTimeMillis(),
            )
        }

        if (candidates.isEmpty()) return

        val appContext = context.applicationContext
        val pendingResult = goAsync()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope.launch {
            try {
                val db = SmashSmsDatabase.getInstance(appContext)
                RuleStatsTracker.syncVersionIfNeeded(appContext, db)
                val allowedSenders = db.allowedSenderDao().getAll()
                val allowedKeywords = db.allowedKeywordDao().getEnabled()
                val customKeywords = db.customKeywordDao().getEnabled()
                val allowVerifiedBusinesses = FilterPreferences.isAllowVerifiedBusinessesEnabled(appContext)

                val spamMatches = candidates.mapNotNull { candidate ->
                    if (allowVerifiedBusinesses &&
                        VerifiedBusinessDetector.isVerifiedBusiness(
                            senderNumber = candidate.sender.takeIf { ContactChecker.looksLikePhoneNumber(it) },
                            senderDisplay = candidate.sender,
                        )
                    ) {
                        return@mapNotNull null
                    }
                    if (allowedSenders.any { it.matches(candidate.sender) }) {
                        return@mapNotNull null
                    }
                    if (SpamDetector.isAllowedByKeyword(candidate.body, candidate.sender, allowedKeywords)) {
                        return@mapNotNull null
                    }
                    val match = SpamDetector.detect(candidate.body, customKeywords, allowedKeywords)
                    if (!match.isSpam) return@mapNotNull null
                    candidate to (match.matchedRule ?: "Unknown")
                }

                if (spamMatches.isEmpty()) return@launch

                // Allow Android's Telephony stack time to persist the incoming SMS row first.
                delay(TELEPHONY_WRITE_DELAY)
                val dao = db.quarantinedMessageDao()
                val ruleStatDao = db.ruleStatDao()
                val shizukuAvailable = ShizukuHelper.hasPermission()

                for ((item, matchedRule) in spamMatches) {
                    val deleted = if (shizukuAvailable) {
                        var matchingIds = findMatchingSmsIds(
                            context = appContext,
                            sender = item.sender,
                            body = item.body,
                            timestampMs = item.timestamp,
                        )
                        if (matchingIds.isEmpty()) {
                            delay(TELEPHONY_RETRY_DELAY)
                            matchingIds = findMatchingSmsIds(
                                context = appContext,
                                sender = item.sender,
                                body = item.body,
                                timestampMs = item.timestamp,
                            )
                        }
                        var anyDeleted = false
                        for (smsId in matchingIds) {
                            if (ShizukuHelper.deleteSmsById(smsId)) {
                                anyDeleted = true
                            }
                        }
                        anyDeleted
                    } else {
                        false
                    }

                    val normalizedSender = AllowedSender.normalize(item.sender)
                    val existing = dao.getRecent(item.timestamp - DEDUP_WINDOW_MS).firstOrNull {
                        AllowedSender.normalize(it.sender) == normalizedSender &&
                            it.body.trim() == item.body.trim()
                    }
                    if (existing != null) {
                        dao.updateDeliveryStatus(
                            id = existing.id,
                            sender = item.sender,
                            source = "SMS",
                            deletedFromTelephony = deleted || existing.deletedFromTelephony,
                        )
                    } else {
                        dao.insert(
                            QuarantinedMessage(
                                sender = item.sender,
                                body = item.body,
                                timestamp = item.timestamp,
                                matchedRule = matchedRule,
                                source = "SMS",
                                deletedFromTelephony = deleted,
                            ),
                        )
                        ruleStatDao.incrementBlocked(matchedRule, item.timestamp)
                    }
                    Log.i(
                        TAG,
                        "Quarantined SMS from ${item.sender} (rule=$matchedRule, deleted=$deleted)",
                    )
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed handling incoming spam SMS", e)
            } finally {
                pendingResult.finish()
                scope.cancel()
            }
        }
    }

    private fun findMatchingSmsIds(
        context: Context,
        sender: String,
        body: String,
        timestampMs: Long,
    ): List<Long> {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_SMS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return emptyList()
        }
        val rows = mutableListOf<TelephonySmsRow>()
        val minDate = (timestampMs - MATCH_WINDOW_MS).coerceAtLeast(0L)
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
                arrayOf(minDate.toString()),
                "${Telephony.Sms.DATE} DESC",
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndex(Telephony.Sms._ID)
                val addrIdx = cursor.getColumnIndex(Telephony.Sms.ADDRESS)
                val bodyIdx = cursor.getColumnIndex(Telephony.Sms.BODY)
                val dateIdx = cursor.getColumnIndex(Telephony.Sms.DATE)
                while (cursor.moveToNext()) {
                    val id = if (idIdx >= 0) cursor.getLong(idIdx) else continue
                    val addr = if (addrIdx >= 0) cursor.getString(addrIdx).orEmpty() else ""
                    val msgBody = if (bodyIdx >= 0) cursor.getString(bodyIdx).orEmpty() else ""
                    val date = if (dateIdx >= 0) cursor.getLong(dateIdx) else 0L
                    rows += TelephonySmsRow(
                        id = id,
                        sender = addr,
                        body = msgBody,
                        timestamp = date,
                    )
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed querying newly arrived SMS by ID", e)
        }
        return selectMatchingSmsIds(
            rows = rows,
            targetSender = sender,
            targetBody = body,
            targetTimestampMs = timestampMs,
        )
    }

    companion object {
        private const val TAG = "SmsReceiver"
        private const val DEDUP_WINDOW_MS = 15_000L
        internal const val MATCH_WINDOW_MS = 120_000L
        private val TELEPHONY_WRITE_DELAY = 1500.milliseconds
        private val TELEPHONY_RETRY_DELAY = 1500.milliseconds

        internal fun selectMatchingSmsIds(
            rows: List<TelephonySmsRow>,
            targetSender: String,
            targetBody: String,
            targetTimestampMs: Long,
            windowMs: Long = MATCH_WINDOW_MS,
        ): List<Long> {
            val targetKey = AllowedSender.normalize(targetSender)
            return rows.filter { row ->
                val rowKey = AllowedSender.normalize(row.sender)
                val senderMatches = if (targetKey.isNotEmpty() && rowKey.isNotEmpty()) {
                    rowKey == targetKey
                } else {
                    row.sender.trim().equals(targetSender.trim(), ignoreCase = true)
                }
                senderMatches &&
                    row.body == targetBody &&
                    abs(row.timestamp - targetTimestampMs) <= windowMs
            }.map { it.id }
        }
    }
}
