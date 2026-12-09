package com.smashsms.filter

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Telephony
import android.util.Log
import androidx.core.content.ContextCompat
import com.smashsms.data.AllowedSender
import com.smashsms.service.NotificationGatekeeper
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs
import kotlin.time.Duration.Companion.milliseconds

internal object TelephonyMessageLookup {
    private const val TAG = "TelephonyMessageLookup"
    const val DEFAULT_AWAIT_TIMEOUT_MS = 5_000L
    const val SMS_MATCH_WINDOW_MS = 120_000L
    private const val MMS_ADDR_TYPE_FROM = 137
    private const val MMS_ADDR_TYPE_TO = 151
    private const val MMS_ADDR_TYPE_CC = 130
    private const val MMS_INSERT_ADDRESS_TOKEN = "insert-address-token"
    private const val EPOCH_SECONDS_THRESHOLD = 10_000_000_000L

    data class TelephonySmsRow(
        val id: Long,
        val sender: String,
        val body: String,
        val timestamp: Long,
    )

    data class TelephonyCandidate(
        val id: Long,
        val sender: String,
        val body: String,
        val timestamp: Long,
        val isMms: Boolean,
        val hasImage: Boolean = false,
        val allowUnknownImageBlock: Boolean = true,
    )

    fun hasReadSmsPermission(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_SMS,
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun querySmsInboxSince(context: Context, cutoffTimestamp: Long): List<TelephonyCandidate> {
        if (!hasReadSmsPermission(context)) return emptyList()
        val results = mutableListOf<TelephonyCandidate>()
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
                        results += TelephonyCandidate(
                            id = id,
                            sender = sender,
                            body = body,
                            timestamp = date,
                            isMms = false,
                        )
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed querying recent inbox SMS", e)
        }
        return results
    }

