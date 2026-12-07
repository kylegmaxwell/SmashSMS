package com.smashsms.shizuku

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Telephony
import android.telephony.SubscriptionManager
import android.util.Log
import androidx.core.content.ContextCompat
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
    private const val SHELL_PACKAGE = "com.android.shell"
    private const val MMS_BOX_INBOX = 1
    private const val MMS_BOX_DRAFTS = 3
    private const val MMS_TYPE_RETRIEVE_CONF = 132
    private const val MMS_VERSION_1_2 = 18
    private const val MMS_ADDR_TYPE_FROM = 137
    private const val MMS_CHARSET_UTF8 = 106
    private const val MMS_CONTENT_TYPE_MULTIPART_RELATED = "application/vnd.wap.multipart.related"
    private val ROW_ID_REGEX = Regex("""_id=(\d+)""")
    private val INSERTED_ROW_ID_REGEX =
        Regex("""content://(?:sms|mms)/(?:[a-z]+/)?(\d+)""", RegexOption.IGNORE_CASE)

    internal data class ShizukuCommandResult(
        val success: Boolean,
        val stdout: String = "",
        val stderr: String = "",
    )

    internal interface SmsRestoreBridge {
        fun hasPermission(): Boolean
        fun ensureWriteSmsAppOp(): Boolean
        fun runCommand(
            cmd: Array<String>,
            actionLabel: String,
        ): ShizukuCommandResult

        fun defaultSmsSubId(): Int?
        fun isSmsInInbox(
            smsId: Long?,
            sender: String,
            body: String,
            minTimestampMs: Long,
        ): Boolean
    }

    internal interface MmsRestoreBridge {
        fun hasPermission(): Boolean
        fun ensureWriteSmsAppOp(): Boolean
        fun runCommand(
            cmd: Array<String>,
            actionLabel: String,
            stdinBytes: ByteArray? = null,
        ): ShizukuCommandResult

        fun findMmsIdByMessageId(messageId: String): Long?
        fun findPartIdByContentId(mmsId: Long, contentId: String): Long?
        fun defaultSmsSubId(): Int?
        fun isMmsInInbox(mmsId: Long): Boolean = true
    }

    @Volatile
    private var writeSmsAppOpGranted = false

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

    internal fun buildDeleteCommand(sender: String): Array<String> {
        val escapedSender = sender.replace("'", "''")
        return arrayOf(
            "content",
            "delete",
            "--uri",
            "content://sms",
            "--where",
            "address='$escapedSender'",
        )
    }

    internal fun buildDeleteByIdCommand(smsId: Long): Array<String> {
        return arrayOf(
            "content",
            "delete",
            "--uri",
            "content://sms",
            "--where",
            "_id=$smsId",
        )
    }

    internal fun buildDeleteMmsByIdCommand(mmsId: Long): Array<String> {
        return arrayOf(
            "content",
            "delete",
            "--uri",
            "content://mms",
            "--where",
            "_id=$mmsId",
        )
    }

    internal fun resolveRestoreTimestampMs(
        originalTimestampMs: Long,
        nowMs: Long = System.currentTimeMillis(),
    ): Long = maxOf(originalTimestampMs, nowMs)

    internal fun resolveRestoreTimestampSec(
        originalTimestampMs: Long,
        nowMs: Long = System.currentTimeMillis(),
    ): Long = (resolveRestoreTimestampMs(originalTimestampMs, nowMs) / 1000L).coerceAtLeast(1L)

    internal fun buildRestoreCommand(
        sender: String,
        body: String,
        timestamp: Long,
        dateSent: Long = timestamp,
        subId: Int? = null,
        threadId: Long? = null,
    ): Array<String> {
        val sanitizedBody = body
            .replace("\r\n", " ")
            .replace('\n', ' ')
            .replace('\r', ' ')
        val args = mutableListOf(
            "content",
            "insert",
            "--uri",
            "content://sms/inbox",
            "--bind",
            "address:s:$sender",
            "--bind",
            "body:s:$sanitizedBody",
            "--bind",
            "date:l:$timestamp",
            "--bind",
            "date_sent:l:$dateSent",
            "--bind",
            "read:i:0",
            "--bind",
            "seen:i:0",
            "--bind",
            "type:i:1",
        )
        if (threadId != null && threadId > 0L) {
            args.add("--bind")
            args.add("thread_id:l:$threadId")
        }
        if (subId != null && subId >= 0) {
            args.add("--bind")
            args.add("sub_id:i:$subId")
        }
        return args.toTypedArray()
    }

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

    internal fun buildThreadIdQueryCommand(sender: String): Array<String> =
        buildThreadIdQueryCommand(listOf(sender))

    internal fun buildThreadIdQueryCommand(recipients: List<String>): Array<String> {
        return arrayOf(
            "content",
            "query",
            "--uri",
            buildThreadIdUri(recipients),
            "--projection",
            "_id",
        )
    }

    internal fun parseIdFromContentQueryOutput(stdout: String): Long? {
        return ROW_ID_REGEX.find(stdout)?.groupValues?.getOrNull(1)?.toLongOrNull()
    }

    internal fun parseInsertedRowId(stdout: String): Long? {
        return INSERTED_ROW_ID_REGEX.find(stdout)?.groupValues?.getOrNull(1)?.toLongOrNull()
    }

    internal fun isCommandOutputSuccessful(
        cmd: Array<String>,
        exitCode: Int,
        stdout: String,
        stderr: String,
    ): Boolean {
        if (exitCode != 0) return false
        val combined = "$stdout\n$stderr"
        val hasError = combined.contains("[ERROR]", ignoreCase = true) ||
            combined.contains("Error while accessing provider", ignoreCase = true) ||
            combined.contains("Permission Denial", ignoreCase = true) ||
            combined.contains("SecurityException") ||
            combined.contains("IllegalArgumentException") ||
            combined.contains("IllegalStateException") ||
            combined.contains("SQLiteException") ||
            combined.contains("NullPointerException") ||
            combined.contains("Unknown URI", ignoreCase = true)
        if (hasError) return false

        if (cmd.firstOrNull() == "content" && cmd.getOrNull(1) == "insert") {
            if (stdout.contains("uri=null", ignoreCase = true) ||
                stdout.contains("Result: null", ignoreCase = true)
            ) {
                return false
            }
            return stdout.contains("content://", ignoreCase = true)
        }
        return true
    }

    internal fun buildMmsDraftInsertCommand(
        threadId: Long?,
        messageId: String,
        timestampSec: Long,
        dateSentSec: Long,
        messageSize: Int,
        subId: Int? = null,
        textOnly: Boolean = false,
    ): Array<String> {
        val args = mutableListOf(
            "content",
            "insert",
            "--uri",
            "content://mms/drafts",
            "--bind",
            "msg_box:i:$MMS_BOX_DRAFTS",
            "--bind",
            "date:l:$timestampSec",
            "--bind",
            "date_sent:l:$dateSentSec",
            "--bind",
            "read:i:0",
            "--bind",
            "seen:i:0",
            "--bind",
            "m_type:i:$MMS_TYPE_RETRIEVE_CONF",
            "--bind",
            "v:i:$MMS_VERSION_1_2",
            "--bind",
            "ct_t:s:$MMS_CONTENT_TYPE_MULTIPART_RELATED",
            "--bind",
            "m_id:s:$messageId",
            "--bind",
            "m_size:i:$messageSize",
            "--bind",
            "text_only:i:${if (textOnly) 1 else 0}",
        )
        if (threadId != null && threadId > 0L) {
            args.add("--bind")
            args.add("thread_id:l:$threadId")
        }
        if (subId != null && subId >= 0) {
            args.add("--bind")
            args.add("sub_id:i:$subId")
        }
        return args.toTypedArray()
    }

    internal fun buildMmsIdQueryCommand(messageId: String): Array<String> {
        val escapedId = messageId.replace("'", "''")
        return arrayOf(
            "content",
            "query",
            "--uri",
            "content://mms",
            "--projection",
            "_id",
            "--where",
            "m_id='$escapedId'",
        )
    }

    internal fun buildMmsAddrInsertCommand(
        mmsId: Long,
        sender: String,
        type: Int = MMS_ADDR_TYPE_FROM,
        charset: Int = MMS_CHARSET_UTF8,
    ): Array<String> {
        return arrayOf(
            "content",
            "insert",
            "--uri",
            "content://mms/$mmsId/addr",
            "--bind",
            "address:s:$sender",
            "--bind",
            "type:i:$type",
            "--bind",
            "charset:i:$charset",
        )
    }

    internal fun buildMmsTextPartInsertCommand(
        mmsId: Long,
        body: String,
        seq: Int = 0,
    ): Array<String> {
        return arrayOf(
            "content",
            "insert",
            "--uri",
            "content://mms/$mmsId/part",
            "--bind",
            "seq:i:$seq",
            "--bind",
            "ct:s:text/plain",
            "--bind",
            "chset:i:$MMS_CHARSET_UTF8",
            "--bind",
            "name:s:text_0.txt",
            "--bind",
            "cid:s:<text_0>",
            "--bind",
            "cl:s:text_0.txt",
            "--bind",
            "text:s:$body",
        )
    }

    internal fun buildMmsImagePartInsertCommand(
        mmsId: Long,
        mimeType: String,
        fileName: String,
        contentId: String,
        seq: Int,
    ): Array<String> {
        return arrayOf(
            "content",
            "insert",
            "--uri",
            "content://mms/$mmsId/part",
            "--bind",
            "seq:i:$seq",
            "--bind",
            "ct:s:$mimeType",
            "--bind",
            "name:s:$fileName",
            "--bind",
            "cid:s:<$contentId>",
            "--bind",
            "cl:s:$fileName",
        )
    }

    internal fun buildMmsGenericPartInsertCommand(
        mmsId: Long,
        part: MmsMediaBackup.BackedUpPart,
        contentIdToken: String,
    ): Array<String> {
        val args = mutableListOf(
            "content",
            "insert",
            "--uri",
            "content://mms/$mmsId/part",
            "--bind",
            "seq:i:${part.seq}",
            "--bind",
            "ct:s:${part.contentType}",
        )
        if (part.charset > 0) {
            args.add("--bind")
            args.add("chset:i:${part.charset}")
        }
        val name = part.name.ifBlank {
            part.fileName ?: "part_${part.seq}.${MmsMediaBackup.extensionForMimeType(part.contentType)}"
        }
        args.add("--bind")
        args.add("name:s:$name")
        val cid = if (part.fileName != null) "<$contentIdToken>" else part.contentId.ifBlank { "<$contentIdToken>" }
        args.add("--bind")
        args.add("cid:s:$cid")
        val cl = part.contentLocation.ifBlank { name }
        args.add("--bind")
        args.add("cl:s:$cl")
        if (part.fileName == null && part.text != null) {
            args.add("--bind")
            args.add("text:s:${part.text}")
        }
        return args.toTypedArray()
    }

    internal fun buildMmsPartIdQueryCommand(
        mmsId: Long,
        contentId: String,
    ): Array<String> {
        val escapedCid = contentId.replace("'", "''")
        return arrayOf(
            "content",
            "query",
            "--uri",
            "content://mms/part",
            "--projection",
            "_id",
            "--where",
            "mid=$mmsId AND cid='<$escapedCid>'",
        )
    }

    internal fun buildMmsPartWriteCommand(partId: Long): Array<String> {
        return arrayOf(
            "content",
            "write",
            "--uri",
            "content://mms/part/$partId",
        )
    }

    internal fun buildMmsMoveToInboxCommand(
        mmsId: Long,
        timestampSec: Long,
    ): Array<String> {
        return arrayOf(
            "content",
            "update",
            "--uri",
            "content://mms/$mmsId",
            "--bind",
            "msg_box:i:$MMS_BOX_INBOX",
            "--bind",
            "date:l:$timestampSec",
            "--bind",
            "read:i:0",
            "--bind",
            "seen:i:0",
        )
    }

    internal fun hasRestorableTextBody(body: String): Boolean {
        val trimmed = body.trim()
        return trimmed.isNotEmpty() && trimmed != NotificationGatekeeper.IMAGE_ATTACHMENT_PLACEHOLDER
    }

    private fun ensureWriteSmsAppOp(): Boolean {
        if (writeSmsAppOpGranted) return true
        val ok = runShizukuCommand(
            arrayOf("appops", "set", SHELL_PACKAGE, "WRITE_SMS", "allow"),
            actionLabel = "appops WRITE_SMS allow",
        ).success
        if (ok) {
            writeSmsAppOpGranted = true
        }
        return ok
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
     * Executes `content delete --uri content://sms --where "address='<ESCAPED_SENDER>'"`
     * via Shizuku.newProcess().
     */
    fun deleteSmsByAddress(sender: String): Boolean {
        if (!hasPermission()) {
            Log.w(TAG, "Shizuku unavailable or permission denied; skipping telephony delete")
            return false
        }
        ensureWriteSmsAppOp()
        return runShizukuCommand(
            cmd = buildDeleteCommand(sender),
            actionLabel = "Deleted SMS for $sender",
        ).success
    }

    /**
     * Executes `content delete --uri content://sms --where "_id=<ID>"` via Shizuku.newProcess().
     */
    fun deleteSmsById(smsId: Long): Boolean {
        if (!hasPermission()) {
            Log.w(TAG, "Shizuku unavailable or permission denied; skipping telephony delete")
            return false
        }
        ensureWriteSmsAppOp()
        return runShizukuCommand(
            cmd = buildDeleteByIdCommand(smsId),
            actionLabel = "Deleted SMS id=$smsId",
        ).success
    }

    /**
     * Executes `content delete --uri content://mms --where "_id=<ID>"` via Shizuku.newProcess().
     */
    fun deleteMmsById(mmsId: Long): Boolean {
        if (!hasPermission()) {
            Log.w(TAG, "Shizuku unavailable or permission denied; skipping MMS telephony delete")
            return false
        }
        ensureWriteSmsAppOp()
        return runShizukuCommand(
            cmd = buildDeleteMmsByIdCommand(mmsId),
            actionLabel = "Deleted MMS id=$mmsId",
        ).success
    }

    /**
     * Restores a previously deleted SMS into `content://sms/inbox` via Shizuku so it reappears
     * in Google Messages (where the user can add the sender to Contacts).
     */
    fun restoreSmsToInbox(
        sender: String,
        body: String,
        timestamp: Long,
        nowMs: Long = System.currentTimeMillis(),
        context: Context? = null,
    ): Boolean {
        val bridge = AndroidSmsRestoreBridge(context?.applicationContext)
        return restoreSmsWithBridge(
            sender = sender,
            body = body,
            timestampMs = timestamp,
            bridge = bridge,
            nowMs = nowMs,
        )
    }

    internal fun restoreSmsWithBridge(
        sender: String,
        body: String,
        timestampMs: Long,
        bridge: SmsRestoreBridge,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        if (!bridge.hasPermission()) {
            Log.w(TAG, "Shizuku unavailable or permission denied; skipping telephony restore")
            return false
        }
        bridge.ensureWriteSmsAppOp()

        val threadResult = bridge.runCommand(
            cmd = buildThreadIdQueryCommand(sender),
            actionLabel = "Resolved SMS thread for $sender",
        )
        val threadId = if (threadResult.success) {
            parseIdFromContentQueryOutput(threadResult.stdout)
        } else {
            null
        }

        val restoreTimestampMs = resolveRestoreTimestampMs(timestampMs, nowMs)
        val subId = bridge.defaultSmsSubId()
        val sanitizedBody = body
            .replace("\r\n", " ")
            .replace('\n', ' ')
            .replace('\r', ' ')

        var insertResult = bridge.runCommand(
            cmd = buildRestoreCommand(
                sender = sender,
                body = body,
                timestamp = restoreTimestampMs,
                dateSent = timestampMs,
                subId = subId,
                threadId = threadId,
            ),
            actionLabel = "Restored SMS from $sender",
        )

        if (!insertResult.success && subId != null && subId >= 0) {
            insertResult = bridge.runCommand(
                cmd = buildRestoreCommand(
                    sender = sender,
                    body = body,
                    timestamp = restoreTimestampMs,
                    dateSent = timestampMs,
                    subId = null,
                    threadId = threadId,
                ),
                actionLabel = "Retried SMS restore without sub_id for $sender",
            )
        }

        if (!insertResult.success && threadId != null && threadId > 0L) {
            insertResult = bridge.runCommand(
                cmd = buildRestoreCommand(
                    sender = sender,
                    body = body,
                    timestamp = restoreTimestampMs,
                    dateSent = timestampMs,
                    subId = null,
                    threadId = null,
                ),
                actionLabel = "Retried SMS restore without thread_id for $sender",
            )
        }

        if (!insertResult.success) {
            return false
        }

        val insertedId = parseInsertedRowId(insertResult.stdout)
        return bridge.isSmsInInbox(
            smsId = insertedId,
            sender = sender,
            body = sanitizedBody,
            minTimestampMs = restoreTimestampMs - 5_000L,
        )
    }

    /**
     * Restores a previously deleted full MMS backup (all addresses, text/SMIL parts, and binary
     * attachments) into `content://mms/inbox` via Shizuku.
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
        val bridge = AndroidMmsRestoreBridge(appContext)
        return restoreFullMmsWithBridge(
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
     * `content://mms/inbox` via Shizuku so it reappears with its image in Google Messages.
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

        val bridge = AndroidMmsRestoreBridge(context.applicationContext)
        return restoreMmsWithBridge(
            sender = sender,
            body = body,
            timestampMs = timestamp,
            imageBytes = imageBytes,
            mediaMimeType = mediaMimeType,
            bridge = bridge,
            nowMs = nowMs,
        )
    }

    internal fun restoreFullMmsWithBridge(
        sender: String,
        timestampMs: Long,
        manifest: MmsMediaBackup.MmsBackupManifest,
        partBytesByFileName: Map<String, ByteArray>,
        selfNumbers: Set<String> = emptySet(),
        bridge: MmsRestoreBridge,
        nowMs: Long = System.currentTimeMillis(),
        messageId: String = "smashsms-restore-${UUID.randomUUID()}",
    ): Boolean {
        if (manifest.parts.isEmpty()) return false
        if (!bridge.hasPermission()) {
            Log.w(TAG, "Shizuku unavailable or permission denied; skipping full MMS restore")
            return false
        }
        bridge.ensureWriteSmsAppOp()

        val threadRecipients = MmsMediaBackup.resolveThreadRecipients(
            sender = sender,
            addresses = manifest.addresses,
            selfNumbers = selfNumbers,
        )
        var threadId = if (threadRecipients.isNotEmpty()) {
            val threadResult = bridge.runCommand(
                cmd = buildThreadIdQueryCommand(threadRecipients),
                actionLabel = "Resolved MMS thread for $sender",
            )
            if (threadResult.success) parseIdFromContentQueryOutput(threadResult.stdout) else null
        } else {
            null
        }
        if (threadId == null && sender.isNotBlank()) {
            val fallbackThreadResult = bridge.runCommand(
                cmd = buildThreadIdQueryCommand(sender),
                actionLabel = "Resolved fallback MMS thread for $sender",
            )
            if (fallbackThreadResult.success) {
                threadId = parseIdFromContentQueryOutput(fallbackThreadResult.stdout)
            }
        }

        val restoreTimestampSec = resolveRestoreTimestampSec(timestampMs, nowMs)
        val dateSentSec = (timestampMs / 1000L).coerceAtLeast(1L)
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

        val draftInsert = bridge.runCommand(
            cmd = buildMmsDraftInsertCommand(
                threadId = threadId,
                messageId = messageId,
                timestampSec = restoreTimestampSec,
                dateSentSec = dateSentSec,
                messageSize = totalSize,
                subId = bridge.defaultSmsSubId(),
                textOnly = textOnly,
            ),
            actionLabel = "Inserted MMS draft for $sender",
        )
        if (!draftInsert.success) return false

        val mmsId = parseInsertedRowId(draftInsert.stdout) ?: bridge.findMmsIdByMessageId(messageId)
        if (mmsId == null) {
            Log.w(TAG, "Could not resolve inserted MMS id for $messageId")
            return false
        }

        fun rollback(): Boolean {
            bridge.runCommand(
                cmd = buildDeleteMmsByIdCommand(mmsId),
                actionLabel = "Rolled back incomplete MMS id=$mmsId",
            )
            return false
        }

        val addressesToInsert = manifest.addresses.ifEmpty {
            listOf(MmsMediaBackup.BackedUpAddress(address = sender, type = MMS_ADDR_TYPE_FROM))
        }
        for (addr in addressesToInsert) {
            val addrInsert = bridge.runCommand(
                cmd = buildMmsAddrInsertCommand(
                    mmsId = mmsId,
                    sender = addr.address,
                    type = addr.type,
                    charset = addr.charset,
                ),
                actionLabel = "Inserted MMS addr type=${addr.type} for id=$mmsId",
            )
            if (!addrInsert.success) return rollback()
        }

        manifest.parts.forEachIndexed { index, part ->
            val contentIdToken = "smashsms_part_$index"
            val partInsert = bridge.runCommand(
                cmd = buildMmsGenericPartInsertCommand(
                    mmsId = mmsId,
                    part = part,
                    contentIdToken = contentIdToken,
                ),
                actionLabel = "Inserted MMS part seq=${part.seq} (${part.contentType}) for id=$mmsId",
            )
            if (!partInsert.success) return rollback()

            val fileName = part.fileName
            if (fileName != null) {
                val bytes = partBytesByFileName[fileName] ?: return rollback()
                val partId = parseInsertedRowId(partInsert.stdout)
                    ?: bridge.findPartIdByContentId(mmsId = mmsId, contentId = contentIdToken)
                    ?: return rollback()
                val writeResult = bridge.runCommand(
                    cmd = buildMmsPartWriteCommand(partId),
                    actionLabel = "Wrote MMS part bytes for partId=$partId",
                    stdinBytes = bytes,
                )
                if (!writeResult.success) return rollback()
            }
        }

        val moveToInbox = bridge.runCommand(
            cmd = buildMmsMoveToInboxCommand(mmsId = mmsId, timestampSec = restoreTimestampSec),
            actionLabel = "Moved MMS id=$mmsId to inbox",
        )
        if (!moveToInbox.success || !bridge.isMmsInInbox(mmsId)) return rollback()

        return true
    }

    internal fun restoreMmsWithBridge(
        sender: String,
        body: String,
        timestampMs: Long,
        imageBytes: ByteArray,
        mediaMimeType: String,
        bridge: MmsRestoreBridge,
        nowMs: Long = System.currentTimeMillis(),
        messageId: String = "smashsms-restore-${UUID.randomUUID()}",
        contentId: String = "smashsms_img_0",
    ): Boolean {
        if (imageBytes.isEmpty()) return false
        if (!bridge.hasPermission()) {
            Log.w(TAG, "Shizuku unavailable or permission denied; skipping MMS restore")
            return false
        }
        bridge.ensureWriteSmsAppOp()

        val threadResult = bridge.runCommand(
            cmd = buildThreadIdQueryCommand(sender),
            actionLabel = "Resolved MMS thread for $sender",
        )
        val threadId = if (threadResult.success) {
            parseIdFromContentQueryOutput(threadResult.stdout)
        } else {
            null
        }

        val restoreTimestampSec = resolveRestoreTimestampSec(timestampMs, nowMs)
        val dateSentSec = (timestampMs / 1000L).coerceAtLeast(1L)
        val hasText = hasRestorableTextBody(body)
        val textSize = if (hasText) body.toByteArray(Charsets.UTF_8).size else 0
        val messageSize = imageBytes.size + textSize

        val draftInsert = bridge.runCommand(
            cmd = buildMmsDraftInsertCommand(
                threadId = threadId,
                messageId = messageId,
                timestampSec = restoreTimestampSec,
                dateSentSec = dateSentSec,
                messageSize = messageSize,
                subId = bridge.defaultSmsSubId(),
            ),
            actionLabel = "Inserted MMS draft for $sender",
        )
        if (!draftInsert.success) return false

        val mmsId = bridge.findMmsIdByMessageId(messageId)
        if (mmsId == null) {
            Log.w(TAG, "Could not resolve inserted MMS id for $messageId")
            return false
        }

        fun rollback(): Boolean {
            bridge.runCommand(
                cmd = buildDeleteMmsByIdCommand(mmsId),
                actionLabel = "Rolled back incomplete MMS id=$mmsId",
            )
            return false
        }

        val addrInsert = bridge.runCommand(
            cmd = buildMmsAddrInsertCommand(mmsId = mmsId, sender = sender),
            actionLabel = "Inserted MMS sender address for id=$mmsId",
        )
        if (!addrInsert.success) return rollback()

        var seq = 0
        if (hasText) {
            val textInsert = bridge.runCommand(
                cmd = buildMmsTextPartInsertCommand(mmsId = mmsId, body = body, seq = seq),
                actionLabel = "Inserted MMS text part for id=$mmsId",
            )
            if (!textInsert.success) return rollback()
            seq++
        }

        val ext = MmsMediaBackup.extensionForMimeType(mediaMimeType)
        val fileName = "image.$ext"
        val imagePartInsert = bridge.runCommand(
            cmd = buildMmsImagePartInsertCommand(
                mmsId = mmsId,
                mimeType = mediaMimeType,
                fileName = fileName,
                contentId = contentId,
                seq = seq,
            ),
            actionLabel = "Inserted MMS image part for id=$mmsId",
        )
        if (!imagePartInsert.success) return rollback()

        val partId = bridge.findPartIdByContentId(mmsId = mmsId, contentId = contentId)
            ?: return rollback()

        val imageWrite = bridge.runCommand(
            cmd = buildMmsPartWriteCommand(partId),
            actionLabel = "Wrote MMS image bytes for partId=$partId",
            stdinBytes = imageBytes,
        )
        if (!imageWrite.success) return rollback()

        val moveToInbox = bridge.runCommand(
            cmd = buildMmsMoveToInboxCommand(mmsId = mmsId, timestampSec = restoreTimestampSec),
            actionLabel = "Moved MMS id=$mmsId to inbox",
        )
        if (!moveToInbox.success || !bridge.isMmsInInbox(mmsId)) return rollback()

        return true
    }

    private class AndroidSmsRestoreBridge(
        private val context: Context?,
    ) : SmsRestoreBridge {
        override fun hasPermission(): Boolean = ShizukuHelper.hasPermission()

        override fun ensureWriteSmsAppOp(): Boolean = ShizukuHelper.ensureWriteSmsAppOp()

        override fun runCommand(
            cmd: Array<String>,
            actionLabel: String,
        ): ShizukuCommandResult = runShizukuCommand(cmd, actionLabel)

        override fun defaultSmsSubId(): Int? = resolveDefaultSmsSubId()

        override fun isSmsInInbox(
            smsId: Long?,
            sender: String,
            body: String,
            minTimestampMs: Long,
        ): Boolean {
            if (context != null &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.READ_SMS) ==
                PackageManager.PERMISSION_GRANTED
            ) {
                try {
                    if (smsId != null && smsId > 0L) {
                        context.contentResolver.query(
                            Telephony.Sms.Inbox.CONTENT_URI,
                            arrayOf(Telephony.Sms._ID),
                            "${Telephony.Sms._ID} = ?",
                            arrayOf(smsId.toString()),
                            null,
                        )?.use { cursor ->
                            if (cursor.moveToFirst()) return true
                        }
                    }
                    val targetKey = com.smashsms.data.AllowedSender.normalize(sender)
                    context.contentResolver.query(
                        Telephony.Sms.Inbox.CONTENT_URI,
                        arrayOf(Telephony.Sms.ADDRESS, Telephony.Sms.BODY),
                        "${Telephony.Sms.DATE} >= ?",
                        arrayOf(minTimestampMs.toString()),
                        "${Telephony.Sms.DATE} DESC",
                    )?.use { cursor ->
                        val addrIdx = cursor.getColumnIndex(Telephony.Sms.ADDRESS)
                        val bodyIdx = cursor.getColumnIndex(Telephony.Sms.BODY)
                        while (cursor.moveToNext()) {
                            val addr = if (addrIdx >= 0) cursor.getString(addrIdx).orEmpty() else ""
                            val msgBody = if (bodyIdx >= 0) cursor.getString(bodyIdx).orEmpty() else ""
                            val senderMatches = if (targetKey.isNotEmpty()) {
                                com.smashsms.data.AllowedSender.normalize(addr) == targetKey
                            } else {
                                addr.trim().equals(sender.trim(), ignoreCase = true)
                            }
                            if (senderMatches && msgBody.trim() == body.trim()) {
                                return true
                            }
                        }
                    }
                    return false
                } catch (e: Exception) {
                    Log.w(TAG, "Direct ContentResolver check failed for restored SMS", e)
                }
            }

            if (smsId != null && smsId > 0L) {
                val query = runShizukuCommand(
                    cmd = arrayOf(
                        "content",
                        "query",
                        "--uri",
                        "content://sms/inbox",
                        "--projection",
                        "_id",
                        "--where",
                        "_id=$smsId",
                    ),
                    actionLabel = "Verified restored SMS id=$smsId",
                )
                return query.success && parseIdFromContentQueryOutput(query.stdout) == smsId
            }
            return true
        }
    }

    private class AndroidMmsRestoreBridge(
        private val context: Context,
    ) : MmsRestoreBridge {
        override fun hasPermission(): Boolean = ShizukuHelper.hasPermission()

        override fun ensureWriteSmsAppOp(): Boolean = ShizukuHelper.ensureWriteSmsAppOp()

        override fun runCommand(
            cmd: Array<String>,
            actionLabel: String,
            stdinBytes: ByteArray?,
        ): ShizukuCommandResult = runShizukuCommand(cmd, actionLabel, stdinBytes)

        override fun defaultSmsSubId(): Int? = resolveDefaultSmsSubId()

        override fun findMmsIdByMessageId(messageId: String): Long? {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_SMS) ==
                PackageManager.PERMISSION_GRANTED
            ) {
                try {
                    context.contentResolver.query(
                        Telephony.Mms.CONTENT_URI,
                        arrayOf(Telephony.Mms._ID),
                        "${Telephony.Mms.MESSAGE_ID} = ?",
                        arrayOf(messageId),
                        "${Telephony.Mms._ID} DESC",
                    )?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            return cursor.getLong(0)
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Direct ContentResolver lookup failed for MMS m_id", e)
                }
            }
            val result = runShizukuCommand(
                cmd = buildMmsIdQueryCommand(messageId),
                actionLabel = "Queried MMS id for $messageId",
            )
            return if (result.success) parseIdFromContentQueryOutput(result.stdout) else null
        }

        override fun findPartIdByContentId(mmsId: Long, contentId: String): Long? {
            val partUri = Uri.withAppendedPath(Telephony.Mms.CONTENT_URI, "part")
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_SMS) ==
                PackageManager.PERMISSION_GRANTED
            ) {
                try {
                    context.contentResolver.query(
                        partUri,
                        arrayOf(Telephony.Mms.Part._ID),
                        "${Telephony.Mms.Part.MSG_ID} = ? AND ${Telephony.Mms.Part.CONTENT_ID} = ?",
                        arrayOf(mmsId.toString(), "<$contentId>"),
                        "${Telephony.Mms.Part._ID} DESC",
                    )?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            return cursor.getLong(0)
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Direct ContentResolver lookup failed for MMS partId", e)
                }
            }
            val result = runShizukuCommand(
                cmd = buildMmsPartIdQueryCommand(mmsId, contentId),
                actionLabel = "Queried MMS partId for mmsId=$mmsId",
            )
            return if (result.success) parseIdFromContentQueryOutput(result.stdout) else null
        }

        override fun isMmsInInbox(mmsId: Long): Boolean {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_SMS) ==
                PackageManager.PERMISSION_GRANTED
            ) {
                try {
                    context.contentResolver.query(
                        Telephony.Mms.Inbox.CONTENT_URI,
                        arrayOf(Telephony.Mms._ID),
                        "${Telephony.Mms._ID} = ?",
                        arrayOf(mmsId.toString()),
                        null,
                    )?.use { cursor ->
                        return cursor.moveToFirst()
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Direct ContentResolver check failed for restored MMS id=$mmsId", e)
                }
            }
            val query = runShizukuCommand(
                cmd = arrayOf(
                    "content",
                    "query",
                    "--uri",
                    "content://mms/inbox",
                    "--projection",
                    "_id",
                    "--where",
                    "_id=$mmsId",
                ),
                actionLabel = "Verified restored MMS id=$mmsId",
            )
            return query.success && parseIdFromContentQueryOutput(query.stdout) == mmsId
        }
    }

    private fun runShizukuCommand(
        cmd: Array<String>,
        actionLabel: String,
        stdinBytes: ByteArray? = null,
    ): ShizukuCommandResult {
        val method = newProcessMethod ?: return ShizukuCommandResult(success = false)
        var process: ShizukuRemoteProcess? = null
        return try {
            process = method.invoke(null, cmd, null, null) as ShizukuRemoteProcess
            if (stdinBytes != null) {
                process.outputStream.use { out ->
                    out.write(stdinBytes)
                    out.flush()
                }
            }
            val stdout = process.inputStream.bufferedReader().use { it.readText() }
            val stderr = process.errorStream.bufferedReader().use { it.readText() }
            val exitCode = process.waitFor()
            val success = isCommandOutputSuccessful(
                cmd = cmd,
                exitCode = exitCode,
                stdout = stdout,
                stderr = stderr,
            )
            if (!success) {
                if (cmd.firstOrNull() == "content") {
                    writeSmsAppOpGranted = false
                }
                Log.w(TAG, "$actionLabel failed (exit=$exitCode): stdout=$stdout stderr=$stderr")
            } else {
                Log.i(TAG, "$actionLabel: $stdout")
            }
            ShizukuCommandResult(
                success = success,
                stdout = stdout,
                stderr = stderr,
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed executing Shizuku command ($actionLabel)", e)
            ShizukuCommandResult(success = false)
        } finally {
            try {
                process?.destroy()
            } catch (_: Exception) {
            }
        }
    }
}
