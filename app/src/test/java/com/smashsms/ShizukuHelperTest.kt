package com.smashsms

import com.smashsms.data.MmsMediaBackup
import com.smashsms.shizuku.ShizukuHelper
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShizukuHelperTest {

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
    fun normalizeBodyForMatchTreatsLineBreakVariantsEqually() {
        assertEquals(
            "Appointment at 01:00 PM Reply STOP to opt out.",
            ShizukuHelper.normalizeBodyForMatch("Appointment at 01:00 PM\r\nReply STOP   to opt out."),
        )
    }

    @Test
    fun restoreSmsDirectPreservesColonsNewlinesAndRetriesWithoutSubId() {
        val bridge = FakeDirectTelephonyBridge(failWithSubId = true)
        val body = "Reminder:\nYour appointment is at 01:00 PM.\nVisit https://example.com/a:b"

        val restored = ShizukuHelper.restoreSmsDirect(
            sender = "+15550101234",
            body = body,
            timestampMs = 1_700_000_000_000L,
            bridge = bridge,
            nowMs = 1_700_001_000_000L,
        )

        assertTrue(restored)
        assertEquals(2, bridge.smsInsertAttempts)
        val inserted = bridge.insertedSms.single()
        assertEquals("+15550101234", inserted.address)
        assertEquals(body, inserted.body)
        assertEquals(1_700_001_000_000L, inserted.dateMs)
        assertEquals(1_700_000_000_000L, inserted.dateSentMs)
        assertEquals(7L, inserted.threadId)
        assertNull(inserted.subId)
    }

    @Test
    fun restoreSmsDirectSkipsDuplicateInsertWhenAlreadyInInbox() {
        val bridge = FakeDirectTelephonyBridge(smsAlreadyInInbox = true)

        val restored = ShizukuHelper.restoreSmsDirect(
            sender = "+15550101234",
            body = "Reminder at 01:00 PM",
            timestampMs = 1_700_000_000_000L,
            bridge = bridge,
            nowMs = 1_700_001_000_000L,
        )

        assertTrue(restored)
        assertEquals(0, bridge.smsInsertAttempts)
        assertTrue(bridge.insertedSms.isEmpty())
    }

    @Test
    fun restoreSmsDirectReturnsFalseWhenProviderReturnsDummyZeroRowId() {
        val bridge = FakeDirectTelephonyBridge(returnZeroRowId = true)

        val restored = ShizukuHelper.restoreSmsDirect(
            sender = "+15550101234",
            body = "Reminder at 02:30 PM",
            timestampMs = 1_700_000_000_000L,
            bridge = bridge,
            nowMs = 1_700_001_000_000L,
        )

        assertFalse(restored)
    }

    @Test
    fun restoreMmsDirectRestoresTextWithColonsAndImageAndMovesToInbox() {
        val bridge = FakeDirectTelephonyBridge()
        val imagePayload = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2, 3, 4)

        val restored = ShizukuHelper.restoreMmsDirect(
            sender = "+15550101234",
            body = "Corner Clinic: Arrive by 01:00 PM",
            timestampMs = 1_700_000_000_000L,
            imageBytes = imagePayload,
            mediaMimeType = "image/jpeg",
            bridge = bridge,
            nowMs = 1_700_003_600_000L,
            messageId = "smashsms-restore-test-1",
            contentId = "smashsms_img_0",
        )

        assertTrue(restored)
        assertTrue(bridge.mmsInboxIds.contains(1L))
        val draft = bridge.mmsDrafts[1L]
        assertEquals(7L, draft?.threadId)
        assertEquals(1_700_003_600L, draft?.timestampSec)
        assertEquals(1_700_000_000L, draft?.dateSentSec)
        assertEquals(2, draft?.subId)

        val addr = bridge.mmsAddrsByMms[1L]?.singleOrNull()
        assertEquals("+15550101234", addr?.address)
        assertEquals(137, addr?.type)

        val parts = bridge.mmsPartsByMms[1L].orEmpty()
        assertEquals(2, parts.size)
        assertEquals("text/plain", parts[0].second.contentType)
        assertEquals("Corner Clinic: Arrive by 01:00 PM", parts[0].second.text)

        assertEquals("image/jpeg", parts[1].second.contentType)
        assertEquals("<smashsms_img_0>", parts[1].second.contentId)
        assertArrayEquals(imagePayload, bridge.writtenBytesByPart[parts[1].first])
    }

    @Test
    fun restoreMmsDirectSkipsPlaceholderTextPartForImageOnlyMms() {
        val bridge = FakeDirectTelephonyBridge()
        val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

        val restored = ShizukuHelper.restoreMmsDirect(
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
        val parts = bridge.mmsPartsByMms[1L].orEmpty()
        assertEquals(1, parts.size)
        assertEquals("image/png", parts[0].second.contentType)
        assertArrayEquals(pngBytes, bridge.writtenBytesByPart[parts[0].first])
    }

    @Test
    fun restoreFullMmsDirectRestoresGroupAddressesAndMultipleAttachments() {
        val bridge = FakeDirectTelephonyBridge()
        val manifest = MmsMediaBackup.MmsBackupManifest(
            sender = "+15550101234",
            addresses = listOf(
                MmsMediaBackup.BackedUpAddress("+15550101234", type = 137),
                MmsMediaBackup.BackedUpAddress("+15550100000", type = 151),
                MmsMediaBackup.BackedUpAddress("+15550105678", type = 151),
            ),
            parts = listOf(
                MmsMediaBackup.BackedUpPart(
                    seq = 0,
                    contentType = "text/plain",
                    charset = 106,
                    name = "text_0.txt",
                    contentId = "<text_0>",
                    contentLocation = "text_0.txt",
                    text = "Corner Pharmacy: Ready at 04:15 PM",
                    fileName = null,
                ),
                MmsMediaBackup.BackedUpPart(
                    seq = 1,
                    contentType = "image/jpeg",
                    charset = 0,
                    name = "img.jpg",
                    contentId = "<img_1>",
                    contentLocation = "img.jpg",
                    text = null,
                    fileName = "part_0.jpg",
                ),
                MmsMediaBackup.BackedUpPart(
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

        val restored = ShizukuHelper.restoreFullMmsDirect(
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
        assertTrue(bridge.mmsInboxIds.contains(1L))
        assertEquals(3, bridge.mmsAddrsByMms[1L]?.size)
        val parts = bridge.mmsPartsByMms[1L].orEmpty()
        assertEquals(3, parts.size)
        assertEquals("Corner Pharmacy: Ready at 04:15 PM", parts[0].second.text)
        assertArrayEquals(imgBytes, bridge.writtenBytesByPart[parts[1].first])
        assertArrayEquals(vidBytes, bridge.writtenBytesByPart[parts[2].first])
    }

    @Test
    fun restoreFullMmsDirectSkipsDuplicateInsertWhenAlreadyInInbox() {
        val bridge = FakeDirectTelephonyBridge(mmsAlreadyInInbox = true)
        val manifest = MmsMediaBackup.MmsBackupManifest(
            sender = "+15550101234",
            addresses = listOf(MmsMediaBackup.BackedUpAddress("+15550101234", type = 137)),
            parts = listOf(
                MmsMediaBackup.BackedUpPart(
                    seq = 0,
                    contentType = "text/plain",
                    charset = 106,
                    name = "text_0.txt",
                    contentId = "<text_0>",
                    contentLocation = "text_0.txt",
                    text = "Department Store receipt",
                    fileName = null,
                ),
            ),
        )

        val restored = ShizukuHelper.restoreFullMmsDirect(
            sender = "+15550101234",
            timestampMs = 1_700_000_000_000L,
            manifest = manifest,
            partBytesByFileName = emptyMap(),
            bridge = bridge,
            nowMs = 1_700_002_000_000L,
        )

        assertTrue(restored)
        assertTrue(bridge.mmsDrafts.isEmpty())
    }

    @Test
    fun restoreFullMmsDirectRollsBackWhenAttachmentWriteFails() {
        val bridge = FakeDirectTelephonyBridge(failOnPartWrite = true)
        val manifest = MmsMediaBackup.MmsBackupManifest(
            sender = "+15550101234",
            addresses = listOf(
                MmsMediaBackup.BackedUpAddress("+15550101234", type = 137),
            ),
            parts = listOf(
                MmsMediaBackup.BackedUpPart(
                    seq = 0,
                    contentType = "image/png",
                    charset = 0,
                    name = "photo.png",
                    contentId = "<img_0>",
                    contentLocation = "photo.png",
                    text = null,
                    fileName = "part_0.png",
                ),
            ),
        )

        val restored = ShizukuHelper.restoreFullMmsDirect(
            sender = "+15550101234",
            timestampMs = 1_700_000_000_000L,
            manifest = manifest,
            partBytesByFileName = mapOf("part_0.png" to byteArrayOf(9, 8, 7)),
            bridge = bridge,
            nowMs = 1_700_002_000_000L,
            messageId = "smashsms-direct-mms-rollback",
        )

        assertFalse(restored)
        assertTrue(bridge.mmsDrafts.isEmpty())
        assertTrue(bridge.mmsInboxIds.isEmpty())
    }

    @Test
    fun restoreFullMmsDirectRollsBackWhenMoveToInboxFails() {
        val bridge = FakeDirectTelephonyBridge(failOnMoveToInbox = true)
        val manifest = MmsMediaBackup.MmsBackupManifest(
            sender = "+15550101234",
            addresses = listOf(MmsMediaBackup.BackedUpAddress("+15550101234", type = 137)),
            parts = listOf(
                MmsMediaBackup.BackedUpPart(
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

        val restored = ShizukuHelper.restoreFullMmsDirect(
            sender = "+15550101234",
            timestampMs = 1_700_000_000_000L,
            manifest = manifest,
            partBytesByFileName = emptyMap(),
            bridge = bridge,
            nowMs = 1_700_002_000_000L,
            messageId = "smashsms-full-restore-rollback",
        )

        assertFalse(restored)
        assertTrue(bridge.mmsDrafts.isEmpty())
    }

    @Test
    fun deleteDirectChecksPermissionAndDeletesViaBridge() {
        val bridge = FakeDirectTelephonyBridge()
        assertTrue(ShizukuHelper.deleteSmsByIdDirect(42L, bridge))
        assertTrue(ShizukuHelper.deleteMmsByIdDirect(99L, bridge))
        assertEquals(listOf(42L), bridge.deletedSmsIds)
        assertEquals(listOf(99L), bridge.deletedMmsIds)

        val deniedBridge = FakeDirectTelephonyBridge(hasShizukuPermission = false)
        assertFalse(ShizukuHelper.deleteSmsByIdDirect(42L, deniedBridge))
        assertFalse(ShizukuHelper.deleteMmsByIdDirect(99L, deniedBridge))
    }

    private class FakeDirectTelephonyBridge(
        private val hasShizukuPermission: Boolean = true,
        private val failWithSubId: Boolean = false,
        private val returnZeroRowId: Boolean = false,
        private val smsAlreadyInInbox: Boolean = false,
        private val mmsAlreadyInInbox: Boolean = false,
        private val failOnPartWrite: Boolean = false,
        private val failOnMoveToInbox: Boolean = false,
    ) : ShizukuHelper.DirectTelephonyBridge {
        var smsInsertAttempts = 0
        val insertedSms = mutableListOf<ShizukuHelper.SmsInsertSpec>()
        val deletedSmsIds = mutableListOf<Long>()
        val deletedMmsIds = mutableListOf<Long>()
        val mmsDrafts = linkedMapOf<Long, ShizukuHelper.MmsDraftSpec>()
        val mmsAddrsByMms = linkedMapOf<Long, MutableList<ShizukuHelper.MmsAddrSpec>>()
        val mmsPartsByMms = linkedMapOf<Long, MutableList<Pair<Long, ShizukuHelper.MmsPartSpec>>>()
        val writtenBytesByPart = linkedMapOf<Long, ByteArray>()
        val mmsInboxIds = linkedSetOf<Long>()
        private var nextSmsId = 1L
        private var nextMmsId = 1L
        private var nextPartId = 10L

        override fun hasPermission(): Boolean = hasShizukuPermission
        override fun ensureAppWriteSmsAppOp(): Boolean = true
        override fun defaultSmsSubId(): Int = 2
        override fun resolveThreadId(recipients: List<String>): Long = 7L

        override fun hasMatchingSmsInInbox(
            sender: String,
            body: String,
            dateSentMs: Long,
        ): Boolean = smsAlreadyInInbox

        override fun insertSms(spec: ShizukuHelper.SmsInsertSpec): ShizukuHelper.InsertResult {
            smsInsertAttempts++
            if (returnZeroRowId) {
                return ShizukuHelper.InsertResult(succeeded = false, rowId = 0L)
            }
            if (failWithSubId && spec.subId != null) {
                return ShizukuHelper.InsertResult(succeeded = false)
            }
            insertedSms += spec
            return ShizukuHelper.InsertResult(succeeded = true, rowId = nextSmsId++)
        }

        override fun hasMatchingMmsInInbox(sender: String, dateSentSec: Long): Boolean =
            mmsAlreadyInInbox

        override fun insertMmsDraft(spec: ShizukuHelper.MmsDraftSpec): ShizukuHelper.InsertResult {
            if (returnZeroRowId) {
                return ShizukuHelper.InsertResult(succeeded = false, rowId = 0L)
            }
            if (failWithSubId && spec.subId != null) {
                return ShizukuHelper.InsertResult(succeeded = false)
            }
            val id = nextMmsId++
            mmsDrafts[id] = spec
            return ShizukuHelper.InsertResult(succeeded = true, rowId = id)
        }

        override fun findMmsIdByMessageId(messageId: String): Long? =
            mmsDrafts.entries.firstOrNull { it.value.messageId == messageId }?.key

        override fun insertMmsAddr(mmsId: Long, spec: ShizukuHelper.MmsAddrSpec): Boolean {
            mmsAddrsByMms.getOrPut(mmsId) { mutableListOf() }.add(spec)
            return true
        }

        override fun insertMmsPart(
            mmsId: Long,
            spec: ShizukuHelper.MmsPartSpec,
        ): ShizukuHelper.InsertResult {
            val partId = nextPartId++
            mmsPartsByMms.getOrPut(mmsId) { mutableListOf() }.add(partId to spec)
            return ShizukuHelper.InsertResult(succeeded = true, rowId = partId)
        }

        override fun findPartIdByContentId(mmsId: Long, contentId: String): Long? =
            mmsPartsByMms[mmsId]?.firstOrNull { it.second.contentId == "<$contentId>" }?.first

        override fun writeMmsPartBytes(partId: Long, bytes: ByteArray): Boolean {
            if (failOnPartWrite) return false
            writtenBytesByPart[partId] = bytes
            return true
        }

        override fun moveMmsToInbox(mmsId: Long, timestampSec: Long): Boolean {
            if (failOnMoveToInbox || !mmsDrafts.containsKey(mmsId)) return false
            mmsInboxIds += mmsId
            return true
        }

        override fun deleteSmsById(smsId: Long): Boolean {
            deletedSmsIds += smsId
            return true
        }

        override fun deleteSmsByAddress(sender: String): Boolean = true

        override fun deleteMmsById(mmsId: Long): Boolean {
            deletedMmsIds += mmsId
            mmsDrafts.remove(mmsId)
            mmsAddrsByMms.remove(mmsId)
            mmsPartsByMms.remove(mmsId)
            mmsInboxIds.remove(mmsId)
            return true
        }
    }
}
