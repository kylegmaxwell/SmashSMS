package com.smashsms.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import android.util.Log
import com.smashsms.data.AllowedSender
import com.smashsms.data.DecisionLogDao
import com.smashsms.data.DecisionLogRecorder
import com.smashsms.data.FilterPreferences
import com.smashsms.data.QuarantinedMessage
import com.smashsms.data.RuleStatsTracker
import com.smashsms.data.SmashSmsDatabase
import com.smashsms.filter.ContactChecker
import com.smashsms.filter.MessageFilterEvaluator
import com.smashsms.filter.TelephonyMessageLookup
import com.smashsms.shizuku.ShizukuHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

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

        val candidates = groupedBodies.map { (sender, bodyBuilder) ->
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
                val config = MessageFilterEvaluator.FilterConfig(
                    allowVerifiedBusinesses = FilterPreferences.isAllowVerifiedBusinessesEnabled(appContext),
                    blockUnknownImages = FilterPreferences.isBlockUnknownImagesEnabled(appContext),
                    allowedSenders = db.allowedSenderDao().getAll(),
                    allowedKeywords = db.allowedKeywordDao().getEnabled(),
                    customKeywords = db.customKeywordDao().getEnabled(),
                    isContact = { num, disp -> ContactChecker.isSavedContact(appContext, num, disp) },
                )

                val dao = db.quarantinedMessageDao()
                val decisionLogDao = db.decisionLogDao()
                val ruleStatDao = db.ruleStatDao()
                val shizukuAvailable = ShizukuHelper.hasPermission()

                for (item in candidates) {
                    val input = MessageFilterEvaluator.FilterInput(
                        senderNumber = item.sender.takeIf { ContactChecker.looksLikePhoneNumber(it) },
                        senderDisplay = item.sender,
                        telephonyBody = item.body,
                    )
                    when (val result = MessageFilterEvaluator.evaluateSync(input, config)) {
                        is MessageFilterEvaluator.EvaluationResult.Blocked -> {
                            val deleted = if (shizukuAvailable) {
                                val matchingIds = TelephonyMessageLookup.awaitMatchingSmsIds(
                                    context = appContext,
                                    sender = item.sender,
                                    body = item.body,
                                    timestampMs = item.timestamp,
                                    windowMs = MATCH_WINDOW_MS,
                                    timeoutMs = TelephonyMessageLookup.DEFAULT_AWAIT_TIMEOUT_MS,
                                )
                                var anyDeleted = false
                                for (smsId in matchingIds) {
                                    if (ShizukuHelper.deleteSmsById(smsId, appContext)) {
                                        anyDeleted = true
                                    }
                                }
                                anyDeleted
                            } else {
                                false
                            }

                            val normalizedSender = AllowedSender.normalize(item.sender)
                            val existing = dao.getRecent((item.timestamp - DEDUP_WINDOW_MS).coerceAtLeast(0L))
                                .firstOrNull {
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
                                        matchedRule = result.matchedRule,
                                        source = "SMS",
                                        deletedFromTelephony = deleted,
                                    ),
                                )
                                ruleStatDao.incrementBlocked(result.matchedRule, item.timestamp)
                            }
                            DecisionLogRecorder.record(
                                dao = decisionLogDao,
                                timestamp = item.timestamp,
                                source = "SMS",
                                sender = item.sender,
                                body = item.body,
                                outcome = DecisionLogDao.OUTCOME_BLOCKED,
                                reason = result.matchedRule,
                                usedFallback = false,
                                deletedFromTelephony = deleted,
                            )
                            Log.i(
                                TAG,
                                "SMS decision: outcome=BLOCKED rule=${result.matchedRule} len=${item.body.length} deleted=$deleted",
                            )
                        }

                        is MessageFilterEvaluator.EvaluationResult.Allowed -> {
                            if (DecisionLogRecorder.shouldRecord(result)) {
                                DecisionLogRecorder.record(
                                    dao = decisionLogDao,
                                    timestamp = item.timestamp,
                                    source = "SMS",
                                    sender = item.sender,
                                    body = item.body,
                                    outcome = DecisionLogDao.OUTCOME_ALLOWED,
                                    reason = result.detail,
                                    usedFallback = false,
                                    deletedFromTelephony = false,
                                )
                            }
                            Log.i(
                                TAG,
                                "SMS decision: outcome=ALLOWED reason=${result.reason.label} len=${item.body.length}",
                            )
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed handling incoming SMS", e)
            } finally {
                pendingResult.finish()
                scope.cancel()
            }
        }
    }

    companion object {
        private const val TAG = "SmsReceiver"
        private const val DEDUP_WINDOW_MS = 15_000L
        internal const val MATCH_WINDOW_MS = TelephonyMessageLookup.SMS_MATCH_WINDOW_MS

        internal fun selectMatchingSmsIds(
            rows: List<TelephonySmsRow>,
            targetSender: String,
            targetBody: String,
            targetTimestampMs: Long,
            windowMs: Long = MATCH_WINDOW_MS,
        ): List<Long> = TelephonyMessageLookup.selectMatchingSmsIds(
            rows = rows.map {
                TelephonyMessageLookup.TelephonySmsRow(
                    id = it.id,
                    sender = it.sender,
                    body = it.body,
                    timestamp = it.timestamp,
                )
            },
            targetSender = targetSender,
            targetBody = targetBody,
            targetTimestampMs = targetTimestampMs,
            windowMs = windowMs,
        )
    }
}
