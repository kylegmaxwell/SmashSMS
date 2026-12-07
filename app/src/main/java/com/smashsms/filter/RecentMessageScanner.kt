package com.smashsms.filter

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Telephony
import android.util.Log
import androidx.core.content.ContextCompat
import com.smashsms.data.AllowedKeyword
import com.smashsms.data.AllowedSender
import com.smashsms.data.CustomKeyword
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
    private const val MMS_ADDR_TYPE_FROM = 137
    private const val MMS_ADDR_TYPE_TO = 151
    private const val MMS_ADDR_TYPE_CC = 130
    private const val MMS_INSERT_ADDRESS_TOKEN = "insert-address-token"
    private const val EPOCH_SECONDS_THRESHOLD = 10_000_000_000L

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

        for (candidate in candidates) {
            val sender = candidate.sender.trim()
            val rawBody = candidate.body
            val body = rawBody.ifBlank {
                if (candidate.hasImage) NotificationGatekeeper.IMAGE_ATTACHMENT_PLACEHOLDER else ""
            }
            if (sender.isEmpty() || body.isBlank()) continue

            if (allowVerifiedBusinesses &&
                VerifiedBusinessDetector.isVerifiedBusiness(
                    senderNumber = sender.takeIf { ContactChecker.looksLikePhoneNumber(it) },
                    senderDisplay = sender,
                )
            ) {
                continue
            }

            val normalizedSender = AllowedSender.normalize(sender)
            val contactMatch = contactCache.getOrPut(normalizedSender.ifEmpty { sender }) {
                isContact(sender)
            }
            if (contactMatch) continue

            if (allowedSenders.any { it.matches(sender) }) continue

            if (SpamDetector.isAllowedByKeyword(rawBody, sender, allowedKeywords)) continue

            val match = SpamDetector.detect(rawBody, customKeywords, allowedKeywords)
            val matchedRule = when {
                match.isSpam -> match.matchedRule ?: "Unknown"
                blockUnknownImages && candidate.hasImage && candidate.allowUnknownImageBlock ->
                    SpamDetector.RULE_UNKNOWN_IMAGE
                else -> continue
            }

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
            val smsCandidates = queryInboxSince(context, cutoffTimestamp)
            val mmsCandidates = queryMmsInboxSince(context, cutoffTimestamp)
            val candidates = (smsCandidates + mmsCandidates).sortedByDescending { it.timestamp }
            scannedCount = candidates.size

            if (candidates.isNotEmpty()) {
                val db = SmashSmsDatabase.getInstance(context.applicationContext)
                RuleStatsTracker.syncVersionIfNeeded(context.applicationContext, db)
                val dao = db.quarantinedMessageDao()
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
                    isContact = { sender -> ContactChecker.isContact(context, sender) },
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
                                    ShizukuHelper.deleteMmsById(item.id)
                                } else {
                                    ShizukuHelper.deleteSmsById(item.id)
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
                                    ShizukuHelper.deleteMmsById(item.id)
                                } else {
                                    ShizukuHelper.deleteSmsById(item.id)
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

    internal fun findMatchingMmsIdsForSender(
        context: Context,
        normalizedSender: String,
        sinceTimestampMs: Long,
    ): List<Long> {
        if (normalizedSender.isEmpty()) return emptyList()
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_SMS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return emptyList()
        }
        return queryMmsInboxSince(context, sinceTimestampMs)
            .filter { AllowedSender.normalize(it.sender) == normalizedSender }
            .map { it.id }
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

    private fun queryMmsInboxSince(context: Context, cutoffTimestamp: Long): List<SmsCandidate> {
        val results = mutableListOf<SmsCandidate>()
        val cutoffSeconds = cutoffTimestamp / 1000L
        try {
            context.contentResolver.query(
                Telephony.Mms.Inbox.CONTENT_URI,
                arrayOf(
                    Telephony.Mms._ID,
                    Telephony.Mms.DATE,
                ),
                "${Telephony.Mms.DATE} >= ?",
                arrayOf(cutoffSeconds.toString()),
                "${Telephony.Mms.DATE} DESC",
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndex(Telephony.Mms._ID)
                val dateIdx = cursor.getColumnIndex(Telephony.Mms.DATE)
                while (cursor.moveToNext()) {
                    val id = if (idIdx >= 0) cursor.getLong(idIdx) else continue
                    val rawDate = if (dateIdx >= 0) cursor.getLong(dateIdx) else 0L
                    val timestampMs = if (rawDate in 1L until EPOCH_SECONDS_THRESHOLD) {
                        rawDate * 1000L
                    } else {
                        rawDate
                    }
                    val addrInfo = queryMmsSenderInfo(context, id) ?: continue
                    val partInfo = queryMmsParts(context, id)
                    if (partInfo.text.isNotBlank() || partInfo.hasImage) {
                        results += SmsCandidate(
                            id = id,
                            sender = addrInfo.sender,
                            body = partInfo.text,
                            timestamp = timestampMs,
                            isMms = true,
                            hasImage = partInfo.hasImage,
                            allowUnknownImageBlock = addrInfo.toCcCount <= 1,
                        )
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed querying recent inbox MMS", e)
        }
        return results
    }

    private data class MmsAddressInfo(
        val sender: String,
        val toCcCount: Int,
    )

    private data class MmsPartsInfo(
        val text: String,
        val hasImage: Boolean,
    )

    private fun queryMmsSenderInfo(context: Context, mmsId: Long): MmsAddressInfo? {
        val addrUri = Uri.withAppendedPath(Telephony.Mms.CONTENT_URI, "$mmsId/addr")
        var sender: String? = null
        var toCcCount = 0
        try {
            context.contentResolver.query(
                addrUri,
                arrayOf(Telephony.Mms.Addr.ADDRESS, Telephony.Mms.Addr.TYPE),
                null,
                null,
                null,
            )?.use { cursor ->
                val addrIdx = cursor.getColumnIndex(Telephony.Mms.Addr.ADDRESS)
                val typeIdx = cursor.getColumnIndex(Telephony.Mms.Addr.TYPE)
                while (cursor.moveToNext()) {
                    val address = if (addrIdx >= 0) cursor.getString(addrIdx)?.trim().orEmpty() else ""
                    val type = if (typeIdx >= 0) cursor.getInt(typeIdx) else -1
                    if (address.isEmpty() || address.equals(MMS_INSERT_ADDRESS_TOKEN, ignoreCase = true)) {
                        continue
                    }
                    if (type == MMS_ADDR_TYPE_FROM && sender == null) {
                        sender = address
                    } else if (type == MMS_ADDR_TYPE_TO || type == MMS_ADDR_TYPE_CC) {
                        toCcCount++
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed querying MMS addr for id=$mmsId", e)
        }
        return sender?.let { MmsAddressInfo(sender = it, toCcCount = toCcCount) }
    }

    private fun queryMmsParts(context: Context, mmsId: Long): MmsPartsInfo {
        val partUri = Uri.withAppendedPath(Telephony.Mms.CONTENT_URI, "part")
        val textParts = mutableListOf<String>()
        var hasImage = false
        try {
            context.contentResolver.query(
                partUri,
                arrayOf(Telephony.Mms.Part.CONTENT_TYPE, Telephony.Mms.Part.TEXT),
                "${Telephony.Mms.Part.MSG_ID} = ?",
                arrayOf(mmsId.toString()),
                null,
            )?.use { cursor ->
                val ctIdx = cursor.getColumnIndex(Telephony.Mms.Part.CONTENT_TYPE)
                val textIdx = cursor.getColumnIndex(Telephony.Mms.Part.TEXT)
                while (cursor.moveToNext()) {
                    val ct = if (ctIdx >= 0) cursor.getString(ctIdx)?.trim().orEmpty() else ""
                    if (ct.startsWith("image/", ignoreCase = true)) {
                        hasImage = true
                    } else if (ct.equals("text/plain", ignoreCase = true)) {
                        val text = if (textIdx >= 0) cursor.getString(textIdx)?.trim().orEmpty() else ""
                        if (text.isNotEmpty()) {
                            textParts += text
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed querying MMS parts for id=$mmsId", e)
        }
        return MmsPartsInfo(
            text = textParts.joinToString("\n"),
            hasImage = hasImage,
        )
    }

    const val SOURCE_SCAN_24H = "Scan (24h)"
}
