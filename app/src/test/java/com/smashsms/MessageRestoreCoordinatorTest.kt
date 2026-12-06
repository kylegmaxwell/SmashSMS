package com.smashsms

import com.smashsms.data.QuarantinedMessage
import com.smashsms.shizuku.MessageRestoreCoordinator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class MessageRestoreCoordinatorTest {

    @Test
    fun allowAndRestoreUsesFullMmsBackupAndCleansUpDirectoryOnSuccess() = runBlocking {
        val backupDir = Files.createTempDirectory("full_mms_restore_test_").toFile()
        val imageFile = File(backupDir, "part_0.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        try {
            val message = QuarantinedMessage(
                id = 10L,
                sender = "+15550101234",
                body = "[Image attachment]",
                timestamp = 1_700_000_000_000L,
                matchedRule = "Unknown Image",
                source = "MMS",
                deletedFromTelephony = true,
                mediaPath = imageFile.absolutePath,
                mediaMimeType = "image/jpeg",
                mmsBackupPath = backupDir.absolutePath,
            )

            var fullMmsRestored = false
            var legacyMmsRestored = false
            var deletedFromRoom = false

            val outcome = MessageRestoreCoordinator.allowAndRestore(
                message = message,
                isSmsPresentInTelephony = { true },
                allowSenderAndIncrementOverride = {},
                restoreFullMms = { path ->
                    assertEquals(backupDir.absolutePath, path)
                    fullMmsRestored = true
                    true
                },
                restoreMms = { _, _ ->
                    legacyMmsRestored = true
                    true
                },
                restoreSms = { true },
                deleteQuarantinedMessage = { deletedFromRoom = true },
                deleteBackedUpMedia = { _, mmsPath ->
                    if (mmsPath != null) File(mmsPath).deleteRecursively()
                },
            )

            assertTrue(outcome.needsRestore)
            assertTrue(outcome.restored)
            assertTrue(fullMmsRestored)
            assertFalse(legacyMmsRestored)
            assertTrue(deletedFromRoom)
            assertFalse(backupDir.exists())
        } finally {
            backupDir.deleteRecursively()
        }
    }

    @Test
    fun allowAndRestoreUsesMmsRestoreAndCleansUpOnSuccess() = runBlocking {
        val tempImage = File.createTempFile("mms_restore_test_", ".jpg")
        try {
            tempImage.writeBytes(byteArrayOf(1, 2, 3, 4))
            val message = QuarantinedMessage(
                id = 11L,
                sender = "+15550101234",
                body = "[Image attachment]",
                timestamp = 1_700_000_000_000L,
                matchedRule = "Unknown Image",
                source = "MMS",
                deletedFromTelephony = true,
                mediaPath = tempImage.absolutePath,
                mediaMimeType = "image/jpeg",
            )

            var allowed = false
            var mmsRestored = false
            var smsRestored = false
            var deletedFromRoom = false
            var deletedMediaPath: String? = null

            val outcome = MessageRestoreCoordinator.allowAndRestore(
                message = message,
                isSmsPresentInTelephony = { true },
                allowSenderAndIncrementOverride = { allowed = true },
                restoreMms = { file, mimeType ->
                    assertEquals(tempImage.absolutePath, file.absolutePath)
                    assertEquals("image/jpeg", mimeType)
                    mmsRestored = true
                    true
                },
                restoreSms = {
                    smsRestored = true
                    true
                },
                deleteQuarantinedMessage = { deletedFromRoom = true },
                deleteBackedUpMedia = { path, _ ->
                    deletedMediaPath = path
                    if (path != null) File(path).delete()
                },
            )

            assertTrue(allowed)
            assertTrue(outcome.needsRestore)
            assertTrue(outcome.restored)
            assertTrue(mmsRestored)
            assertFalse(smsRestored)
            assertTrue(deletedFromRoom)
            assertEquals(tempImage.absolutePath, deletedMediaPath)
            assertFalse(tempImage.exists())
        } finally {
            tempImage.delete()
        }
    }

    @Test
    fun allowAndRestoreKeepsMessageAndMediaWhenMmsRestoreFails() = runBlocking {
        val tempImage = File.createTempFile("mms_restore_fail_", ".png")
        try {
            tempImage.writeBytes(byteArrayOf(5, 6, 7, 8))
            val message = QuarantinedMessage(
                id = 12L,
                sender = "+15550105678",
                body = "Look at this",
                timestamp = 1_700_000_000_000L,
                matchedRule = "Unknown Image",
                source = "MMS",
                deletedFromTelephony = true,
                mediaPath = tempImage.absolutePath,
                mediaMimeType = "image/png",
            )

            var allowed = false
            var deletedFromRoom = false
            var mediaCleanupCalled = false

            val outcome = MessageRestoreCoordinator.allowAndRestore(
                message = message,
                isSmsPresentInTelephony = { false },
                allowSenderAndIncrementOverride = { allowed = true },
                restoreMms = { _, _ -> false },
                restoreSms = { true },
                deleteQuarantinedMessage = { deletedFromRoom = true },
                deleteBackedUpMedia = { _, _ -> mediaCleanupCalled = true },
            )

            assertTrue(allowed)
            assertTrue(outcome.needsRestore)
            assertFalse(outcome.restored)
            assertFalse(deletedFromRoom)
            assertFalse(mediaCleanupCalled)
            assertTrue(tempImage.exists())
        } finally {
            tempImage.delete()
        }
    }

    @Test
    fun allowAndRestoreFallsBackToSmsWhenMediaIsAbsent() = runBlocking {
        val message = QuarantinedMessage(
            id = 13L,
            sender = "+15550109999",
            body = "Hello",
            timestamp = 1_700_000_000_000L,
            matchedRule = "Opt-Out Prompt",
            source = "SMS",
            deletedFromTelephony = true,
            mediaPath = null,
            mediaMimeType = null,
        )

        var mmsRestored = false
        var smsRestored = false
        var deletedFromRoom = false

        val outcome = MessageRestoreCoordinator.allowAndRestore(
            message = message,
            isSmsPresentInTelephony = { false },
            allowSenderAndIncrementOverride = {},
            restoreMms = { _, _ ->
                mmsRestored = true
                true
            },
            restoreSms = {
                smsRestored = true
                true
            },
            deleteQuarantinedMessage = { deletedFromRoom = true },
            deleteBackedUpMedia = { _, _ -> },
        )

        assertTrue(outcome.needsRestore)
        assertTrue(outcome.restored)
        assertFalse(mmsRestored)
        assertTrue(smsRestored)
        assertTrue(deletedFromRoom)
    }

    @Test
    fun performDeferredDeleteCommitsOnlyAfterSnackbarDismissesWithoutUndo() = runBlocking {
        var committed = false
        var undone = false

        MessageRestoreCoordinator.performDeferredDelete(
            showUndoSnackbar = { false },
            onUndo = { undone = true },
            onCommitDelete = { committed = true },
        )
        assertFalse(undone)
        assertTrue(committed)

        committed = false
        undone = false
        MessageRestoreCoordinator.performDeferredDelete(
            showUndoSnackbar = { true },
            onUndo = { undone = true },
            onCommitDelete = { committed = true },
        )
        assertTrue(undone)
        assertFalse(committed)
    }

    @Test
    fun performDeferredDeleteStillCommitsIfCancelledBeforeSnackbarCompletes() = runBlocking {
        var committed = false
        var started = false

        val job = async {
            try {
                MessageRestoreCoordinator.performDeferredDelete(
                    showUndoSnackbar = {
                        started = true
                        delay(10_000L)
                        false
                    },
                    onUndo = {},
                    onCommitDelete = { committed = true },
                )
            } catch (_: CancellationException) {
            }
        }
        while (!started) {
            delay(10L)
        }
        job.cancelAndJoin()

        assertTrue(committed)
    }
}
