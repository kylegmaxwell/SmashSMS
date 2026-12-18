package com.smashsms.shizuku

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Telephony
import android.telephony.SubscriptionManager
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import com.smashsms.data.AllowedSender
import com.smashsms.data.MmsMediaBackup
import com.smashsms.service.NotificationGatekeeper
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuRemoteProcess
import java.io.File
import java.lang.reflect.Method
import java.net.URLEncoder
import java.util.UUID

object ShizukuHelper {
    private const val TAG = "ShizukuHelper"
    private const val MMS_BOX_INBOX = 1
    private const val MMS_BOX_DRAFTS = 3
    private const val MMS_TYPE_RETRIEVE_CONF = 132
    private const val MMS_VERSION_1_2 = 18
    private const val MMS_ADDR_TYPE_FROM = 137
    private const val MMS_CHARSET_UTF8 = 106
    private const val MMS_CONTENT_TYPE_MULTIPART_RELATED = "application/vnd.wap.multipart.related"
    private const val DUPLICATE_SMS_SCAN_LIMIT = 200
    private const val DUPLICATE_TIME_SLOP_MS = 60_000L
    private const val DUPLICATE_MMS_TIME_SLOP_SEC = 5L

    internal data class InsertResult(
        val succeeded: Boolean,
        val rowId: Long? = null,
    )

    internal data class SmsInsertSpec(
        val address: String,
        val body: String,
        val dateMs: Long,
        val dateSentMs: Long,
        val threadId: Long? = null,
        val subId: Int? = null,
    )

    internal data class MmsDraftSpec(
        val threadId: Long?,
        val messageId: String,
        val timestampSec: Long,
        val dateSentSec: Long,
        val messageSize: Int,
        val subId: Int? = null,
        val textOnly: Boolean = false,
    )

    internal data class MmsAddrSpec(
        val address: String,
        val type: Int = MMS_ADDR_TYPE_FROM,
        val charset: Int = MMS_CHARSET_UTF8,
    )

    internal data class MmsPartSpec(
        val seq: Int,
        val contentType: String,
        val charset: Int = 0,
        val name: String,
        val contentId: String,
        val contentLocation: String,
        val text: String? = null,
    )

    internal interface DirectTelephonyBridge {
        fun hasPermission(): Boolean
        fun ensureAppWriteSmsAppOp(): Boolean
        fun defaultSmsSubId(): Int?
        fun resolveThreadId(recipients: List<String>): Long?
        fun hasMatchingSmsInInbox(sender: String, body: String, dateSentMs: Long): Boolean
        fun insertSms(spec: SmsInsertSpec): InsertResult
        fun hasMatchingMmsInInbox(sender: String, dateSentSec: Long): Boolean
        fun insertMmsDraft(spec: MmsDraftSpec): InsertResult
        fun findMmsIdByMessageId(messageId: String): Long?
        fun insertMmsAddr(mmsId: Long, spec: MmsAddrSpec): Boolean
        fun insertMmsPart(mmsId: Long, spec: MmsPartSpec): InsertResult
        fun findPartIdByContentId(mmsId: Long, contentId: String): Long?
        fun writeMmsPartBytes(partId: Long, bytes: ByteArray): Boolean
        fun moveMmsToInbox(mmsId: Long, timestampSec: Long): Boolean
        fun deleteSmsById(smsId: Long): Boolean
        fun deleteSmsByAddress(sender: String): Boolean
        fun deleteMmsById(mmsId: Long): Boolean
    }

    @Volatile
    private var appWriteSmsAppOpGranted = false

    private val newProcessMethod: Method? by lazy {
        try {
            Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java,
            ).apply {
                isAccessible = true
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to resolve Shizuku.newProcess", e)
            null
        }
    }

    fun isBinderReady(): Boolean = Shizuku.pingBinder()

