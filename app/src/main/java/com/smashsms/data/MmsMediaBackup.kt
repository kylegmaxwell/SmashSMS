package com.smashsms.data

import android.content.Context
import android.net.Uri
import android.provider.Telephony
import android.util.Log
import java.io.File
import java.io.InputStream
import java.util.Base64

object MmsMediaBackup {
    private const val TAG = "MmsMediaBackup"
    private const val MEDIA_DIR_NAME = "quarantined_media"
    private const val MANIFEST_FILE_NAME = "manifest.txt"
    private const val MMS_ADDR_TYPE_FROM = 137
    private const val MMS_ADDR_TYPE_TO = 151
    private const val MMS_ADDR_TYPE_CC = 130
    private const val MMS_CHARSET_UTF8 = 106
    private const val MMS_INSERT_ADDRESS_TOKEN = "insert-address-token"
    private const val MAX_PART_BYTES = 50 * 1024 * 1024

    data class BackedUpMedia(
        val path: String,
        val mimeType: String,
    )

    data class BackedUpMms(
        val backupDirPath: String,
        val primaryImagePath: String?,
        val primaryImageMimeType: String?,
    )

    data class BackedUpAddress(
        val address: String,
        val type: Int,
        val charset: Int = MMS_CHARSET_UTF8,
    )

    data class BackedUpPart(
        val seq: Int,
        val contentType: String,
        val charset: Int,
        val name: String,
        val contentId: String,
        val contentLocation: String,
        val text: String?,
        val fileName: String?,
    )

    data class MmsBackupManifest(
        val sender: String,
        val addresses: List<BackedUpAddress>,
        val parts: List<BackedUpPart>,
    ) {
        fun serialize(): String {
            val sb = StringBuilder()
            sb.appendLine("V1")
            sb.appendLine("SENDER|${encodeB64(sender)}")
            for (addr in addresses) {
                sb.appendLine("ADDR|${addr.type}|${addr.charset}|${encodeB64(addr.address)}")
            }
            for (part in parts) {
                sb.appendLine(
                    listOf(
                        "PART",
                        part.seq.toString(),
                        part.charset.toString(),
                        encodeB64(part.contentType),
                        encodeB64(part.name),
                        encodeB64(part.contentId),
                        encodeB64(part.contentLocation),
                        part.fileName?.let(::encodeB64).orEmpty(),
                        part.text?.let(::encodeB64).orEmpty(),
                    ).joinToString("|"),
                )
            }
            return sb.toString()
        }

        companion object {
            fun parse(raw: String): MmsBackupManifest? {
                val lines = raw.lineSequence().map { it.trimEnd('\r') }.filter { it.isNotEmpty() }.toList()
                if (lines.firstOrNull() != "V1") return null
                var sender = ""
                val addresses = mutableListOf<BackedUpAddress>()
                val parts = mutableListOf<BackedUpPart>()
                for (line in lines.drop(1)) {
                    val cols = line.split('|')
                    when (cols.firstOrNull()) {
                        "SENDER" -> {
                            sender = cols.getOrNull(1)?.let(::decodeB64) ?: ""
                        }
                        "ADDR" -> {
                            val type = cols.getOrNull(1)?.toIntOrNull() ?: continue
                            val charset = cols.getOrNull(2)?.toIntOrNull() ?: MMS_CHARSET_UTF8
                            val address = cols.getOrNull(3)?.let(::decodeB64) ?: continue
                            if (address.isNotBlank()) {
                                addresses += BackedUpAddress(address = address, type = type, charset = charset)
                            }
                        }
                        "PART" -> {
                            if (cols.size < 9) continue
                            val seq = cols[1].toIntOrNull() ?: 0
                            val charset = cols[2].toIntOrNull() ?: 0
                            val contentType = decodeB64(cols[3])
                            val name = decodeB64(cols[4])
                            val contentId = decodeB64(cols[5])
                            val contentLocation = decodeB64(cols[6])
                            val fileName = cols[7].takeIf { it.isNotEmpty() }?.let(::decodeB64)
                            val text = cols[8].takeIf { it.isNotEmpty() }?.let(::decodeB64)
                            parts += BackedUpPart(
                                seq = seq,
                                contentType = contentType,
                                charset = charset,
                                name = name,
                                contentId = contentId,
                                contentLocation = contentLocation,
                                text = text,
                                fileName = fileName,
                            )
                        }
                    }
                }
                if (sender.isBlank() && addresses.isEmpty() && parts.isEmpty()) return null
                return MmsBackupManifest(
                    sender = sender,
                    addresses = addresses,
                    parts = parts,
                )
            }

            private fun encodeB64(value: String): String =
                Base64.getEncoder().encodeToString(value.toByteArray(Charsets.UTF_8))

            private fun decodeB64(value: String): String =
                String(Base64.getDecoder().decode(value), Charsets.UTF_8)
        }
    }

