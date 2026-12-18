package com.smashsms.service

import android.app.Notification
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.RingtoneManager
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.VibratorManager
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import com.smashsms.data.AllowedSender
import com.smashsms.data.DecisionLogDao
import com.smashsms.data.DecisionLogRecorder
import com.smashsms.data.FilterPreferences
import com.smashsms.data.MmsMediaBackup
import com.smashsms.data.QuarantinedMessage
import com.smashsms.data.RuleStatsTracker
import com.smashsms.data.SmashSmsDatabase
import com.smashsms.filter.ContactChecker
import com.smashsms.filter.MessageFilterEvaluator
import com.smashsms.filter.TelephonyMessageLookup
import com.smashsms.filter.VerifiedBusinessDetector
import com.smashsms.shizuku.ShizukuHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

class SpamNotificationListenerService : NotificationListenerService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val alertTracker = NotificationGatekeeper.AlertTracker()

    override fun onListenerConnected() {
        super.onListenerConnected()
        activeService = this
    }

    override fun onListenerDisconnected() {
        if (activeService === this) {
            activeService = null
        }
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null || !isEligibleMessagesNotification(sbn)) return

        serviceScope.launch {
            try {
                processNotification(sbn = sbn, isLivePost = true)
            } catch (e: Exception) {
                Log.w(TAG, "Error handling notification", e)
            }
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn != null && sbn.packageName == GOOGLE_MESSAGES_PACKAGE) {
            alertTracker.onRemoved(sbn.key)
        }
    }

    override fun onDestroy() {
        if (activeService === this) {
            activeService = null
        }
        alertTracker.clear()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun isEligibleMessagesNotification(sbn: StatusBarNotification): Boolean {
        if (sbn.packageName != GOOGLE_MESSAGES_PACKAGE) return false
        val notification = sbn.notification ?: return false
        if ((notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return false
        if ((notification.flags and Notification.FLAG_ONGOING_EVENT) != 0) return false
        return true
    }

    /**
     * Evaluates a Google Messages notification. Returns a pair of (dismissedAsSpam, newlyLogged).
     */
    private suspend fun processNotification(
        sbn: StatusBarNotification,
        isLivePost: Boolean,
    ): Pair<Boolean, Boolean> {
        val notification = sbn.notification ?: return false to false
        val extracted = NotificationGatekeeper.extractMessageContent(notification)
            ?: return false to false
        val (senderDisplay, senderNumber, body, latestSignature, hasImage) = extracted
        val timestamp = sbn.postTime.takeIf { it > 0 } ?: System.currentTimeMillis()

        val db = SmashSmsDatabase.getInstance(applicationContext)
        val allowVerifiedBusinesses = FilterPreferences.isAllowVerifiedBusinessesEnabled(applicationContext)
        val mapiConversationKind = if (allowVerifiedBusinesses) {
            extractMapiConversationKind(sbn.key)
        } else {
            null
        }

        val config = MessageFilterEvaluator.FilterConfig(
            allowVerifiedBusinesses = allowVerifiedBusinesses,
            blockUnknownImages = FilterPreferences.isBlockUnknownImagesEnabled(applicationContext),
            allowedSenders = db.allowedSenderDao().getAll(),
            allowedKeywords = db.allowedKeywordDao().getEnabled(),
            customKeywords = db.customKeywordDao().getEnabled(),
            isContact = { num, disp -> ContactChecker.isSavedContact(this, num, disp) },
        )

        val input = MessageFilterEvaluator.FilterInput(
            senderNumber = senderNumber,
            senderDisplay = senderDisplay,
            notificationBody = body,
            hasImage = hasImage,
            mapiConversationKind = mapiConversationKind,
        )

        val lookbackSince = (timestamp - FALLBACK_LOOKBACK_MS).coerceAtLeast(0L)
        val evaluation = MessageFilterEvaluator.evaluate(
            input = input,
            config = config,
            fetchTelephonyFallback = {
                if (isLivePost) {
                    TelephonyMessageLookup.awaitRecentMessageForSender(
                        context = applicationContext,
                        senderNumber = senderNumber,
                        senderDisplay = senderDisplay,
                        sinceTimestampMs = lookbackSince,
                        notificationBody = body,
                        timeoutMs = TelephonyMessageLookup.DEFAULT_AWAIT_TIMEOUT_MS,
                    )
                } else {
                    TelephonyMessageLookup.findLatestMessageForSender(
                        context = applicationContext,
                        senderNumber = senderNumber,
                        senderDisplay = senderDisplay,
                        sinceTimestampMs = lookbackSince,
                        notificationBody = body,
                    )
                }
            },
        )

        val decisionSource = if (evaluation.usedTelephonyFallback) {
            SOURCE_NOTIFICATION_FALLBACK
        } else {
            SOURCE_NOTIFICATION
        }

        when (evaluation) {
            is MessageFilterEvaluator.EvaluationResult.Blocked -> {
                cancelNotification(sbn.key)
                alertTracker.onRemoved(sbn.key)
                Log.i(
                    TAG,
                    "Notification decision: outcome=BLOCKED rule=${evaluation.matchedRule} " +
                        "len=${evaluation.inspectedBody.length} fallback=${evaluation.usedTelephonyFallback} " +
                        "hasImage=${evaluation.hasImage}",
                )

                val fallbackMatch = evaluation.fallbackMatch
                val initialQuarantineSource = when {
                    fallbackMatch == null -> SOURCE_NOTIFICATION
                    fallbackMatch.isMms -> "MMS"
                    else -> "SMS"
                }

                val newlyLogged = logDismissedNotification(
                    db = db,
                    sender = evaluation.resolvedSender,
                    body = evaluation.inspectedBody,
                    timestamp = timestamp,
                    matchedRule = evaluation.matchedRule,
                    source = initialQuarantineSource,
                )

                DecisionLogRecorder.record(
                    dao = db.decisionLogDao(),
                    timestamp = timestamp,
                    source = decisionSource,
                    sender = evaluation.resolvedSender,
                    body = evaluation.inspectedBody,
                    outcome = DecisionLogDao.OUTCOME_BLOCKED,
                    reason = evaluation.matchedRule,
                    usedFallback = evaluation.usedTelephonyFallback,
                    deletedFromTelephony = false,
                )

                if (fallbackMatch != null) {
                    deleteKnownTelephonyMessage(
                        db = db,
                        fallbackMatch = fallbackMatch,
                        sender = evaluation.resolvedSender,
                        body = evaluation.inspectedBody,
                        timestamp = timestamp,
                        matchedRule = evaluation.matchedRule,
                        decisionSource = decisionSource,
                    )
                } else if (senderNumber != null || ContactChecker.looksLikePhoneNumber(evaluation.resolvedSender)) {
                    scheduleMmsDeleteIfPresent(
                        sender = evaluation.resolvedSender,
                        body = evaluation.inspectedBody,
                        timestamp = timestamp,
                        matchedRule = evaluation.matchedRule,
                        decisionSource = decisionSource,
                    )
                }
                return true to newlyLogged
            }

            is MessageFilterEvaluator.EvaluationResult.Allowed -> {
                if (isLivePost) {
                    Log.i(
                        TAG,
                        "Notification decision: outcome=ALLOWED reason=${evaluation.reason.label} " +
                            "len=${evaluation.inspectedBody.length} fallback=${evaluation.usedTelephonyFallback}",
                    )
                    if (DecisionLogRecorder.shouldRecord(evaluation)) {
                        DecisionLogRecorder.record(
                            dao = db.decisionLogDao(),
                            timestamp = timestamp,
                            source = decisionSource,
                            sender = evaluation.resolvedSender,
                            body = evaluation.inspectedBody,
                            outcome = DecisionLogDao.OUTCOME_ALLOWED,
                            reason = evaluation.detail,
                            usedFallback = evaluation.usedTelephonyFallback,
                            deletedFromTelephony = false,
                        )
                    }
                    val shouldAlert = alertTracker.shouldAlert(
                        key = sbn.key,
                        flags = notification.flags,
                        postTime = sbn.postTime,
                        nowMs = System.currentTimeMillis(),
                        latestSignature = latestSignature,
                    )
                    if (shouldAlert) {
                        alertCleanMessage(sbn)
                    }
                }
                return false to false
            }
        }
    }

    private suspend fun sweepActiveNotifications(cutoffTimestamp: Long): NotificationSweepResult {
        val current = try {
            activeNotifications ?: emptyArray()
        } catch (e: Exception) {
            Log.w(TAG, "Failed reading activeNotifications", e)
            return NotificationSweepResult(dismissedCount = 0, newlyQuarantinedCount = 0)
        }
        var dismissed = 0
        var newlyLogged = 0
        for (sbn in current) {
            if (sbn == null || !isEligibleMessagesNotification(sbn)) continue
            if (sbn.postTime > 0 && sbn.postTime < cutoffTimestamp) continue
            try {
                val (wasDismissed, wasLogged) = processNotification(
                    sbn = sbn,
                    isLivePost = false,
                )
                if (wasDismissed) dismissed++
                if (wasLogged) newlyLogged++
            } catch (e: Exception) {
                Log.w(TAG, "Error sweeping active notification", e)
            }
        }
        return NotificationSweepResult(
            dismissedCount = dismissed,
            newlyQuarantinedCount = newlyLogged,
        )
    }

    private fun alertCleanMessage(sbn: StatusBarNotification) {
        val audioManager = getSystemService(AudioManager::class.java) ?: return
        val action = NotificationGatekeeper.decideAlertAction(
            allowedByInterruptionFilter = isAllowedByInterruptionFilter(sbn),
            ringerMode = audioManager.ringerMode,
        )
        when (action) {
            NotificationGatekeeper.AlertAction.SOUND_AND_VIBRATE -> {
                playDefaultNotificationSound()
                triggerNotificationVibration()
            }
            NotificationGatekeeper.AlertAction.VIBRATE_ONLY -> {
                triggerNotificationVibration()
            }
            NotificationGatekeeper.AlertAction.SILENT -> Unit
        }
    }

    private fun isAllowedByInterruptionFilter(sbn: StatusBarNotification): Boolean {
        return when (currentInterruptionFilter) {
            INTERRUPTION_FILTER_ALL -> true
            INTERRUPTION_FILTER_NONE, INTERRUPTION_FILTER_ALARMS -> false
            INTERRUPTION_FILTER_PRIORITY -> {
                val ranking = Ranking()
                val rankingMap = currentRanking
                if (rankingMap != null && rankingMap.getRanking(sbn.key, ranking)) {
                    ranking.matchesInterruptionFilter()
                } else {
                    false
                }
            }
            else -> true
        }
    }

    private fun playDefaultNotificationSound() {
        try {
            val soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION) ?: return
            val ringtone = RingtoneManager.getRingtone(this, soundUri) ?: return
            ringtone.audioAttributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            ringtone.play()
        } catch (e: Exception) {
            Log.w(TAG, "Failed playing gatekeeper notification sound", e)
        }
    }

    private fun triggerNotificationVibration() {
        try {
            val vibratorManager = getSystemService(VibratorManager::class.java) ?: return
            val vibrator = vibratorManager.defaultVibrator
            if (!vibrator.hasVibrator()) return

            val effect = VibrationEffect.createWaveform(VIBRATION_PATTERN_MS, -1)
            val attributes = VibrationAttributes.Builder()
                .setUsage(VibrationAttributes.USAGE_NOTIFICATION)
                .build()
            vibrator.vibrate(effect, attributes)
        } catch (e: Exception) {
            Log.w(TAG, "Failed triggering gatekeeper vibration", e)
        }
    }

    private suspend fun logDismissedNotification(
        db: SmashSmsDatabase,
        sender: String,
        body: String,
        timestamp: Long,
        matchedRule: String,
        source: String,
    ): Boolean {
        return try {
            RuleStatsTracker.syncVersionIfNeeded(applicationContext, db)
            val dao = db.quarantinedMessageDao()
            val normalizedSender = AllowedSender.normalize(sender)
            val alreadyLogged = dao.getRecent((timestamp - DEDUP_WINDOW_MS).coerceAtLeast(0L)).any {
                AllowedSender.normalize(it.sender) == normalizedSender &&
                    it.body.trim() == body.trim() &&
                    abs(it.timestamp - timestamp) <= DEDUP_WINDOW_MS
            }
            if (!alreadyLogged) {
                dao.insert(
                    QuarantinedMessage(
                        sender = sender,
                        body = body,
                        timestamp = timestamp,
                        matchedRule = matchedRule,
                        source = source,
                        deletedFromTelephony = false,
                    ),
                )
                db.ruleStatDao().incrementBlocked(matchedRule, timestamp)
                true
            } else {
                false
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed logging dismissed notification", e)
            false
        }
    }

    private fun deleteKnownTelephonyMessage(
        db: SmashSmsDatabase,
        fallbackMatch: MessageFilterEvaluator.TelephonyFallbackMatch,
        sender: String,
        body: String,
        timestamp: Long,
        matchedRule: String,
        decisionSource: String,
    ) {
        serviceScope.launch {
            try {
                if (!ShizukuHelper.hasPermission()) return@launch
                if (fallbackMatch.isMms) {
                    val backedUpMms = MmsMediaBackup.backupFullMms(
                        applicationContext,
                        fallbackMatch.messageId,
                        sender,
                    )
                    val deleted = ShizukuHelper.deleteMmsById(fallbackMatch.messageId, applicationContext)
                    if (deleted) {
                        updateDeletedStatus(
                            db = db,
                            sender = sender,
                            body = body,
                            timestamp = timestamp,
                            source = "MMS",
                            matchedRule = matchedRule,
                            decisionSource = decisionSource,
                            usedFallback = true,
                            backedUpMms = backedUpMms,
                        )
                        Log.i(TAG, "Deleted MMS via fallback lookup (id=${fallbackMatch.messageId})")
                    } else {
                        MmsMediaBackup.deleteMessageMedia(
                            context = applicationContext,
                            mediaPath = backedUpMms?.primaryImagePath,
                            mmsBackupPath = backedUpMms?.backupDirPath,
                        )
                    }
                } else {
                    val deleted = ShizukuHelper.deleteSmsById(fallbackMatch.messageId, applicationContext)
                    if (deleted) {
                        updateDeletedStatus(
                            db = db,
                            sender = sender,
                            body = body,
                            timestamp = timestamp,
                            source = "SMS",
                            matchedRule = matchedRule,
                            decisionSource = decisionSource,
                            usedFallback = true,
                            backedUpMms = null,
                        )
                        Log.i(TAG, "Deleted SMS via fallback lookup (id=${fallbackMatch.messageId})")
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed deleting Telephony message from fallback", e)
            }
        }
    }

    private fun scheduleMmsDeleteIfPresent(
        sender: String,
        body: String,
        timestamp: Long,
        matchedRule: String,
        decisionSource: String,
    ) {
        serviceScope.launch {
            try {
                if (!ShizukuHelper.hasPermission()) return@launch
                val normalizedSender = AllowedSender.normalize(sender)
                val matchingMmsIds = TelephonyMessageLookup.awaitMatchingMmsIdsForSender(
                    context = applicationContext,
                    normalizedSender = normalizedSender,
                    sinceTimestampMs = (timestamp - DEDUP_WINDOW_MS).coerceAtLeast(0L),
                    timeoutMs = TelephonyMessageLookup.DEFAULT_AWAIT_TIMEOUT_MS,
                )
                if (matchingMmsIds.isEmpty()) return@launch
                var anyDeleted = false
                var backedUpMms: MmsMediaBackup.BackedUpMms? = null
                for (mmsId in matchingMmsIds) {
                    if (backedUpMms == null) {
                        backedUpMms = MmsMediaBackup.backupFullMms(applicationContext, mmsId, sender)
                    }
                    if (ShizukuHelper.deleteMmsById(mmsId, applicationContext)) {
                        anyDeleted = true
                    }
                }
                val db = SmashSmsDatabase.getInstance(applicationContext)
                if (anyDeleted) {
                    updateDeletedStatus(
                        db = db,
                        sender = sender,
                        body = body,
                        timestamp = timestamp,
                        source = "MMS",
                        matchedRule = matchedRule,
                        decisionSource = decisionSource,
                        usedFallback = false,
                        backedUpMms = backedUpMms,
                    )
                    Log.i(TAG, "Deleted MMS (count=${matchingMmsIds.size})")
                } else {
                    MmsMediaBackup.deleteMessageMedia(
                        context = applicationContext,
                        mediaPath = backedUpMms?.primaryImagePath,
                        mmsBackupPath = backedUpMms?.backupDirPath,
                    )
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed reactive MMS deletion check", e)
            }
        }
    }

    private suspend fun updateDeletedStatus(
        db: SmashSmsDatabase,
        sender: String,
        body: String,
        timestamp: Long,
        source: String,
        matchedRule: String,
        decisionSource: String,
        usedFallback: Boolean,
        backedUpMms: MmsMediaBackup.BackedUpMms?,
    ) {
        val dao = db.quarantinedMessageDao()
        val normalizedSender = AllowedSender.normalize(sender)
        val existing = dao.getRecent((timestamp - DEDUP_WINDOW_MS).coerceAtLeast(0L)).firstOrNull {
            AllowedSender.normalize(it.sender) == normalizedSender &&
                it.body.trim() == body.trim() &&
                !it.deletedFromTelephony
        }
        if (existing != null) {
            dao.updateDeliveryStatus(
                id = existing.id,
                sender = sender,
                source = source,
                deletedFromTelephony = true,
                mediaPath = backedUpMms?.primaryImagePath,
                mediaMimeType = backedUpMms?.primaryImageMimeType,
                mmsBackupPath = backedUpMms?.backupDirPath,
            )
        } else {
            MmsMediaBackup.deleteMessageMedia(
                context = applicationContext,
                mediaPath = backedUpMms?.primaryImagePath,
                mmsBackupPath = backedUpMms?.backupDirPath,
            )
        }
        DecisionLogRecorder.record(
            dao = db.decisionLogDao(),
            timestamp = timestamp,
            source = decisionSource,
            sender = sender,
            body = body,
            outcome = DecisionLogDao.OUTCOME_BLOCKED,
            reason = matchedRule,
            usedFallback = usedFallback,
            deletedFromTelephony = true,
        )
    }

    private fun extractMapiConversationKind(key: String): Int? {
        val rankingMap = currentRanking ?: return null
        val ranking = Ranking()
        if (!rankingMap.getRanking(key, ranking)) return null
        return VerifiedBusinessDetector.extractMapiConversationKind(ranking.conversationShortcutInfo)
    }

    data class NotificationSweepResult(
        val dismissedCount: Int,
        val newlyQuarantinedCount: Int,
    )

    companion object {
        private const val TAG = "SpamNotificationListener"
        private const val GOOGLE_MESSAGES_PACKAGE = "com.google.android.apps.messaging"
        private const val SOURCE_NOTIFICATION = "Notification"
        private const val SOURCE_NOTIFICATION_FALLBACK = "Notification (Fallback)"
        private const val DEDUP_WINDOW_MS = 60_000L
        private const val FALLBACK_LOOKBACK_MS = 30_000L
        private val VIBRATION_PATTERN_MS = longArrayOf(0L, 200L, 100L, 200L)

        @Volatile
        private var activeService: SpamNotificationListenerService? = null

        suspend fun sweepRecentActiveNotifications(cutoffTimestamp: Long): NotificationSweepResult {
            val service = activeService
                ?: return NotificationSweepResult(dismissedCount = 0, newlyQuarantinedCount = 0)
            return withContext(Dispatchers.IO) {
                service.sweepActiveNotifications(cutoffTimestamp)
            }
        }
    }
}