    fun hasPermission(): Boolean {
        if (!isBinderReady()) return false
        return try {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (e: Exception) {
            Log.w(TAG, "Failed checking Shizuku permission", e)
            false
        }
    }

    internal fun resolveRestoreTimestampMs(
        originalTimestampMs: Long,
        nowMs: Long = System.currentTimeMillis(),
    ): Long = maxOf(originalTimestampMs, nowMs)

    internal fun resolveRestoreTimestampSec(
        originalTimestampMs: Long,
        nowMs: Long = System.currentTimeMillis(),
    ): Long = (resolveRestoreTimestampMs(originalTimestampMs, nowMs) / 1000L).coerceAtLeast(1L)

    internal fun buildThreadIdUri(sender: String): String =
        buildThreadIdUri(listOf(sender))

    internal fun buildThreadIdUri(recipients: List<String>): String {
        val params = recipients
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("&") { recipient ->
                val encoded = URLEncoder.encode(recipient, Charsets.UTF_8.name()).replace("+", "%20")
                "recipient=$encoded"
            }
        return "content://mms-sms/threadID?$params"
    }

    internal fun hasRestorableTextBody(body: String): Boolean {
        val trimmed = body.trim()
        return trimmed.isNotEmpty() && trimmed != NotificationGatekeeper.IMAGE_ATTACHMENT_PLACEHOLDER
    }

    internal fun normalizeBodyForMatch(body: String): String =
        body.replace("\r\n", "\n")
            .replace('\r', '\n')
            .replace('\n', ' ')
            .replace(Regex("\\s+"), " ")
            .trim()

    internal fun sendersMatch(a: String, b: String): Boolean {
        val keyA = AllowedSender.normalize(a)
        val keyB = AllowedSender.normalize(b)
        return if (keyA.isNotEmpty() && keyB.isNotEmpty()) {
            keyA == keyB
        } else {
            a.trim().equals(b.trim(), ignoreCase = true)
        }
    }

    private fun logInfo(message: String) {
        try {
            Log.i(TAG, message)
        } catch (_: RuntimeException) {
        }
    }

    private fun logWarn(message: String, throwable: Throwable? = null) {
        try {
            if (throwable != null) {
                Log.w(TAG, message, throwable)
            } else {
                Log.w(TAG, message)
            }
        } catch (_: RuntimeException) {
        }
    }

    private fun ensureAppWriteSmsAppOp(packageName: String): Boolean {
        if (appWriteSmsAppOpGranted) return true
        val ok = grantWriteSmsAppOp(packageName)
        if (ok) {
            appWriteSmsAppOpGranted = true
        }
        return ok
    }

    private fun grantWriteSmsAppOp(packageName: String): Boolean {
        val method = newProcessMethod ?: return false
        var process: ShizukuRemoteProcess? = null
        return try {
            val cmd = arrayOf("appops", "set", packageName, "WRITE_SMS", "allow")
            process = method.invoke(null, cmd, null, null) as ShizukuRemoteProcess
            val stdout = process.inputStream.bufferedReader().use { it.readText() }
            val stderr = process.errorStream.bufferedReader().use { it.readText() }
            val exitCode = process.waitFor()
            val combined = "$stdout\n$stderr"
            val ok = exitCode == 0 &&
                !combined.contains("Error", ignoreCase = true) &&
                !combined.contains("Exception")
            if (ok) {
                Log.i(TAG, "Granted WRITE_SMS app-op to $packageName")
            } else {
                Log.w(TAG, "Failed granting WRITE_SMS app-op to $packageName (exit=$exitCode): stdout=$stdout stderr=$stderr")
            }
            ok
        } catch (e: Exception) {
            Log.e(TAG, "Failed executing appops WRITE_SMS for $packageName", e)
            false
        } finally {
            try {
                process?.destroy()
            } catch (_: Exception) {
            }
        }
    }

    private fun resolveDefaultSmsSubId(): Int? {
        return try {
            val subId = SubscriptionManager.getDefaultSmsSubscriptionId()
            subId.takeIf { it != SubscriptionManager.INVALID_SUBSCRIPTION_ID && it >= 0 }
        } catch (_: Exception) {
            null
        }
    }

    @SuppressLint("MissingPermission")
    private fun resolveSelfPhoneNumbers(context: Context): Set<String> {
        val numbers = linkedSetOf<String>()
        try {
            val subManager = context.getSystemService(SubscriptionManager::class.java) ?: return numbers
            val defaultSub = SubscriptionManager.getDefaultSmsSubscriptionId()
            if (defaultSub != SubscriptionManager.INVALID_SUBSCRIPTION_ID && defaultSub >= 0) {
                subManager.getPhoneNumber(defaultSub).takeIf { it.isNotBlank() }?.let { numbers += it }
            }
        } catch (_: Exception) {
        }
        return numbers
    }

    /**
     * Deletes SMS messages matching [sender] via `ContentResolver.delete` after granting
     * `WRITE_SMS` app-op to SmashSMS via Shizuku.
     */
    fun deleteSmsByAddress(sender: String, context: Context): Boolean {
        val bridge = AndroidDirectTelephonyBridge(context.applicationContext)
        return deleteSmsByAddressDirect(sender, bridge)
    }

    internal fun deleteSmsByAddressDirect(
        sender: String,
        bridge: DirectTelephonyBridge,
    ): Boolean {
        if (!bridge.hasPermission()) {
            logWarn("Shizuku unavailable or permission denied; skipping SMS delete")
            return false
        }
        if (!bridge.ensureAppWriteSmsAppOp()) return false
        return bridge.deleteSmsByAddress(sender)
    }

    /**
     * Deletes an SMS by `_id` via `ContentResolver.delete` after granting `WRITE_SMS` app-op
     * to SmashSMS via Shizuku.
     */
    fun deleteSmsById(smsId: Long, context: Context): Boolean {
        val bridge = AndroidDirectTelephonyBridge(context.applicationContext)
        return deleteSmsByIdDirect(smsId, bridge)
    }

    internal fun deleteSmsByIdDirect(
        smsId: Long,
        bridge: DirectTelephonyBridge,
    ): Boolean {
        if (!bridge.hasPermission()) {
            logWarn("Shizuku unavailable or permission denied; skipping SMS delete")
            return false
        }
        if (!bridge.ensureAppWriteSmsAppOp()) return false
        return bridge.deleteSmsById(smsId)
    }

    /**
     * Deletes an MMS by `_id` via `ContentResolver.delete` after granting `WRITE_SMS` app-op
     * to SmashSMS via Shizuku.
     */
    fun deleteMmsById(mmsId: Long, context: Context): Boolean {
        val bridge = AndroidDirectTelephonyBridge(context.applicationContext)
        return deleteMmsByIdDirect(mmsId, bridge)
    }

    internal fun deleteMmsByIdDirect(
        mmsId: Long,
        bridge: DirectTelephonyBridge,
    ): Boolean {
        if (!bridge.hasPermission()) {
            logWarn("Shizuku unavailable or permission denied; skipping MMS delete")
            return false
        }
        if (!bridge.ensureAppWriteSmsAppOp()) return false
        return bridge.deleteMmsById(mmsId)
    }

    /**
     * Restores a previously deleted SMS into `content://sms/inbox` via `ContentResolver.insert`
     * with real `ContentValues` (preserving colons, newlines, quotes, and URLs).
     */
    fun restoreSmsToInbox(
        sender: String,
        body: String,
        timestamp: Long,
        nowMs: Long = System.currentTimeMillis(),
        context: Context,
    ): Boolean {
        val bridge = AndroidDirectTelephonyBridge(context.applicationContext)
        return restoreSmsDirect(
            sender = sender,
            body = body,
            timestampMs = timestamp,
            bridge = bridge,
            nowMs = nowMs,
        )
    }

    internal fun restoreSmsDirect(
        sender: String,
        body: String,
        timestampMs: Long,
        bridge: DirectTelephonyBridge,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        if (!bridge.hasPermission()) {
            logWarn("Shizuku unavailable or permission denied; skipping SMS restore")
            return false
        }
        if (!bridge.ensureAppWriteSmsAppOp()) {
            logWarn("Failed granting WRITE_SMS app-op for SMS restore")
            return false
        }

        if (bridge.hasMatchingSmsInInbox(sender = sender, body = body, dateSentMs = timestampMs)) {
            logInfo("Matching SMS from $sender already exists in inbox; skipping duplicate insert")
            return true
        }

        val threadId = bridge.resolveThreadId(listOf(sender))
        val restoreTimestampMs = resolveRestoreTimestampMs(timestampMs, nowMs)
        val subId = bridge.defaultSmsSubId()

        var result = bridge.insertSms(
            SmsInsertSpec(
                address = sender,
                body = body,
                dateMs = restoreTimestampMs,
                dateSentMs = timestampMs,
                threadId = threadId,
                subId = subId,
            ),
        )
        if (!isValidInsert(result) && subId != null && subId >= 0) {
            result = bridge.insertSms(
                SmsInsertSpec(
                    address = sender,
                    body = body,
                    dateMs = restoreTimestampMs,
                    dateSentMs = timestampMs,
                    threadId = threadId,
                    subId = null,
                ),
            )
        }
        if (!isValidInsert(result) && threadId != null && threadId > 0L) {
            result = bridge.insertSms(
                SmsInsertSpec(
                    address = sender,
                    body = body,
                    dateMs = restoreTimestampMs,
                    dateSentMs = timestampMs,
                    threadId = null,
                    subId = null,
                ),
            )
        }

        return isValidInsert(result)
    }

    /**
     * Restores a previously deleted full MMS backup (all addresses, text/SMIL parts, and binary
     * attachments) into `content://mms/inbox` via `ContentResolver`.
     */
    fun restoreFullMmsToInbox(
        context: Context,
        sender: String,
        timestamp: Long,
        backupDirPath: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        val loaded = MmsMediaBackup.loadManifest(backupDirPath) ?: run {
            Log.w(TAG, "Could not load MMS backup manifest from $backupDirPath")
            return false
        }
        val (backupDir, manifest) = loaded
        val partBytesByFile = linkedMapOf<String, ByteArray>()
        for (part in manifest.parts) {
            val fileName = part.fileName ?: continue
            val partFile = File(backupDir, fileName)
            if (!partFile.isFile) {
                Log.w(TAG, "Missing backed-up MMS part file: ${partFile.absolutePath}")
                return false
            }
            val bytes = try {
                partFile.readBytes()
            } catch (e: Exception) {
                Log.w(TAG, "Failed reading backed-up MMS part file", e)
                return false
            }
            if (bytes.isEmpty()) {
                Log.w(TAG, "Backed-up MMS part file is empty: ${partFile.name}")
                return false
            }
            partBytesByFile[fileName] = bytes
        }

        val appContext = context.applicationContext
        val selfNumbers = resolveSelfPhoneNumbers(appContext)
        val bridge = AndroidDirectTelephonyBridge(appContext)
        return restoreFullMmsDirect(
            sender = sender,
            timestampMs = timestamp,
            manifest = manifest,
            partBytesByFileName = partBytesByFile,
            selfNumbers = selfNumbers,
            bridge = bridge,
            nowMs = nowMs,
        )
    }

    /**
     * Restores a previously deleted MMS (including its backed-up image part) into
     * `content://mms/inbox` via `ContentResolver`.
     */
    fun restoreMmsToInbox(
        context: Context,
        sender: String,
        body: String,
        timestamp: Long,
        mediaFile: File,
        mediaMimeType: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        if (!mediaFile.isFile) {
            Log.w(TAG, "Backed-up MMS media file does not exist: ${mediaFile.absolutePath}")
            return false
        }
        val imageBytes = try {
            mediaFile.readBytes()
        } catch (e: Exception) {
            Log.w(TAG, "Failed reading backed-up MMS media file", e)
            return false
        }
        if (imageBytes.isEmpty()) {
            Log.w(TAG, "Backed-up MMS media file is empty")
            return false
        }

        val bridge = AndroidDirectTelephonyBridge(context.applicationContext)
        return restoreMmsDirect(
            sender = sender,
            body = body,
            timestampMs = timestamp,
            imageBytes = imageBytes,
            mediaMimeType = mediaMimeType,
            bridge = bridge,
            nowMs = nowMs,
        )
    }

    internal fun restoreFullMmsDirect(
        sender: String,
        timestampMs: Long,
        manifest: MmsMediaBackup.MmsBackupManifest,
        partBytesByFileName: Map<String, ByteArray>,
        selfNumbers: Set<String> = emptySet(),
        bridge: DirectTelephonyBridge,
        nowMs: Long = System.currentTimeMillis(),
        messageId: String = "smashsms-restore-${UUID.randomUUID()}",
    ): Boolean {
        if (manifest.parts.isEmpty()) return false
        if (!bridge.hasPermission()) {
            logWarn("Shizuku unavailable or permission denied; skipping full MMS restore")
            return false
        }
        if (!bridge.ensureAppWriteSmsAppOp()) {
            logWarn("Failed granting WRITE_SMS app-op for full MMS restore")
            return false
        }

        val dateSentSec = (timestampMs / 1000L).coerceAtLeast(1L)
        if (bridge.hasMatchingMmsInInbox(sender = sender, dateSentSec = dateSentSec)) {
            logInfo("Matching MMS from $sender already exists in inbox; skipping duplicate insert")
            return true
        }

        val threadRecipients = MmsMediaBackup.resolveThreadRecipients(
            sender = sender,
            addresses = manifest.addresses,
            selfNumbers = selfNumbers,
        )
        var threadId = if (threadRecipients.isNotEmpty()) {
            bridge.resolveThreadId(threadRecipients)
        } else {
            null
        }
        if (threadId == null && sender.isNotBlank()) {
            threadId = bridge.resolveThreadId(listOf(sender))
        }

        val restoreTimestampSec = resolveRestoreTimestampSec(timestampMs, nowMs)
        val totalSize = manifest.parts.sumOf { part ->
            val fileName = part.fileName
            if (fileName != null) {
                partBytesByFileName[fileName]?.size ?: 0
            } else {
                part.text?.toByteArray(Charsets.UTF_8)?.size ?: 0
            }
        }
        val textOnly = manifest.parts.none { part ->
            part.fileName != null || !part.contentType.equals("text/plain", ignoreCase = true)
        }
        val subId = bridge.defaultSmsSubId()

        var draftInsert = bridge.insertMmsDraft(
            MmsDraftSpec(
                threadId = threadId,
                messageId = messageId,
                timestampSec = restoreTimestampSec,
                dateSentSec = dateSentSec,
                messageSize = totalSize,
                subId = subId,
                textOnly = textOnly,
            ),
        )
        if (!isValidInsert(draftInsert) && subId != null && subId >= 0) {
            draftInsert = bridge.insertMmsDraft(
                MmsDraftSpec(
                    threadId = threadId,
                    messageId = messageId,
                    timestampSec = restoreTimestampSec,
                    dateSentSec = dateSentSec,
                    messageSize = totalSize,
                    subId = null,
                    textOnly = textOnly,
                ),
            )
        }
        if (!draftInsert.succeeded) return false

        val mmsId = draftInsert.rowId?.takeIf { it > 0L } ?: bridge.findMmsIdByMessageId(messageId)
        if (mmsId == null || mmsId <= 0L) {
            logWarn("Could not resolve inserted MMS id for $messageId")
            return false
        }

        fun rollback(): Boolean {
            bridge.deleteMmsById(mmsId)
            return false
        }

        val addressesToInsert = manifest.addresses.ifEmpty {
            listOf(MmsMediaBackup.BackedUpAddress(address = sender, type = MMS_ADDR_TYPE_FROM))
        }
        for (addr in addressesToInsert) {
            val addrInserted = bridge.insertMmsAddr(
                mmsId = mmsId,
                spec = MmsAddrSpec(
                    address = addr.address,
                    type = addr.type,
                    charset = addr.charset,
                ),
            )
            if (!addrInserted) return rollback()
        }

        manifest.parts.forEachIndexed { index, part ->
            val contentIdToken = "smashsms_part_$index"
            val name = part.name.ifBlank {
                part.fileName ?: "part_${part.seq}.${MmsMediaBackup.extensionForMimeType(part.contentType)}"
            }
            val cid = if (part.fileName != null) {
                "<$contentIdToken>"
            } else {
                part.contentId.ifBlank { "<$contentIdToken>" }
            }
            val cl = part.contentLocation.ifBlank { name }
            val partInsert = bridge.insertMmsPart(
                mmsId = mmsId,
                spec = MmsPartSpec(
                    seq = part.seq,
                    contentType = part.contentType,
                    charset = part.charset,
                    name = name,
                    contentId = cid,
                    contentLocation = cl,
                    text = if (part.fileName == null) part.text else null,
                ),
            )
            if (!partInsert.succeeded) return rollback()

            val fileName = part.fileName
            if (fileName != null) {
                val bytes = partBytesByFileName[fileName] ?: return rollback()
                val partId = partInsert.rowId?.takeIf { it > 0L }
                    ?: bridge.findPartIdByContentId(mmsId = mmsId, contentId = contentIdToken)
                    ?: return rollback()
                if (!bridge.writeMmsPartBytes(partId, bytes)) return rollback()
            }
        }

        if (!bridge.moveMmsToInbox(mmsId = mmsId, timestampSec = restoreTimestampSec)) {
            return rollback()
        }

        return true
    }

    internal fun restoreMmsDirect(
        sender: String,
        body: String,
        timestampMs: Long,
        imageBytes: ByteArray,
        mediaMimeType: String,
        bridge: DirectTelephonyBridge,
        nowMs: Long = System.currentTimeMillis(),
        messageId: String = "smashsms-restore-${UUID.randomUUID()}",
        contentId: String = "smashsms_img_0",
    ): Boolean {
        if (imageBytes.isEmpty()) return false
        if (!bridge.hasPermission()) {
            logWarn("Shizuku unavailable or permission denied; skipping MMS restore")
            return false
        }
        if (!bridge.ensureAppWriteSmsAppOp()) {
            logWarn("Failed granting WRITE_SMS app-op for MMS restore")
            return false
        }

        val dateSentSec = (timestampMs / 1000L).coerceAtLeast(1L)
        if (bridge.hasMatchingMmsInInbox(sender = sender, dateSentSec = dateSentSec)) {
            logInfo("Matching MMS from $sender already exists in inbox; skipping duplicate insert")
            return true
        }

        val threadId = bridge.resolveThreadId(listOf(sender))
        val restoreTimestampSec = resolveRestoreTimestampSec(timestampMs, nowMs)
        val hasText = hasRestorableTextBody(body)
        val textSize = if (hasText) body.toByteArray(Charsets.UTF_8).size else 0
        val messageSize = imageBytes.size + textSize
        val subId = bridge.defaultSmsSubId()

        var draftInsert = bridge.insertMmsDraft(
            MmsDraftSpec(
                threadId = threadId,
                messageId = messageId,
                timestampSec = restoreTimestampSec,
                dateSentSec = dateSentSec,
                messageSize = messageSize,
                subId = subId,
                textOnly = false,
            ),
        )
        if (!isValidInsert(draftInsert) && subId != null && subId >= 0) {
            draftInsert = bridge.insertMmsDraft(
                MmsDraftSpec(
                    threadId = threadId,
                    messageId = messageId,
                    timestampSec = restoreTimestampSec,
                    dateSentSec = dateSentSec,
                    messageSize = messageSize,
                    subId = null,
                    textOnly = false,
                ),
            )
        }
        if (!draftInsert.succeeded) return false

        val mmsId = draftInsert.rowId?.takeIf { it > 0L } ?: bridge.findMmsIdByMessageId(messageId)
        if (mmsId == null || mmsId <= 0L) {
            logWarn("Could not resolve inserted MMS id for $messageId")
            return false
        }

        fun rollback(): Boolean {
            bridge.deleteMmsById(mmsId)
            return false
        }

        if (!bridge.insertMmsAddr(mmsId = mmsId, spec = MmsAddrSpec(address = sender))) {
            return rollback()
        }

        var seq = 0
        if (hasText) {
            val textInsert = bridge.insertMmsPart(
                mmsId = mmsId,
                spec = MmsPartSpec(
                    seq = seq,
                    contentType = "text/plain",
                    charset = MMS_CHARSET_UTF8,
                    name = "text_0.txt",
                    contentId = "<text_0>",
                    contentLocation = "text_0.txt",
                    text = body,
                ),
            )
            if (!textInsert.succeeded) return rollback()
            seq++
        }

        val ext = MmsMediaBackup.extensionForMimeType(mediaMimeType)
        val fileName = "image.$ext"
        val imagePartInsert = bridge.insertMmsPart(
            mmsId = mmsId,
            spec = MmsPartSpec(
                seq = seq,
                contentType = mediaMimeType,
                charset = 0,
                name = fileName,
                contentId = "<$contentId>",
                contentLocation = fileName,
                text = null,
            ),
        )
        if (!imagePartInsert.succeeded) return rollback()

        val partId = imagePartInsert.rowId?.takeIf { it > 0L }
            ?: bridge.findPartIdByContentId(mmsId = mmsId, contentId = contentId)
            ?: return rollback()

        if (!bridge.writeMmsPartBytes(partId, imageBytes)) return rollback()

        if (!bridge.moveMmsToInbox(mmsId = mmsId, timestampSec = restoreTimestampSec)) {
            return rollback()
        }

        return true
    }

    private fun isValidInsert(result: InsertResult): Boolean =
        result.succeeded && (result.rowId ?: 0L) > 0L

    private class AndroidDirectTelephonyBridge(
        private val context: Context,
    ) : DirectTelephonyBridge {
        override fun hasPermission(): Boolean = ShizukuHelper.hasPermission()

        override fun ensureAppWriteSmsAppOp(): Boolean =
            ensureAppWriteSmsAppOp(context.packageName)

        override fun defaultSmsSubId(): Int? = resolveDefaultSmsSubId()

        override fun resolveThreadId(recipients: List<String>): Long? {
            val cleaned = recipients.map { it.trim() }.filter { it.isNotEmpty() }
            if (cleaned.isEmpty()) return null
            return try {
                val uri = buildThreadIdUri(cleaned).toUri()
                context.contentResolver.query(
                    uri,
                    arrayOf("_id"),
                    null,
                    null,
                    null,
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        cursor.getLong(0).takeIf { it > 0L }
                    } else {
                        null
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "ContentResolver threadId lookup failed", e)
                null
            }
        }

        override fun hasMatchingSmsInInbox(
            sender: String,
            body: String,
            dateSentMs: Long,
        ): Boolean {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_SMS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                return false
            }
            val expectedBody = normalizeBodyForMatch(body)
            val minDateMs = (dateSentMs - DUPLICATE_TIME_SLOP_MS).coerceAtLeast(0L)
            return try {
                context.contentResolver.query(
                    Telephony.Sms.Inbox.CONTENT_URI,
                    arrayOf(
                        Telephony.Sms.ADDRESS,
                        Telephony.Sms.BODY,
                        Telephony.Sms.DATE,
                        Telephony.Sms.DATE_SENT,
                    ),
                    "${Telephony.Sms.DATE} >= ? OR ${Telephony.Sms.DATE_SENT} = ?",
                    arrayOf(minDateMs.toString(), dateSentMs.toString()),
                    "${Telephony.Sms.DATE} DESC",
                )?.use { cursor ->
                    val addrIdx = cursor.getColumnIndex(Telephony.Sms.ADDRESS)
                    val bodyIdx = cursor.getColumnIndex(Telephony.Sms.BODY)
                    var checked = 0
                    while (cursor.moveToNext() && checked < DUPLICATE_SMS_SCAN_LIMIT) {
                        checked++
                        val addr = if (addrIdx >= 0) cursor.getString(addrIdx).orEmpty() else ""
                        val msgBody = if (bodyIdx >= 0) cursor.getString(bodyIdx).orEmpty() else ""
                        if (sendersMatch(addr, sender) &&
                            normalizeBodyForMatch(msgBody) == expectedBody
                        ) {
                            return@use true
                        }
                    }
                    false
                } ?: false
            } catch (e: Exception) {
                Log.w(TAG, "Duplicate SMS inbox check failed", e)
                false
            }
        }

        override fun insertSms(spec: SmsInsertSpec): InsertResult {
            return try {
                val values = ContentValues().apply {
                    put(Telephony.Sms.ADDRESS, spec.address)
                    put(Telephony.Sms.BODY, spec.body)
                    put(Telephony.Sms.DATE, spec.dateMs)
                    put(Telephony.Sms.DATE_SENT, spec.dateSentMs)
                    put(Telephony.Sms.READ, 0)
                    put(Telephony.Sms.SEEN, 0)
                    put(Telephony.Sms.TYPE, Telephony.Sms.MESSAGE_TYPE_INBOX)
                    if (spec.threadId != null && spec.threadId > 0L) {
                        put(Telephony.Sms.THREAD_ID, spec.threadId)
                    }
                    if (spec.subId != null && spec.subId >= 0) {
                        put(Telephony.Sms.SUBSCRIPTION_ID, spec.subId)
                    }
                }
                val uri = context.contentResolver.insert(Telephony.Sms.Inbox.CONTENT_URI, values)
                val rowId = uri?.lastPathSegment?.toLongOrNull()
                if (uri == null || rowId == null || rowId <= 0L) {
                    appWriteSmsAppOpGranted = false
                    Log.w(TAG, "ContentResolver SMS insert returned non-inserted URI: $uri")
                    InsertResult(succeeded = false, rowId = rowId)
                } else {
                    Log.i(TAG, "Restored SMS via ContentResolver: $uri")
                    InsertResult(succeeded = true, rowId = rowId)
                }
            } catch (e: Exception) {
                appWriteSmsAppOpGranted = false
                Log.w(TAG, "ContentResolver SMS insert failed", e)
                InsertResult(succeeded = false)
            }
        }

        override fun hasMatchingMmsInInbox(sender: String, dateSentSec: Long): Boolean {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_SMS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                return false
            }
            val minSec = (dateSentSec - DUPLICATE_MMS_TIME_SLOP_SEC).coerceAtLeast(0L)
            val maxSec = dateSentSec + DUPLICATE_MMS_TIME_SLOP_SEC
            return try {
                val candidateIds = mutableListOf<Long>()
                context.contentResolver.query(
                    Telephony.Mms.Inbox.CONTENT_URI,
                    arrayOf(Telephony.Mms._ID),
                    "${Telephony.Mms.DATE_SENT} = ? OR (${Telephony.Mms.DATE} >= ? AND ${Telephony.Mms.DATE} <= ?)",
                    arrayOf(dateSentSec.toString(), minSec.toString(), maxSec.toString()),
                    "${Telephony.Mms._ID} DESC",
                )?.use { cursor ->
                    while (cursor.moveToNext()) {
                        candidateIds += cursor.getLong(0)
                    }
                }
                for (mmsId in candidateIds) {
                    val hasSender = context.contentResolver.query(
                        "content://mms/$mmsId/addr".toUri(),
                        arrayOf(Telephony.Mms.Addr.ADDRESS),
                        "${Telephony.Mms.Addr.TYPE} = ?",
                        arrayOf(MMS_ADDR_TYPE_FROM.toString()),
                        null,
                    )?.use { cursor ->
                        while (cursor.moveToNext()) {
                            val addr = cursor.getString(0).orEmpty()
                            if (sendersMatch(addr, sender)) return@use true
                        }
                        false
                    } ?: false
                    if (hasSender) return true
                }
                false
            } catch (e: Exception) {
                Log.w(TAG, "Duplicate MMS inbox check failed", e)
                false
            }
        }