    internal fun extensionForMimeType(mimeType: String): String {
        val clean = mimeType.trim().lowercase().substringBefore(';')
        return when (clean) {
            "image/jpeg", "image/jpg" -> "jpg"
            "image/png" -> "png"
            "image/gif" -> "gif"
            "image/webp" -> "webp"
            "image/heic" -> "heic"
            "image/heif" -> "heif"
            "image/bmp" -> "bmp"
            "video/mp4" -> "mp4"
            "video/3gpp" -> "3gp"
            "video/quicktime" -> "mov"
            "audio/mpeg", "audio/mp3" -> "mp3"
            "audio/mp4", "audio/aac" -> "m4a"
            "audio/amr" -> "amr"
            "audio/ogg" -> "ogg"
            "text/x-vcard", "text/vcard" -> "vcf"
            "text/plain" -> "txt"
            "application/smil" -> "smil"
            else -> "bin"
        }
    }

    internal fun resolveThreadRecipients(
        sender: String,
        addresses: List<BackedUpAddress>,
        selfNumbers: Set<String> = emptySet(),
    ): List<String> {
        val normalizedSelf = selfNumbers.map { AllowedSender.normalize(it) }.filter { it.isNotEmpty() }.toSet()
        val fromAddress = addresses.firstOrNull { it.type == MMS_ADDR_TYPE_FROM }?.address?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: sender.trim()
        val toCcAddresses = addresses
            .filter { it.type == MMS_ADDR_TYPE_TO || it.type == MMS_ADDR_TYPE_CC }
            .map { it.address.trim() }
            .filter { it.isNotEmpty() && !it.equals(MMS_INSERT_ADDRESS_TOKEN, ignoreCase = true) }

        if (toCcAddresses.size <= 1) {
            return listOfNotNull(fromAddress.takeIf { it.isNotEmpty() })
        }

        val seenKeys = linkedSetOf<String>()
        val result = mutableListOf<String>()
        fun addCandidate(addr: String) {
            val trimmed = addr.trim()
            if (trimmed.isEmpty()) return
            val key = AllowedSender.normalize(trimmed).ifEmpty { trimmed.lowercase() }
            if (key in normalizedSelf) return
            if (seenKeys.add(key)) {
                result += trimmed
            }
        }
        addCandidate(fromAddress)
        toCcAddresses.forEach(::addCandidate)
        return if (result.isNotEmpty()) result else listOfNotNull(fromAddress.takeIf { it.isNotEmpty() })
    }

    internal fun mediaDir(context: Context): File =
        File(context.applicationContext.filesDir, MEDIA_DIR_NAME)

