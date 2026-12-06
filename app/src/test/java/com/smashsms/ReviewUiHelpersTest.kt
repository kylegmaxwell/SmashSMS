package com.smashsms

import com.smashsms.data.MmsMediaBackup
import com.smashsms.data.QuarantinedMessage
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ReviewUiHelpersTest {

    @Test
    fun formatReviewEmptySummary_showsNetBlockedAndRestoredWhenOverridesExist() {
        val text = formatReviewEmptySummary(totalBlockedCount = 4, totalOverrideCount = 1)
        assertEquals(
            "3 blocked, 1 restored, 0 waiting for review. Messages from saved contacts and verified businesses are never filtered.",
            text,
        )
    }

    @Test
    fun formatReviewEmptySummary_omitsRestoredWhenZeroOverrides() {
        val text = formatReviewEmptySummary(totalBlockedCount = 3, totalOverrideCount = 0)
        assertEquals(
            "3 blocked, 0 waiting for review. Messages from saved contacts and verified businesses are never filtered.",
            text,
        )
    }

    @Test
    fun formatReviewEmptySummary_showsEmptyPromptWhenNoHistory() {
        val text = formatReviewEmptySummary(totalBlockedCount = 0, totalOverrideCount = 0)
        assertEquals(
            "No quarantined spam yet. Messages from saved contacts and verified businesses are never filtered.",
            text,
        )
    }

    @Test
    fun resolveBackedUpImageFiles_collectsAllImagesFromFullMmsManifest() {
        val dir = Files.createTempDirectory("review_mms_imgs_").toFile()
        try {
            val img1 = File(dir, "part_0.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val img2 = File(dir, "part_1.png").apply { writeBytes(byteArrayOf(4, 5, 6)) }
            File(dir, "part_2.mp4").apply { writeBytes(byteArrayOf(7, 8, 9)) }
            val manifest = MmsMediaBackup.MmsBackupManifest(
                sender = "+15550101234",
                addresses = listOf(MmsMediaBackup.BackedUpAddress(address = "+15550101234", type = 137)),
                parts = listOf(
                    MmsMediaBackup.BackedUpPart(0, "image/jpeg", 0, "", "", "", null, img1.name),
                    MmsMediaBackup.BackedUpPart(1, "image/png", 0, "", "", "", null, img2.name),
                    MmsMediaBackup.BackedUpPart(2, "video/mp4", 0, "", "", "", null, "part_2.mp4"),
                    MmsMediaBackup.BackedUpPart(3, "text/plain", 106, "", "", "", "hello", null),
                ),
            )
            File(dir, "manifest.txt").writeText(manifest.serialize(), Charsets.UTF_8)

            val message = QuarantinedMessage(
                id = 10L,
                sender = "+15550101234",
                body = "hello",
                timestamp = 1_700_000_000_000L,
                matchedRule = "Unknown Image",
                source = "MMS",
                deletedFromTelephony = true,
                mediaPath = img1.absolutePath,
                mediaMimeType = "image/jpeg",
                mmsBackupPath = dir.absolutePath,
            )

            val files = resolveBackedUpImageFiles(message)
            assertEquals(listOf(img1.absolutePath, img2.absolutePath), files.map { it.absolutePath })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun resolveBackedUpImageFiles_fallsBackToLegacyMediaPath() {
        val tempImg = File.createTempFile("review_legacy_img_", ".png")
        try {
            tempImg.writeBytes(byteArrayOf(1, 2, 3))
            val message = QuarantinedMessage(
                id = 11L,
                sender = "+15550105555",
                body = "[Image attachment]",
                timestamp = 1_700_000_000_000L,
                matchedRule = "Unknown Image",
                source = "MMS",
                deletedFromTelephony = true,
                mediaPath = tempImg.absolutePath,
                mediaMimeType = "image/png",
                mmsBackupPath = null,
            )

            val files = resolveBackedUpImageFiles(message)
            assertEquals(listOf(tempImg.absolutePath), files.map { it.absolutePath })
        } finally {
            tempImg.delete()
        }
    }
}