        override fun insertMmsDraft(spec: MmsDraftSpec): InsertResult {
            return try {
                val values = ContentValues().apply {
                    put(Telephony.Mms.MESSAGE_BOX, MMS_BOX_DRAFTS)
                    put(Telephony.Mms.DATE, spec.timestampSec)
                    put(Telephony.Mms.DATE_SENT, spec.dateSentSec)
                    put(Telephony.Mms.READ, 0)
                    put(Telephony.Mms.SEEN, 0)
                    put(Telephony.Mms.MESSAGE_TYPE, MMS_TYPE_RETRIEVE_CONF)
                    put(Telephony.Mms.MMS_VERSION, MMS_VERSION_1_2)
                    put(Telephony.Mms.CONTENT_TYPE, MMS_CONTENT_TYPE_MULTIPART_RELATED)
                    put(Telephony.Mms.MESSAGE_ID, spec.messageId)
                    put(Telephony.Mms.MESSAGE_SIZE, spec.messageSize)
                    put(Telephony.Mms.TEXT_ONLY, if (spec.textOnly) 1 else 0)
                    if (spec.threadId != null && spec.threadId > 0L) {
                        put(Telephony.Mms.THREAD_ID, spec.threadId)
                    }
                    if (spec.subId != null && spec.subId >= 0) {
                        put(Telephony.Mms.SUBSCRIPTION_ID, spec.subId)
                    }
                }
                val uri = context.contentResolver.insert(Telephony.Mms.Draft.CONTENT_URI, values)
                val rowId = uri?.lastPathSegment?.toLongOrNull()
                if (uri == null || rowId == null || rowId <= 0L) {
                    appWriteSmsAppOpGranted = false
                    Log.w(TAG, "ContentResolver MMS draft insert returned non-inserted URI: $uri")
                    InsertResult(succeeded = false, rowId = rowId)
                } else {
                    InsertResult(succeeded = true, rowId = rowId)
                }
            } catch (e: Exception) {
                appWriteSmsAppOpGranted = false
                Log.w(TAG, "ContentResolver MMS draft insert failed", e)
                InsertResult(succeeded = false)
            }
        }

