package com.smashsms.shizuku

import com.smashsms.data.QuarantinedMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File

internal data class RestoreOutcome(
    val needsRestore: Boolean,
    val restored: Boolean,
)

internal object MessageRestoreCoordinator {
    suspend fun allowAndRestore(
        message: QuarantinedMessage,
        isSmsPresentInTelephony: () -> Boolean,
        allowSenderAndIncrementOverride: suspend () -> Unit,
        restoreFullMms: (backupDirPath: String) -> Boolean = { false },
        restoreMms: (mediaFile: File, mimeType: String) -> Boolean,
        restoreSms: () -> Boolean,
        deleteQuarantinedMessage: suspend () -> Unit,
        deleteBackedUpMedia: (mediaPath: String?, mmsBackupPath: String?) -> Unit,
    ): RestoreOutcome {
        allowSenderAndIncrementOverride()
        val needsRestore = message.deletedFromTelephony ||
            (message.source == "SMS" && !isSmsPresentInTelephony())
        if (!needsRestore) {
            deleteQuarantinedMessage()
            deleteBackedUpMedia(message.mediaPath, message.mmsBackupPath)
            return RestoreOutcome(needsRestore = false, restored = false)
        }

        val mmsBackupPath = message.mmsBackupPath
        val mediaPath = message.mediaPath
        val mediaMimeType = message.mediaMimeType

        val didRestore = when {
            !mmsBackupPath.isNullOrBlank() && File(mmsBackupPath).isDirectory -> {
                restoreFullMms(mmsBackupPath)
            }
            !mediaPath.isNullOrBlank() && !mediaMimeType.isNullOrBlank() -> {
                val file = File(mediaPath)
                if (file.isFile) {
                    restoreMms(file, mediaMimeType)
                } else {
                    restoreSms()
                }
            }
            else -> restoreSms()
        }

        if (didRestore) {
            deleteQuarantinedMessage()
            deleteBackedUpMedia(mediaPath, mmsBackupPath)
        }
        return RestoreOutcome(needsRestore = true, restored = didRestore)
    }

    suspend fun performDeferredDelete(
        showUndoSnackbar: suspend () -> Boolean,
        onUndo: () -> Unit,
        onCommitDelete: suspend () -> Unit,
    ) {
        var undone = false
        try {
            undone = showUndoSnackbar()
            if (undone) {
                onUndo()
            }
        } finally {
            if (!undone) {
                withContext(NonCancellable + Dispatchers.IO) {
                    onCommitDelete()
                }
            }
        }
    }
}