    fun backupFullMms(
        context: Context,
        mmsId: Long,
        sender: String,
    ): BackedUpMms? {
        val baseDir = mediaDir(context)
        if (!baseDir.exists() && !baseDir.mkdirs()) {
            return null
        }
        val backupDir = File(baseDir, "mms_${mmsId}_${System.currentTimeMillis()}")
        if (!backupDir.mkdirs()) {
            return null
        }

        return try {
            val addresses = queryMmsAddresses(context, mmsId, sender)
            val partQueryUri = Uri.withAppendedPath(Telephony.Mms.CONTENT_URI, "part")
            val backedUpParts = mutableListOf<BackedUpPart>()
            var primaryImagePath: String? = null
            var primaryImageMimeType: String? = null
            var fileIndex = 0

            context.contentResolver.query(
                partQueryUri,
                arrayOf(
                    Telephony.Mms.Part._ID,
                    Telephony.Mms.Part.SEQ,
                    Telephony.Mms.Part.CONTENT_TYPE,
                    Telephony.Mms.Part.CHARSET,
                    Telephony.Mms.Part.NAME,
                    Telephony.Mms.Part.CONTENT_ID,
                    Telephony.Mms.Part.CONTENT_LOCATION,
                    Telephony.Mms.Part.TEXT,
                ),
                "${Telephony.Mms.Part.MSG_ID} = ?",
                arrayOf(mmsId.toString()),
                "${Telephony.Mms.Part.SEQ} ASC, ${Telephony.Mms.Part._ID} ASC",
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndex(Telephony.Mms.Part._ID)
                val seqIdx = cursor.getColumnIndex(Telephony.Mms.Part.SEQ)
                val ctIdx = cursor.getColumnIndex(Telephony.Mms.Part.CONTENT_TYPE)
                val charsetIdx = cursor.getColumnIndex(Telephony.Mms.Part.CHARSET)
                val nameIdx = cursor.getColumnIndex(Telephony.Mms.Part.NAME)
                val cidIdx = cursor.getColumnIndex(Telephony.Mms.Part.CONTENT_ID)
                val clIdx = cursor.getColumnIndex(Telephony.Mms.Part.CONTENT_LOCATION)
                val textIdx = cursor.getColumnIndex(Telephony.Mms.Part.TEXT)

                while (cursor.moveToNext()) {
                    val partId = if (idIdx >= 0) cursor.getLong(idIdx) else continue
                    val seq = if (seqIdx >= 0) cursor.getInt(seqIdx) else backedUpParts.size
                    val ct = if (ctIdx >= 0) cursor.getString(ctIdx)?.trim().orEmpty() else ""
                    if (ct.isEmpty()) continue
                    val charset = if (charsetIdx >= 0) cursor.getInt(charsetIdx) else 0
                    val name = if (nameIdx >= 0) cursor.getString(nameIdx)?.trim().orEmpty() else ""
                    val cid = if (cidIdx >= 0) cursor.getString(cidIdx)?.trim().orEmpty() else ""
                    val cl = if (clIdx >= 0) cursor.getString(clIdx)?.trim().orEmpty() else ""
                    val text = if (textIdx >= 0) cursor.getString(textIdx) else null

                    val isInlineTextPart = (ct.equals("text/plain", ignoreCase = true) ||
                        ct.equals("application/smil", ignoreCase = true)) && text != null

                    var savedFileName: String? = null
                    if (!isInlineTextPart) {
                        val partUri = Uri.withAppendedPath(partQueryUri, partId.toString())
                        val ext = extensionForMimeType(ct)
                        val candidateFile = File(backupDir, "part_${fileIndex}.$ext")
                        val copied = try {
                            context.contentResolver.openInputStream(partUri)?.use { stream ->
                                copyStreamToFile(stream, candidateFile)
                            } ?: false
                        } catch (e: Exception) {
                            Log.w(TAG, "Failed reading MMS partId=$partId", e)
                            candidateFile.delete()
                            false
                        }
                        if (copied) {
                            savedFileName = candidateFile.name
                            fileIndex++
                            if (primaryImagePath == null && ct.startsWith("image/", ignoreCase = true)) {
                                primaryImagePath = candidateFile.absolutePath
                                primaryImageMimeType = ct
                            }
                        } else {
                            candidateFile.delete()
                        }
                    }

                    if (savedFileName != null || text != null) {
                        backedUpParts += BackedUpPart(
                            seq = seq,
                            contentType = ct,
                            charset = charset,
                            name = name,
                            contentId = cid,
                            contentLocation = cl,
                            text = if (savedFileName == null) text else null,
                            fileName = savedFileName,
                        )
                    }
                }
            }

            if (backedUpParts.isEmpty()) {
                backupDir.deleteRecursively()
                return null
            }

            val manifest = MmsBackupManifest(
                sender = sender,
                addresses = addresses,
                parts = backedUpParts,
            )
            File(backupDir, MANIFEST_FILE_NAME).writeText(manifest.serialize(), Charsets.UTF_8)

            BackedUpMms(
                backupDirPath = backupDir.absolutePath,
                primaryImagePath = primaryImagePath,
                primaryImageMimeType = primaryImageMimeType,
            )
        } catch (e: Exception) {
            Log.w(TAG, "Failed backing up full MMS id=$mmsId", e)
            backupDir.deleteRecursively()
            null
        }
    }