        override fun findMmsIdByMessageId(messageId: String): Long? {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_SMS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                return null
            }
            return try {
                context.contentResolver.query(
                    Telephony.Mms.CONTENT_URI,
                    arrayOf(Telephony.Mms._ID),
                    "${Telephony.Mms.MESSAGE_ID} = ?",
                    arrayOf(messageId),
                    "${Telephony.Mms._ID} DESC",
                )?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getLong(0) else null
                }
            } catch (e: Exception) {
                Log.w(TAG, "ContentResolver lookup failed for MMS m_id", e)
                null
            }
        }

        override fun insertMmsAddr(mmsId: Long, spec: MmsAddrSpec): Boolean {
            return try {
                val values = ContentValues().apply {
                    put(Telephony.Mms.Addr.ADDRESS, spec.address)
                    put(Telephony.Mms.Addr.TYPE, spec.type)
                    put(Telephony.Mms.Addr.CHARSET, spec.charset)
                }
                val uri = context.contentResolver.insert(
                    "content://mms/$mmsId/addr".toUri(),
                    values,
                )
                uri != null
            } catch (e: Exception) {
                appWriteSmsAppOpGranted = false
                Log.w(TAG, "ContentResolver MMS addr insert failed for id=$mmsId", e)
                false
            }
        }

        override fun insertMmsPart(mmsId: Long, spec: MmsPartSpec): InsertResult {
            return try {
                val values = ContentValues().apply {
                    put(Telephony.Mms.Part.SEQ, spec.seq)
                    put(Telephony.Mms.Part.CONTENT_TYPE, spec.contentType)
                    if (spec.charset > 0) {
                        put(Telephony.Mms.Part.CHARSET, spec.charset)
                    }
                    put(Telephony.Mms.Part.NAME, spec.name)
                    put(Telephony.Mms.Part.CONTENT_ID, spec.contentId)
                    put(Telephony.Mms.Part.CONTENT_LOCATION, spec.contentLocation)
                    if (spec.text != null) {
                        put(Telephony.Mms.Part.TEXT, spec.text)
                    }
                }
                val uri = context.contentResolver.insert(
                    "content://mms/$mmsId/part".toUri(),
                    values,
                )
                if (uri == null) {
                    appWriteSmsAppOpGranted = false
                    InsertResult(succeeded = false)
                } else {
                    InsertResult(succeeded = true, rowId = uri.lastPathSegment?.toLongOrNull())
                }
            } catch (e: Exception) {
                appWriteSmsAppOpGranted = false
                Log.w(TAG, "ContentResolver MMS part insert failed for id=$mmsId", e)
                InsertResult(succeeded = false)
            }
        }

        override fun findPartIdByContentId(mmsId: Long, contentId: String): Long? {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_SMS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                return null
            }
            val partUri = Uri.withAppendedPath(Telephony.Mms.CONTENT_URI, "part")
            return try {
                context.contentResolver.query(
                    partUri,
                    arrayOf(Telephony.Mms.Part._ID),
                    "${Telephony.Mms.Part.MSG_ID} = ? AND ${Telephony.Mms.Part.CONTENT_ID} = ?",
                    arrayOf(mmsId.toString(), "<$contentId>"),
                    "${Telephony.Mms.Part._ID} DESC",
                )?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getLong(0) else null
                }
            } catch (e: Exception) {
                Log.w(TAG, "ContentResolver lookup failed for MMS partId", e)
                null
            }
        }

        override fun writeMmsPartBytes(partId: Long, bytes: ByteArray): Boolean {
            return try {
                val partUri = "content://mms/part/$partId".toUri()
                val stream = context.contentResolver.openOutputStream(partUri, "w")
                    ?: context.contentResolver.openOutputStream(partUri)
                    ?: return false
                stream.use { out ->
                    out.write(bytes)
                    out.flush()
                }
                true
            } catch (e: Exception) {
                appWriteSmsAppOpGranted = false
                Log.w(TAG, "ContentResolver MMS part write failed for partId=$partId", e)
                false
            }
        }

        override fun moveMmsToInbox(mmsId: Long, timestampSec: Long): Boolean {
            return try {
                val values = ContentValues().apply {
                    put(Telephony.Mms.MESSAGE_BOX, MMS_BOX_INBOX)
                    put(Telephony.Mms.DATE, timestampSec)
                    put(Telephony.Mms.READ, 0)
                    put(Telephony.Mms.SEEN, 0)
                }
                val updated = context.contentResolver.update(
                    "content://mms/$mmsId".toUri(),
                    values,
                    null,
                    null,
                )
                if (updated > 0) {
                    Log.i(TAG, "Restored MMS id=$mmsId via ContentResolver")
                    true
                } else {
                    false
                }
            } catch (e: Exception) {
                appWriteSmsAppOpGranted = false
                Log.w(TAG, "ContentResolver MMS move-to-inbox failed for id=$mmsId", e)
                false
            }
        }

        override fun deleteSmsById(smsId: Long): Boolean {
            return try {
                val deleted = context.contentResolver.delete(
                    Telephony.Sms.CONTENT_URI,
                    "${Telephony.Sms._ID} = ?",
                    arrayOf(smsId.toString()),
                )
                if (deleted > 0) {
                    Log.i(TAG, "Deleted SMS id=$smsId via ContentResolver")
                    true
                } else {
                    false
                }
            } catch (e: Exception) {
                appWriteSmsAppOpGranted = false
                Log.w(TAG, "ContentResolver delete failed for SMS id=$smsId", e)
                false
            }
        }

        override fun deleteSmsByAddress(sender: String): Boolean {
            return try {
                val deleted = context.contentResolver.delete(
                    Telephony.Sms.CONTENT_URI,
                    "${Telephony.Sms.ADDRESS} = ?",
                    arrayOf(sender),
                )
                if (deleted > 0) {
                    Log.i(TAG, "Deleted SMS for $sender via ContentResolver (count=$deleted)")
                    true
                } else {
                    false
                }
            } catch (e: Exception) {
                appWriteSmsAppOpGranted = false
                Log.w(TAG, "ContentResolver delete failed for SMS sender=$sender", e)
                false
            }
        }

        override fun deleteMmsById(mmsId: Long): Boolean {
            return try {
                val deleted = context.contentResolver.delete(
                    Telephony.Mms.CONTENT_URI,
                    "${Telephony.Mms._ID} = ?",
                    arrayOf(mmsId.toString()),
                )
                if (deleted > 0) {
                    Log.i(TAG, "Deleted MMS id=$mmsId via ContentResolver")
                    true
                } else {
                    false
                }
            } catch (e: Exception) {
                appWriteSmsAppOpGranted = false
                Log.w(TAG, "ContentResolver delete failed for MMS id=$mmsId", e)
                false
            }
        }
    }
}
