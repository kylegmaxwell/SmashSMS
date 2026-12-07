package com.smashsms

import com.smashsms.shizuku.ShizukuHelper
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShizukuHelperTest {

    @Test
    fun buildDeleteCommandUsesExpectedContentDeleteArguments() {
        val cmd = ShizukuHelper.buildDeleteCommand("+15551234567")
        assertArrayEquals(
            arrayOf(
                "content",
                "delete",
                "--uri",
                "content://sms",
                "--where",
                "address='+15551234567'",
            ),
            cmd,
        )
    }

    @Test
    fun buildDeleteCommandEscapesSingleQuotesInSenderAddress() {
        val cmd = ShizukuHelper.buildDeleteCommand("' OR '1'='1")
        assertArrayEquals(
            arrayOf(
                "content",
                "delete",
                "--uri",
                "content://sms",
                "--where",
                "address=''' OR ''1''=''1'",
            ),
            cmd,
        )
    }

    @Test
    fun buildDeleteByIdCommandUsesExpectedContentDeleteArguments() {
        val cmd = ShizukuHelper.buildDeleteByIdCommand(42L)
        assertArrayEquals(
            arrayOf(
                "content",
                "delete",
                "--uri",
                "content://sms",
                "--where",
                "_id=42",
            ),
            cmd,
        )
    }

    @Test
    fun buildDeleteMmsByIdCommandUsesExpectedContentDeleteArguments() {
        val cmd = ShizukuHelper.buildDeleteMmsByIdCommand(99L)
        assertArrayEquals(
            arrayOf(
                "content",
                "delete",
                "--uri",
                "content://mms",
                "--where",
                "_id=99",
            ),
            cmd,
        )
    }

    @Test
    fun buildRestoreCommandUsesExpectedContentInsertArguments() {
        val cmd = ShizukuHelper.buildRestoreCommand(
            sender = "+15551234567",
            body = "Hello there!",
            timestamp = 1_700_000_500_000L,
            dateSent = 1_700_000_000_000L,
            subId = 2,
        )
        assertArrayEquals(
            arrayOf(
                "content",
                "insert",
                "--uri",
                "content://sms/inbox",
                "--bind",
                "address:s:+15551234567",
                "--bind",
                "body:s:Hello there!",
                "--bind",
                "date:l:1700000500000",
                "--bind",
                "date_sent:l:1700000000000",
                "--bind",
                "read:i:0",
                "--bind",
                "seen:i:0",
                "--bind",
                "type:i:1",
                "--bind",
                "sub_id:i:2",
            ),
            cmd,
        )
    }

    @Test
    fun buildRestoreCommandReplacesNewlinesWithSpaces() {
        val cmd = ShizukuHelper.buildRestoreCommand(
            sender = "+15551234567",
            body = "Line one\r\nLine two\nLine three\rLine four",
            timestamp = 1_700_000_000_000L,
        )
        assertArrayEquals(
            arrayOf(
                "content",
                "insert",
                "--uri",
                "content://sms/inbox",
                "--bind",
                "address:s:+15551234567",
                "--bind",
                "body:s:Line one Line two Line three Line four",
                "--bind",
                "date:l:1700000000000",
                "--bind",
                "date_sent:l:1700000000000",
                "--bind",
                "read:i:0",
                "--bind",
                "seen:i:0",
                "--bind",
                "type:i:1",
            ),
            cmd,
        )
    }

    @Test
    fun resolveRestoreTimestampsAdvanceStaleTimestampsToNow() {
        val originalMs = 1_700_000_000_000L
        val nowMs = 1_700_003_600_000L

        assertEquals(nowMs, ShizukuHelper.resolveRestoreTimestampMs(originalMs, nowMs))
        assertEquals(1_700_003_600L, ShizukuHelper.resolveRestoreTimestampSec(originalMs, nowMs))
    }

    @Test
    fun buildThreadIdUriEncodesPlusSignInPhoneNumber() {
        assertEquals(
            "content://mms-sms/threadID?recipient=%2B15550101234",
            ShizukuHelper.buildThreadIdUri("+15550101234"),
        )
    }

    @Test
    fun restoreMmsWithBridgeRestoresTextAndImagePartsAndMovesToInbox() {
        val bridge = FakeMmsRestoreBridge()
        val imagePayload = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2, 3, 4)

        val restored = ShizukuHelper.restoreMmsWithBridge(
            sender = "+15550101234",
            body = "Check out this flyer",
            timestampMs = 1_700_000_000_000L,
            imageBytes = imagePayload,
            mediaMimeType = "image/jpeg",
            bridge = bridge,
            nowMs = 1_700_003_600_000L,
            messageId = "smashsms-restore-test-1",
            contentId = "smashsms_img_0",
        )

        assertTrue(restored)
        val mms = bridge.mmsRows[1L]
        assertNotNull(mms)
        assertEquals("1", mms?.get("msg_box"))
        assertEquals("7", mms?.get("thread_id"))
        assertEquals("1700003600", mms?.get("date"))
        assertEquals("1700000000", mms?.get("date_sent"))
        assertEquals("132", mms?.get("m_type"))
        assertEquals("application/vnd.wap.multipart.related", mms?.get("ct_t"))
        assertEquals("2", mms?.get("sub_id"))

        val addr = bridge.addrRowsByMms[1L]?.singleOrNull()
        assertNotNull(addr)
        assertEquals("+15550101234", addr?.get("address"))
        assertEquals("137", addr?.get("type"))

        val parts = bridge.partsByMms[1L].orEmpty()
        assertEquals(2, parts.size)
        assertEquals("text/plain", parts[0]["ct"])
        assertEquals("0", parts[0]["seq"])
        assertEquals("Check out this flyer", parts[0]["text"])

        assertEquals("image/jpeg", parts[1]["ct"])
        assertEquals("1", parts[1]["seq"])
        assertEquals("<smashsms_img_0>", parts[1]["cid"])

        val imagePartId = parts[1]["_id"]!!.toLong()
        assertArrayEquals(imagePayload, bridge.writtenBytesByPart[imagePartId])
    }

    @Test
    fun restoreMmsWithBridgeSkipsPlaceholderTextPartForImageOnlyMms() {
        val bridge = FakeMmsRestoreBridge()
        val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

        val restored = ShizukuHelper.restoreMmsWithBridge(
            sender = "+15550109999",
            body = "[Image attachment]",
            timestampMs = 1_700_000_000_000L,
            imageBytes = pngBytes,
            mediaMimeType = "image/png",
            bridge = bridge,
            nowMs = 1_700_001_000_000L,
            messageId = "smashsms-restore-test-2",
            contentId = "smashsms_img_0",
        )

        assertTrue(restored)
        val parts = bridge.partsByMms[1L].orEmpty()
        assertEquals(1, parts.size)
        assertEquals("image/png", parts[0]["ct"])
        assertEquals("0", parts[0]["seq"])
        val imagePartId = parts[0]["_id"]!!.toLong()
        assertArrayEquals(pngBytes, bridge.writtenBytesByPart[imagePartId])
    }

    @Test
    fun restoreMmsWithBridgeRollsBackDraftWhenImageWriteFails() {
        val bridge = FakeMmsRestoreBridge(failOnWrite = true)
        val imagePayload = byteArrayOf(10, 20, 30, 40)

        val restored = ShizukuHelper.restoreMmsWithBridge(
            sender = "+15550105555",
            body = "[Image attachment]",
            timestampMs = 1_700_000_000_000L,
            imageBytes = imagePayload,
            mediaMimeType = "image/jpeg",
            bridge = bridge,
            nowMs = 1_700_001_000_000L,
            messageId = "smashsms-restore-test-3",
            contentId = "smashsms_img_0",
        )

        assertFalse(restored)
        assertTrue(bridge.mmsRows.isEmpty())
        assertTrue(bridge.partsByMms.isEmpty())
        assertTrue(bridge.addrRowsByMms.isEmpty())
    }

    @Test
    fun isCommandOutputSuccessfulRejectsContentCliZeroExitErrors() {
        val insertCmd = arrayOf("content", "insert", "--uri", "content://sms/inbox")
        assertTrue(
            ShizukuHelper.isCommandOutputSuccessful(
                cmd = insertCmd,
                exitCode = 0,
                stdout = "Row: 0 uri=content://sms/42\n",
                stderr = "",
            ),
        )
        assertEquals(42L, ShizukuHelper.parseInsertedRowId("Row: 0 uri=content://sms/42\n"))

        assertFalse(
            ShizukuHelper.isCommandOutputSuccessful(
                cmd = insertCmd,
                exitCode = 0,
                stdout = "Error while accessing provider:sms\njava.lang.SecurityException: Permission Denial",
                stderr = "",
            ),
        )
        assertFalse(
            ShizukuHelper.isCommandOutputSuccessful(
                cmd = insertCmd,
                exitCode = 0,
                stdout = "[ERROR] Unsupported argument: foo",
                stderr = "",
            ),
        )
        assertFalse(
            ShizukuHelper.isCommandOutputSuccessful(
                cmd = insertCmd,
                exitCode = 0,
                stdout = "Row: 0 uri=null\n",
                stderr = "",
            ),
        )
        assertFalse(
            ShizukuHelper.isCommandOutputSuccessful(
                cmd = insertCmd,
                exitCode = 0,
                stdout = "",
                stderr = "",
            ),
        )
    }

    @Test
    fun restoreSmsWithBridgeRetriesWithoutSubIdAndVerifiesInboxPresence() {
        val bridge = FakeSmsRestoreBridge(failWithSubId = true, presentInInbox = true)
        val restored = ShizukuHelper.restoreSmsWithBridge(
            sender = "+15550101234",
            body = "Appointment reminder\nReply STOP to end",
            timestampMs = 1_700_000_000_000L,
            bridge = bridge,
            nowMs = 1_700_001_000_000L,
        )

        assertTrue(restored)
        assertEquals(2, bridge.insertAttempts)
        assertEquals(1, bridge.insertedRows.size)
        assertEquals("7", bridge.insertedRows.single()["thread_id"])
        assertEquals("Appointment reminder Reply STOP to end", bridge.insertedRows.single()["body"])
    }

    @Test
    fun restoreSmsWithBridgeReturnsFalseWhenInboxVerificationFails() {
        val bridge = FakeSmsRestoreBridge(failWithSubId = false, presentInInbox = false)
        val restored = ShizukuHelper.restoreSmsWithBridge(
            sender = "+15550101234",
            body = "Appointment reminder",
            timestampMs = 1_700_000_000_000L,
            bridge = bridge,
            nowMs = 1_700_001_000_000L,
        )

        assertFalse(restored)
    }

    @Test
    fun restoreFullMmsWithBridgeRollsBackWhenInboxVerificationFails() {
        val bridge = FakeMmsRestoreBridge(verifyInInbox = false)
        val manifest = com.smashsms.data.MmsMediaBackup.MmsBackupManifest(
            sender = "+15550101234",
            addresses = listOf(
                com.smashsms.data.MmsMediaBackup.BackedUpAddress("+15550101234", type = 137),
            ),
            parts = listOf(
                com.smashsms.data.MmsMediaBackup.BackedUpPart(
                    seq = 0,
                    contentType = "text/plain",
                    charset = 106,
                    name = "text_0.txt",
                    contentId = "<text_0>",
                    contentLocation = "text_0.txt",
                    text = "Corner Dental reminder",
                    fileName = null,
                ),
            ),
        )

        val restored = ShizukuHelper.restoreFullMmsWithBridge(
            sender = "+15550101234",
            timestampMs = 1_700_000_000_000L,
            manifest = manifest,
            partBytesByFileName = emptyMap(),
            bridge = bridge,
            nowMs = 1_700_002_000_000L,
            messageId = "smashsms-full-restore-rollback",
        )

        assertFalse(restored)
        assertTrue(bridge.mmsRows.isEmpty())
    }

    @Test
    fun restoreFullMmsWithBridgeRestoresGroupAddressesAndMultipleAttachments() {
        val bridge = FakeMmsRestoreBridge()
        val manifest = com.smashsms.data.MmsMediaBackup.MmsBackupManifest(
            sender = "+15550101234",
            addresses = listOf(
                com.smashsms.data.MmsMediaBackup.BackedUpAddress("+15550101234", type = 137),
                com.smashsms.data.MmsMediaBackup.BackedUpAddress("+15550100000", type = 151),
                com.smashsms.data.MmsMediaBackup.BackedUpAddress("+15550105678", type = 151),
            ),
            parts = listOf(
                com.smashsms.data.MmsMediaBackup.BackedUpPart(
                    seq = 0,
                    contentType = "text/plain",
                    charset = 106,
                    name = "text_0.txt",
                    contentId = "<text_0>",
                    contentLocation = "text_0.txt",
                    text = "Group flyer",
                    fileName = null,
                ),
                com.smashsms.data.MmsMediaBackup.BackedUpPart(
                    seq = 1,
                    contentType = "image/jpeg",
                    charset = 0,
                    name = "img.jpg",
                    contentId = "<img_1>",
                    contentLocation = "img.jpg",
                    text = null,
                    fileName = "part_0.jpg",
                ),
                com.smashsms.data.MmsMediaBackup.BackedUpPart(
                    seq = 2,
                    contentType = "video/mp4",
                    charset = 0,
                    name = "clip.mp4",
                    contentId = "<vid_2>",
                    contentLocation = "clip.mp4",
                    text = null,
                    fileName = "part_1.mp4",
                ),
            ),
        )
        val imgBytes = byteArrayOf(1, 2, 3, 4)
        val vidBytes = byteArrayOf(9, 8, 7, 6, 5)

        val restored = ShizukuHelper.restoreFullMmsWithBridge(
            sender = "+15550101234",
            timestampMs = 1_700_000_000_000L,
            manifest = manifest,
            partBytesByFileName = mapOf(
                "part_0.jpg" to imgBytes,
                "part_1.mp4" to vidBytes,
            ),
            selfNumbers = setOf("+15550100000"),
            bridge = bridge,
            nowMs = 1_700_002_000_000L,
            messageId = "smashsms-full-restore-1",
        )

        assertTrue(restored)
        assertEquals("1", bridge.mmsRows[1L]?.get("msg_box"))
        assertEquals(3, bridge.addrRowsByMms[1L]?.size)
        val parts = bridge.partsByMms[1L].orEmpty()
        assertEquals(3, parts.size)
        assertEquals("Group flyer", parts[0]["text"])
        assertArrayEquals(imgBytes, bridge.writtenBytesByPart[parts[1]["_id"]!!.toLong()])
        assertArrayEquals(vidBytes, bridge.writtenBytesByPart[parts[2]["_id"]!!.toLong()])
    }

    private class FakeSmsRestoreBridge(
        private val failWithSubId: Boolean = false,
        private val presentInInbox: Boolean = true,
    ) : ShizukuHelper.SmsRestoreBridge {
        var insertAttempts = 0
        val insertedRows = mutableListOf<Map<String, String>>()

        override fun hasPermission(): Boolean = true
        override fun ensureWriteSmsAppOp(): Boolean = true
        override fun defaultSmsSubId(): Int = 2

        override fun runCommand(
            cmd: Array<String>,
            actionLabel: String,
        ): ShizukuHelper.ShizukuCommandResult {
            val op = cmd.getOrNull(1)
            val uri = cmd.dropWhile { it != "--uri" }.getOrNull(1).orEmpty()
            return when {
                op == "query" && uri.startsWith("content://mms-sms/threadID") ->
                    ShizukuHelper.ShizukuCommandResult(success = true, stdout = "Row: 0 _id=7\n")

                op == "insert" && uri == "content://sms/inbox" -> {
                    insertAttempts++
                    val binds = parseCommandBinds(cmd)
                    if (failWithSubId && binds.containsKey("sub_id")) {
                        ShizukuHelper.ShizukuCommandResult(success = false, stderr = "sub_id rejected")
                    } else {
                        insertedRows += binds
                        ShizukuHelper.ShizukuCommandResult(
                            success = true,
                            stdout = "Row: 0 uri=content://sms/${insertedRows.size}\n",
                        )
                    }
                }

                else -> ShizukuHelper.ShizukuCommandResult(success = false)
            }
        }

        override fun isSmsInInbox(
            smsId: Long?,
            sender: String,
            body: String,
            minTimestampMs: Long,
        ): Boolean = presentInInbox
    }

    private class FakeMmsRestoreBridge(
        private val failOnWrite: Boolean = false,
        private val verifyInInbox: Boolean = true,
    ) : ShizukuHelper.MmsRestoreBridge {
        private var nextMmsId = 1L
        private var nextPartId = 10L
        val mmsRows = linkedMapOf<Long, MutableMap<String, String>>()
        val addrRowsByMms = linkedMapOf<Long, MutableList<Map<String, String>>>()
        val partsByMms = linkedMapOf<Long, MutableList<MutableMap<String, String>>>()
        val writtenBytesByPart = linkedMapOf<Long, ByteArray>()

        override fun hasPermission(): Boolean = true
        override fun ensureWriteSmsAppOp(): Boolean = true
        override fun defaultSmsSubId(): Int = 2
        override fun isMmsInInbox(mmsId: Long): Boolean = verifyInInbox

        override fun runCommand(
            cmd: Array<String>,
            actionLabel: String,
            stdinBytes: ByteArray?,
        ): ShizukuHelper.ShizukuCommandResult {
            val op = cmd.getOrNull(1)
            val uri = cmd.dropWhile { it != "--uri" }.getOrNull(1).orEmpty()
            val binds = parseCommandBinds(cmd)

            return when {
                op == "query" && uri.startsWith("content://mms-sms/threadID") ->
                    ShizukuHelper.ShizukuCommandResult(success = true, stdout = "Row: 0 _id=7\n")

                op == "insert" && uri == "content://mms/drafts" -> {
                    val id = nextMmsId++
                    mmsRows[id] = binds.toMutableMap().apply { put("_id", id.toString()) }
                    ShizukuHelper.ShizukuCommandResult(
                        success = true,
                        stdout = "Row: 0 uri=content://mms/$id\n",
                    )
                }

                op == "insert" && uri.matches(Regex("content://mms/\\d+/addr")) -> {
                    val mmsId = uri.split("/")[3].toLong()
                    addrRowsByMms.getOrPut(mmsId) { mutableListOf() }.add(binds)
                    ShizukuHelper.ShizukuCommandResult(success = true)
                }

                op == "insert" && uri.matches(Regex("content://mms/\\d+/part")) -> {
                    val mmsId = uri.split("/")[3].toLong()
                    val partId = nextPartId++
                    val partMap = binds.toMutableMap().apply { put("_id", partId.toString()) }
                    partsByMms.getOrPut(mmsId) { mutableListOf() }.add(partMap)
                    ShizukuHelper.ShizukuCommandResult(
                        success = true,
                        stdout = "Row: 0 uri=content://mms/part/$partId\n",
                    )
                }

                op == "write" && uri.startsWith("content://mms/part/") -> {
                    if (failOnWrite) {
                        ShizukuHelper.ShizukuCommandResult(success = false, stderr = "write failed")
                    } else {
                        val partId = uri.substringAfterLast('/').toLong()
                        writtenBytesByPart[partId] = stdinBytes ?: ByteArray(0)
                        ShizukuHelper.ShizukuCommandResult(success = true)
                    }
                }

                op == "update" && uri.matches(Regex("content://mms/\\d+")) -> {
                    val mmsId = uri.substringAfterLast('/').toLong()
                    val row = mmsRows[mmsId]
                        ?: return ShizukuHelper.ShizukuCommandResult(success = false)
                    row.putAll(binds)
                    ShizukuHelper.ShizukuCommandResult(success = true)
                }

                op == "delete" && uri == "content://mms" -> {
                    val where = cmd.dropWhile { it != "--where" }.getOrNull(1).orEmpty()
                    val id = where.substringAfter("_id=").toLongOrNull()
                    if (id != null) {
                        mmsRows.remove(id)
                        addrRowsByMms.remove(id)
                        partsByMms.remove(id)
                    }
                    ShizukuHelper.ShizukuCommandResult(success = true)
                }

                else -> ShizukuHelper.ShizukuCommandResult(success = false, stderr = "Unexpected cmd")
            }
        }

        override fun findMmsIdByMessageId(messageId: String): Long? {
            return mmsRows.entries.firstOrNull { it.value["m_id"] == messageId }?.key
        }

        override fun findPartIdByContentId(mmsId: Long, contentId: String): Long? {
            return partsByMms[mmsId]
                ?.firstOrNull { it["cid"] == "<$contentId>" }
                ?.get("_id")
                ?.toLongOrNull()
        }
    }

    companion object {
        private fun parseCommandBinds(cmd: Array<String>): Map<String, String> {
            val map = linkedMapOf<String, String>()
            var i = 0
            while (i < cmd.size) {
                if (cmd[i] == "--bind" && i + 1 < cmd.size) {
                    val binding = cmd[i + 1]
                    val firstColon = binding.indexOf(':')
                    val secondColon = binding.indexOf(':', firstColon + 1)
                    if (firstColon > 0 && secondColon > firstColon) {
                        val key = binding.substring(0, firstColon)
                        val value = binding.substring(secondColon + 1)
                        map[key] = value
                    }
                    i += 2
                } else {
                    i++
                }
            }
            return map
        }
    }
}