    fun loadManifest(backupDirPath: String): Pair<File, MmsBackupManifest>? {
        return try {
            val dir = File(backupDirPath)
            val manifestFile = File(dir, MANIFEST_FILE_NAME)
            if (!dir.isDirectory || !manifestFile.isFile) return null
            val parsed = MmsBackupManifest.parse(manifestFile.readText(Charsets.UTF_8)) ?: return null
            dir to parsed
        } catch (e: Exception) {
            Log.w(TAG, "Failed loading MMS backup manifest from $backupDirPath", e)
            null
        }
    }

    private fun queryMmsAddresses(
        context: Context,
        mmsId: Long,
        fallbackSender: String,
    ): List<BackedUpAddress> {
        val results = mutableListOf<BackedUpAddress>()
        val addrUri = Uri.withAppendedPath(Telephony.Mms.CONTENT_URI, "$mmsId/addr")
        try {
            context.contentResolver.query(
                addrUri,
                arrayOf(
                    Telephony.Mms.Addr.ADDRESS,
                    Telephony.Mms.Addr.TYPE,
                    Telephony.Mms.Addr.CHARSET,
                ),
                null,
                null,
                null,
            )?.use { cursor ->
                val addrIdx = cursor.getColumnIndex(Telephony.Mms.Addr.ADDRESS)
                val typeIdx = cursor.getColumnIndex(Telephony.Mms.Addr.TYPE)
                val charsetIdx = cursor.getColumnIndex(Telephony.Mms.Addr.CHARSET)
                while (cursor.moveToNext()) {
                    val address = if (addrIdx >= 0) cursor.getString(addrIdx)?.trim().orEmpty() else ""
                    val type = if (typeIdx >= 0) cursor.getInt(typeIdx) else -1
                    val charset = if (charsetIdx >= 0) cursor.getInt(charsetIdx) else MMS_CHARSET_UTF8
                    if (address.isEmpty() ||
                        address.equals(MMS_INSERT_ADDRESS_TOKEN, ignoreCase = true) ||
                        type <= 0
                    ) {
                        continue
                    }
                    results += BackedUpAddress(address = address, type = type, charset = charset)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed querying MMS addresses for id=$mmsId", e)
        }
        if (results.none { it.type == MMS_ADDR_TYPE_FROM } && fallbackSender.isNotBlank()) {
            results.add(0, BackedUpAddress(address = fallbackSender, type = MMS_ADDR_TYPE_FROM))
        }
        return results
    }

    private fun copyStreamToFile(input: InputStream, outFile: File): Boolean {
        var totalBytes = 0L
        outFile.outputStream().use { output ->
            val buffer = ByteArray(8192)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                totalBytes += read
                if (totalBytes > MAX_PART_BYTES) {
                    throw IllegalStateException("MMS part exceeds $MAX_PART_BYTES bytes")
                }
                output.write(buffer, 0, read)
            }
            output.flush()
        }
        return totalBytes > 0L
    }

    fun deleteMediaFile(context: Context, mediaPath: String?) {
        deleteMessageMedia(context = context, mediaPath = mediaPath, mmsBackupPath = null)
    }

    fun deleteMessageMedia(
        context: Context,
        mediaPath: String?,
        mmsBackupPath: String?,
    ) {
        try {
            val baseDir = mediaDir(context).canonicalFile
            if (!mmsBackupPath.isNullOrBlank()) {
                val backupDir = File(mmsBackupPath).canonicalFile
                if (backupDir.parentFile == baseDir && backupDir.exists()) {
                    backupDir.deleteRecursively()
                }
            }
            if (!mediaPath.isNullOrBlank()) {
                val target = File(mediaPath).canonicalFile
                if ((target.parentFile == baseDir || target.parentFile?.parentFile == baseDir) &&
                    target.exists()
                ) {
                    target.delete()
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed deleting backed-up media", e)
        }
    }

    fun clearAllMedia(context: Context) {
        try {
            val dir = mediaDir(context)
            if (dir.exists()) {
                dir.listFiles()?.forEach { child ->
                    if (child.isDirectory) {
                        child.deleteRecursively()
                    } else {
                        child.delete()
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed clearing backed-up media files", e)
        }
    }
}