    fun queryMmsInboxSince(context: Context, cutoffTimestamp: Long): List<TelephonyCandidate> {
        if (!hasReadSmsPermission(context)) return emptyList()
        val results = mutableListOf<TelephonyCandidate>()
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
                        results += TelephonyCandidate(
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

    fun findMatchingMmsIdsForSender(
        context: Context,
        normalizedSender: String,
        sinceTimestampMs: Long,
    ): List<Long> {
        if (normalizedSender.isEmpty() || !hasReadSmsPermission(context)) return emptyList()
        return queryMmsInboxSince(context, sinceTimestampMs)
            .filter { AllowedSender.normalize(it.sender) == normalizedSender }
            .map { it.id }
    }

    fun findMatchingSmsIds(
        context: Context,
        sender: String,
        body: String,
        timestampMs: Long,
        windowMs: Long = SMS_MATCH_WINDOW_MS,
    ): List<Long> {
        if (!hasReadSmsPermission(context)) return emptyList()
        val rows = mutableListOf<TelephonySmsRow>()
        val minDate = (timestampMs - windowMs).coerceAtLeast(0L)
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
            windowMs = windowMs,
        )
    }

    suspend fun awaitMatchingSmsIds(
        context: Context,
        sender: String,
        body: String,
        timestampMs: Long,
        windowMs: Long = SMS_MATCH_WINDOW_MS,
        timeoutMs: Long = DEFAULT_AWAIT_TIMEOUT_MS,
    ): List<Long> {
        val immediate = findMatchingSmsIds(context, sender, body, timestampMs, windowMs)
        if (immediate.isNotEmpty() || !hasReadSmsPermission(context)) {
            return immediate
        }
        return awaitTelephonyCondition(
            context = context,
            uris = listOf(Telephony.Sms.CONTENT_URI),
            timeoutMs = timeoutMs,
            query = {
                findMatchingSmsIds(context, sender, body, timestampMs, windowMs)
                    .takeIf { it.isNotEmpty() }
            },
        ) ?: emptyList()
    }

    suspend fun awaitMatchingMmsIdsForSender(
        context: Context,
        normalizedSender: String,
        sinceTimestampMs: Long,
        timeoutMs: Long = DEFAULT_AWAIT_TIMEOUT_MS,
    ): List<Long> {
        val immediate = findMatchingMmsIdsForSender(context, normalizedSender, sinceTimestampMs)
        if (immediate.isNotEmpty() || normalizedSender.isEmpty() || !hasReadSmsPermission(context)) {
            return immediate
        }
        return awaitTelephonyCondition(
            context = context,
            uris = listOf(Telephony.Mms.CONTENT_URI, Telephony.MmsSms.CONTENT_URI),
            timeoutMs = timeoutMs,
            query = {
                findMatchingMmsIdsForSender(context, normalizedSender, sinceTimestampMs)
                    .takeIf { it.isNotEmpty() }
            },
        ) ?: emptyList()
    }

    suspend fun awaitRecentMessageForSender(
        context: Context,
        senderNumber: String?,
        senderDisplay: String?,
        sinceTimestampMs: Long,
        notificationBody: String? = null,
        timeoutMs: Long = DEFAULT_AWAIT_TIMEOUT_MS,
    ): MessageFilterEvaluator.TelephonyFallbackMatch? {
        if (!hasReadSmsPermission(context)) return null
        val immediate = findLatestMessageForSender(
            context = context,
            senderNumber = senderNumber,
            senderDisplay = senderDisplay,
            sinceTimestampMs = sinceTimestampMs,
            notificationBody = notificationBody,
        )
        if (immediate != null) return immediate

        return awaitTelephonyCondition(
            context = context,
            uris = listOf(
                Telephony.MmsSms.CONTENT_URI,
                Telephony.Sms.CONTENT_URI,
                Telephony.Mms.CONTENT_URI,
            ),
            timeoutMs = timeoutMs,
            query = {
                findLatestMessageForSender(
                    context = context,
                    senderNumber = senderNumber,
                    senderDisplay = senderDisplay,
                    sinceTimestampMs = sinceTimestampMs,
                    notificationBody = notificationBody,
                )
            },
        )
    }

    internal fun findLatestMessageForSender(
        context: Context,
        senderNumber: String?,
        senderDisplay: String?,
        sinceTimestampMs: Long,
        notificationBody: String? = null,
    ): MessageFilterEvaluator.TelephonyFallbackMatch? {
        val candidates = (
            querySmsInboxSince(context, sinceTimestampMs) +
                queryMmsInboxSince(context, sinceTimestampMs)
            ).sortedByDescending { it.timestamp }

        val match = selectLatestCandidateForSender(
            candidates = candidates,
            senderNumber = senderNumber,
            senderDisplay = senderDisplay,
            notificationBody = notificationBody,
        ) ?: return null

        return MessageFilterEvaluator.TelephonyFallbackMatch(
            messageId = match.id,
            sender = match.sender,
            body = match.body,
            timestamp = match.timestamp,
            isMms = match.isMms,
            hasImage = match.hasImage,
            allowUnknownImageBlock = match.allowUnknownImageBlock,
        )
    }

    internal fun selectLatestCandidateForSender(
        candidates: List<TelephonyCandidate>,
        senderNumber: String?,
        senderDisplay: String?,
        notificationBody: String? = null,
    ): TelephonyCandidate? {
        val numberKey = AllowedSender.normalize(senderNumber.orEmpty())
        val displayKey = AllowedSender.normalize(senderDisplay.orEmpty())
        if (numberKey.isEmpty() && displayKey.isEmpty()) return null

        val matchingSender = candidates.filter { candidate ->
            val candidateKey = AllowedSender.normalize(candidate.sender)
            if (candidateKey.isEmpty()) {
                false
            } else {
                (numberKey.isNotEmpty() && candidateKey == numberKey) ||
                    (displayKey.isNotEmpty() && candidateKey == displayKey)
            }
        }
        if (matchingSender.isEmpty()) return null

        val snippetPrefix = notificationBody
            ?.takeUnless { it == NotificationGatekeeper.IMAGE_ATTACHMENT_PLACEHOLDER }
            ?.trim()
            ?.take(24)
            ?.takeIf { it.length >= 6 }

        if (snippetPrefix != null) {
            matchingSender.firstOrNull {
                it.body.trim().startsWith(snippetPrefix, ignoreCase = true) ||
                    it.body.contains(snippetPrefix, ignoreCase = true)
            }?.let { return it }
        }
        return matchingSender.first()
    }

    internal fun selectMatchingSmsIds(
        rows: List<TelephonySmsRow>,
        targetSender: String,
        targetBody: String,
        targetTimestampMs: Long,
        windowMs: Long = SMS_MATCH_WINDOW_MS,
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

    private suspend fun <T> awaitTelephonyCondition(
        context: Context,
        uris: List<Uri>,
        timeoutMs: Long,
        query: () -> T?,
    ): T? {
        val changeSignal = Channel<Unit>(Channel.CONFLATED)
        val mainLooper = Looper.getMainLooper()
        val observer = object : ContentObserver(mainLooper?.let { Handler(it) }) {
            override fun onChange(selfChange: Boolean) {
                changeSignal.trySend(Unit)
            }

            override fun onChange(selfChange: Boolean, uri: Uri?) {
                changeSignal.trySend(Unit)
            }
        }
        val resolver = context.contentResolver
        return try {
            for (uri in uris) {
                resolver.registerContentObserver(uri, true, observer)
            }
            // Re-check immediately after registering in case the write landed just before registration.
            query()?.let { return it }

            withTimeoutOrNull(timeoutMs.milliseconds) {
                while (true) {
                    changeSignal.receive()
                    query()?.let { return@withTimeoutOrNull it }
                }
                @Suppress("UNREACHABLE_CODE")
                null
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed awaiting Telephony change", e)
            query()
        } finally {
            try {
                resolver.unregisterContentObserver(observer)
            } catch (_: Exception) {
            }
            changeSignal.close()
        }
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
}
