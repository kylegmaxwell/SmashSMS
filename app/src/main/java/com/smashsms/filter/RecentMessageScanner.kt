package com.smashsms.filter

import android.content.Context
import android.util.Log
import com.smashsms.data.AllowedKeyword
import com.smashsms.data.AllowedSender
import com.smashsms.data.CustomKeyword
import com.smashsms.data.DecisionLogDao
import com.smashsms.data.DecisionLogRecorder
import com.smashsms.data.FilterPreferences
import com.smashsms.data.MmsMediaBackup
import com.smashsms.data.QuarantinedMessage
import com.smashsms.data.RuleStatsTracker
import com.smashsms.data.SmashSmsDatabase
import com.smashsms.service.NotificationGatekeeper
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
        val isMms: Boolean = false,
        val hasImage: Boolean = false,
        val allowUnknownImageBlock: Boolean = true,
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
        blockUnknownImages: Boolean = false,
        allowVerifiedBusinesses: Boolean = false,
        dedupWindowMs: Long = DEDUP_WINDOW_MS,
        allowedKeywords: List<AllowedKeyword> = emptyList(),
    ): List<ScanDecision> {
        val decisions = mutableListOf<ScanDecision>()
        val seenInBatch = existingQuarantined.toMutableList()
        val contactCache = HashMap<String, Boolean>()

        val config = MessageFilterEvaluator.FilterConfig(
            allowVerifiedBusinesses = allowVerifiedBusinesses,
            blockUnknownImages = blockUnknownImages,
            allowedSenders = allowedSenders,
            allowedKeywords = allowedKeywords,
            customKeywords = customKeywords,
            isContact = { senderNumber, senderDisplay ->
                val lookup = senderNumber ?: senderDisplay ?: ""
                val key = AllowedSender.normalize(lookup).ifEmpty { lookup }
                contactCache.getOrPut(key) { isContact(lookup) }
            },
        )

        for (candidate in candidates) {
            val sender = candidate.sender.trim()
            val rawBody = candidate.body
            val body = rawBody.ifBlank {
                if (candidate.hasImage) NotificationGatekeeper.IMAGE_ATTACHMENT_PLACEHOLDER else ""
            }
            if (sender.isEmpty() || body.isBlank()) continue

            val input = MessageFilterEvaluator.FilterInput(
                senderNumber = sender.takeIf { ContactChecker.looksLikePhoneNumber(it) },
                senderDisplay = sender,
                telephonyBody = rawBody,
                hasImage = candidate.hasImage,
                allowUnknownImageBlock = candidate.allowUnknownImageBlock,
            )
            val result = MessageFilterEvaluator.evaluateSync(input, config)
            if (result !is MessageFilterEvaluator.EvaluationResult.Blocked) continue

            val normalizedSender = AllowedSender.normalize(sender)
            val existing = seenInBatch.firstOrNull {
                AllowedSender.normalize(it.sender) == normalizedSender &&
                    it.body.trim() == body.trim() &&
                    abs(it.timestamp - candidate.timestamp) <= dedupWindowMs
            }

            if (existing != null) {
                if (!existing.deletedFromTelephony) {
                    decisions += ScanDecision.DeleteExistingOnly(
                        candidate = candidate.copy(sender = sender, body = body),
                        existing = existing,
                    )
                }
            } else {
                val normalizedCandidate = candidate.copy(sender = sender, body = body)
                decisions += ScanDecision.QuarantineNew(
                    candidate = normalizedCandidate,
                    matchedRule = result.matchedRule,
                )
                seenInBatch += QuarantinedMessage(
                    sender = sender,
                    body = body,
                    timestamp = candidate.timestamp,
                    matchedRule = result.matchedRule,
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
        val hasReadSms = TelephonyMessageLookup.hasReadSmsPermission(context)
        val shizukuAvailable = ShizukuHelper.hasPermission()

        var scannedCount = 0
        var quarantinedCount = 0
        var deletedCount = 0

        if (hasReadSms) {
            val smsCandidates = TelephonyMessageLookup.querySmsInboxSince(context, cutoffTimestamp)
                .map { it.toSmsCandidate() }
            val mmsCandidates = TelephonyMessageLookup.queryMmsInboxSince(context, cutoffTimestamp)
                .map { it.toSmsCandidate() }
            val candidates = (smsCandidates + mmsCandidates).sortedByDescending { it.timestamp }
            scannedCount = candidates.size

            if (candidates.isNotEmpty()) {
                val db = SmashSmsDatabase.getInstance(context.applicationContext)
                RuleStatsTracker.syncVersionIfNeeded(context.applicationContext, db)
                val dao = db.quarantinedMessageDao()
                val decisionLogDao = db.decisionLogDao()
                val ruleStatDao = db.ruleStatDao()
                val allowedSenders = db.allowedSenderDao().getAll()
                val allowedKeywords = db.allowedKeywordDao().getEnabled()
                val customKeywords = db.customKeywordDao().getEnabled()
                val existingRecent = dao.getRecent((cutoffTimestamp - DEDUP_WINDOW_MS).coerceAtLeast(0L))
                val blockUnknownImages = FilterPreferences.isBlockUnknownImagesEnabled(context)
                val allowVerifiedBusinesses = FilterPreferences.isAllowVerifiedBusinessesEnabled(context)

                val decisions = planScanDecisions(
                    candidates = candidates,
                    allowedSenders = allowedSenders,
                    customKeywords = customKeywords,
                    existingQuarantined = existingRecent,
                    isContact = { sender -> ContactChecker.isSavedContact(context, sender, sender) },
                    blockUnknownImages = blockUnknownImages,
                    allowVerifiedBusinesses = allowVerifiedBusinesses,
                    allowedKeywords = allowedKeywords,
                )

                for (decision in decisions) {
                    when (decision) {
                        is ScanDecision.QuarantineNew -> {
                            val item = decision.candidate
                            val backedUpMms = if (shizukuAvailable && item.isMms) {
                                MmsMediaBackup.backupFullMms(context, item.id, item.sender)
                            } else {
                                null
                            }
                            val deleted = if (shizukuAvailable) {
                                if (item.isMms) {
                                    ShizukuHelper.deleteMmsById(item.id, context)
                                } else {
                                    ShizukuHelper.deleteSmsById(item.id, context)
                                }
                            } else {
                                false
                            }
                            if (!deleted && backedUpMms != null) {
                                MmsMediaBackup.deleteMessageMedia(
                                    context = context,
                                    mediaPath = backedUpMms.primaryImagePath,
                                    mmsBackupPath = backedUpMms.backupDirPath,
                                )
                            }
                            val persistedMms = if (deleted) backedUpMms else null
                            dao.insert(
                                QuarantinedMessage(
                                    sender = item.sender,
                                    body = item.body,
                                    timestamp = item.timestamp,
                                    matchedRule = decision.matchedRule,
                                    source = SOURCE_SCAN_24H,
                                    deletedFromTelephony = deleted,
                                    mediaPath = persistedMms?.primaryImagePath,
                                    mediaMimeType = persistedMms?.primaryImageMimeType,
                                    mmsBackupPath = persistedMms?.backupDirPath,
                                ),
                            )
                            ruleStatDao.incrementBlocked(decision.matchedRule, item.timestamp)
                            DecisionLogRecorder.record(
                                dao = decisionLogDao,
                                timestamp = item.timestamp,
                                source = SOURCE_SCAN_24H,
                                sender = item.sender,
                                body = item.body,
                                outcome = DecisionLogDao.OUTCOME_BLOCKED,
                                reason = decision.matchedRule,
                                usedFallback = false,
                                deletedFromTelephony = deleted,
                            )
                            quarantinedCount++
                            if (deleted) deletedCount++
                        }
                        is ScanDecision.DeleteExistingOnly -> {
                            if (shizukuAvailable) {
                                val item = decision.candidate
                                val backedUpMms = if (item.isMms) {
                                    MmsMediaBackup.backupFullMms(context, item.id, item.sender)
                                } else {
                                    null
                                }
                                val deleted = if (item.isMms) {
                                    ShizukuHelper.deleteMmsById(item.id, context)
                                } else {
                                    ShizukuHelper.deleteSmsById(item.id, context)
                                }
                                if (deleted) {
                                    dao.updateDeliveryStatus(
                                        id = decision.existing.id,
                                        sender = item.sender,
                                        source = decision.existing.source,
                                        deletedFromTelephony = true,
                                        mediaPath = backedUpMms?.primaryImagePath,
                                        mediaMimeType = backedUpMms?.primaryImageMimeType,
                                        mmsBackupPath = backedUpMms?.backupDirPath,
                                    )
                                    deletedCount++
                                } else if (backedUpMms != null) {
                                    MmsMediaBackup.deleteMessageMedia(
                                        context = context,
                                        mediaPath = backedUpMms.primaryImagePath,
                                        mmsBackupPath = backedUpMms.backupDirPath,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        val notificationSweep = SpamNotificationListenerService.sweepRecentActiveNotifications(cutoffTimestamp)
        Log.i(
            TAG,
            "Completed 24h scan (scanned=$scannedCount, quarantined=$quarantinedCount, deleted=$deletedCount, notifDismissed=${notificationSweep.dismissedCount})",
        )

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

    private fun TelephonyMessageLookup.TelephonyCandidate.toSmsCandidate(): SmsCandidate {
        return SmsCandidate(
            id = id,
            sender = sender,
            body = body,
            timestamp = timestamp,
            isMms = isMms,
            hasImage = hasImage,
            allowUnknownImageBlock = allowUnknownImageBlock,
        )
    }

    const val SOURCE_SCAN_24H = "Scan (24h)"
}
