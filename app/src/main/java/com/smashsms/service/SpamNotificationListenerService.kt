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
import com.smashsms.data.FilterPreferences
import com.smashsms.data.MmsMediaBackup
import com.smashsms.data.QuarantinedMessage
import com.smashsms.data.RuleStatsTracker
import com.smashsms.data.SmashSmsDatabase
import com.smashsms.filter.ContactChecker
import com.smashsms.filter.RecentMessageScanner
import com.smashsms.filter.SpamDetector
import com.smashsms.filter.VerifiedBusinessDetector
import com.smashsms.shizuku.ShizukuHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.time.Duration.Companion.milliseconds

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
                processNotification(sbn = sbn, allowGatekeeperAlert = true)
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
        allowGatekeeperAlert: Boolean,
    ): Pair<Boolean, Boolean> {
        val notification = sbn.notification ?: return false to false
        val extracted = NotificationGatekeeper.extractMessageContent(notification)
            ?: return false to false
        val (senderDisplay, senderNumber, body, latestSignature, hasImage) = extracted
        val isContact = isSavedContact(senderNumber, senderDisplay)
        val isVerifiedBusiness = if (!isContact &&
            FilterPreferences.isAllowVerifiedBusinessesEnabled(applicationContext)
        ) {
            val mapiConversationKind = extractMapiConversationKind(sbn.key)
            VerifiedBusinessDetector.isVerifiedBusiness(
                senderNumber = senderNumber,
                senderDisplay = senderDisplay,
                mapiConversationKind = mapiConversationKind,
            )
        } else {
            false
        }

        if (!isContact && !isVerifiedBusiness) {
            val db = SmashSmsDatabase.getInstance(applicationContext)
            val allowedSenders = db.allowedSenderDao().getAll()
            val isAllowed = allowedSenders.any {
                it.matches(senderNumber) || it.matches(senderDisplay)
            }
            val allowedKeywords = db.allowedKeywordDao().getEnabled()
            val isAllowedByKeyword = SpamDetector.isAllowedByKeyword(
                body = body,
                sender = senderDisplay,
                allowedKeywords = allowedKeywords,
            )
            if (!isAllowed && !isAllowedByKeyword) {
                val customKeywords = db.customKeywordDao().getEnabled()
                val match = SpamDetector.detect(body, customKeywords, allowedKeywords)
                val blockImages = FilterPreferences.isBlockUnknownImagesEnabled(applicationContext)
                val matchedRule = when {
                    match.isSpam -> match.matchedRule ?: "Unknown"
                    blockImages && hasImage -> SpamDetector.RULE_UNKNOWN_IMAGE
                    else -> null
                }
                if (matchedRule != null) {
                    cancelNotification(sbn.key)
                    alertTracker.onRemoved(sbn.key)
                    val displaySender = senderNumber ?: senderDisplay ?: "Unknown"
                    Log.i(
                        TAG,
                        "Dismissed Google Messages notification from $displaySender (rule=$matchedRule, hasImage=$hasImage)",
                    )
                    val timestamp = sbn.postTime.takeIf { it > 0 } ?: System.currentTimeMillis()
                    val newlyLogged = logDismissedNotification(
                        sender = displaySender,
                        body = body,
                        timestamp = timestamp,
                        matchedRule = matchedRule,
                    )
                    if (senderNumber != null || ContactChecker.looksLikePhoneNumber(displaySender)) {
                        scheduleMmsDeleteIfPresent(
                            sender = displaySender,
                            body = body,
                            timestamp = timestamp,
                        )
                    }
                    return true to newlyLogged
                }
            }
        }

        if (allowGatekeeperAlert) {
            // Clean message (saved contact, allowed sender, or non-spam): gatekeeper alert.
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
                    allowGatekeeperAlert = false,
                )
                if (wasDismissed) dismissed++
                if (wasLogged) newlyLogged++
            } catch (e: Exception) {
                Log.w(TAG, "Error sweeping active notification ${sbn.key}", e)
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
        sender: String,
        body: String,
        timestamp: Long,
        matchedRule: String,
    ): Boolean {
        return try {
            val db = SmashSmsDatabase.getInstance(applicationContext)
            RuleStatsTracker.syncVersionIfNeeded(applicationContext, db)
            val dao = db.quarantinedMessageDao()
            val normalizedSender = AllowedSender.normalize(sender)
            val alreadyLogged = dao.getRecent(timestamp - DEDUP_WINDOW_MS).any {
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
                        source = "Notification",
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

    private fun scheduleMmsDeleteIfPresent(
        sender: String,
        body: String,
        timestamp: Long,
    ) {
        serviceScope.launch {
            try {
                delay(MMS_TELEPHONY_WRITE_DELAY)
                if (!ShizukuHelper.hasPermission()) return@launch
                val normalizedSender = AllowedSender.normalize(sender)
                val matchingMmsIds = RecentMessageScanner.findMatchingMmsIdsForSender(
                    context = applicationContext,
                    normalizedSender = normalizedSender,
                    sinceTimestampMs = (timestamp - DEDUP_WINDOW_MS).coerceAtLeast(0L),
                )
                if (matchingMmsIds.isEmpty()) return@launch
                var anyDeleted = false
                var backedUpMms: MmsMediaBackup.BackedUpMms? = null
                for (mmsId in matchingMmsIds) {
                    if (backedUpMms == null) {
                        backedUpMms = MmsMediaBackup.backupFullMms(applicationContext, mmsId, sender)
                    }
                    if (ShizukuHelper.deleteMmsById(mmsId)) {
                        anyDeleted = true
                    }
                }
                if (anyDeleted) {
                    val dao = SmashSmsDatabase.getInstance(applicationContext).quarantinedMessageDao()
                    val existing = dao.getRecent(timestamp - DEDUP_WINDOW_MS).firstOrNull {
                        AllowedSender.normalize(it.sender) == normalizedSender &&
                            it.body.trim() == body.trim() &&
                            !it.deletedFromTelephony
                    }
                    if (existing != null) {
                        dao.updateDeliveryStatus(
                            id = existing.id,
                            sender = sender,
                            source = "MMS",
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
                    Log.i(TAG, "Deleted MMS from $sender (ids=$matchingMmsIds)")
                } else {
                    MmsMediaBackup.deleteMessageMedia(
                        context = applicationContext,
                        mediaPath = backedUpMms?.primaryImagePath,
                        mmsBackupPath = backedUpMms?.backupDirPath,
                    )
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed delayed MMS deletion check", e)
            }
        }
    }

    private fun isSavedContact(senderNumber: String?, senderDisplay: String?): Boolean {
        if (!senderNumber.isNullOrBlank() && ContactChecker.isContact(this, senderNumber)) {
            return true
        }
        if (!senderDisplay.isNullOrBlank()) {
            if (ContactChecker.looksLikePhoneNumber(senderDisplay)) {
                return ContactChecker.isContact(this, senderDisplay)
            }
            if (ContactChecker.isContactByDisplayName(this, senderDisplay)) {
                return true
            }
        }
        return false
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
        private const val DEDUP_WINDOW_MS = 60_000L
        private val MMS_TELEPHONY_WRITE_DELAY = 1500.milliseconds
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
