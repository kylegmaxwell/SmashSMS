package com.smashsms

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import com.smashsms.data.AllowedKeyword
import com.smashsms.data.AllowedSender
import com.smashsms.data.CustomKeyword
import com.smashsms.data.MmsMediaBackup
import com.smashsms.data.QuarantinedMessage
import com.smashsms.data.RuleStat
import com.smashsms.ui.theme.SmashSMSTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class MainActivityUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun setupTabShowsMissingPermissions() {
        composeRule.setContent {
            SmashSMSTheme {
                SmashSmsContent(
                    status = SetupStatus(
                        runtimePermissionsGranted = false,
                        notificationAccessGranted = false,
                        shizukuRunning = true,
                        shizukuGranted = false,
                    ),
                    selectedTab = SmashTab.SETUP,
                    onSelectTab = {},
                    messages = emptyList(),
                    customKeywords = emptyList(),
                    allowedSenders = emptyList(),
                    onRequestRuntimePermissions = {},
                    onOpenNotificationListenerSettings = {},
                    onRequestShizukuPermission = {},
                    onOpenGoogleMessagesNotifications = {},
                    onAllowMessage = {},
                    onDeleteMessage = {},
                    onClearAll = {},
                    onAddCustomKeyword = { _, _ -> },
                    onToggleCustomKeyword = { _, _ -> },
                    onDeleteCustomKeyword = {},
                    onRemoveAllowedSender = {},
                )
            }
        }

        composeRule.onNodeWithText("Grant").assertIsDisplayed()
        composeRule.onNodeWithText("Open Settings").assertIsDisplayed()
        composeRule.onNodeWithText("Authorize").assertIsDisplayed()
        composeRule.onNodeWithText("App Settings").assertIsDisplayed()
    }

    @Test
    fun reviewTabDisplaysQuarantinedMessagesAndHandlesAllowAndClearAll() {
        var cleared = false
        var allowedSender: String? = null
        val sample = QuarantinedMessage(
            id = 1L,
            sender = "+15550192834",
            body = "Chip in now via ActBlue!",
            timestamp = 1_700_000_000_000L,
            matchedRule = "Political",
            source = "SMS",
            deletedFromTelephony = true,
        )

        composeRule.setContent {
            SmashSMSTheme {
                SmashSmsContent(
                    status = SetupStatus(
                        runtimePermissionsGranted = true,
                        notificationAccessGranted = true,
                        shizukuRunning = true,
                        shizukuGranted = true,
                    ),
                    selectedTab = SmashTab.REVIEW,
                    onSelectTab = {},
                    messages = listOf(sample),
                    customKeywords = emptyList(),
                    allowedSenders = emptyList(),
                    onRequestRuntimePermissions = {},
                    onOpenNotificationListenerSettings = {},
                    onRequestShizukuPermission = {},
                    onOpenGoogleMessagesNotifications = {},
                    onAllowMessage = { allowedSender = it.sender },
                    onDeleteMessage = {},
                    onClearAll = { cleared = true },
                    onAddCustomKeyword = { _, _ -> },
                    onToggleCustomKeyword = { _, _ -> },
                    onDeleteCustomKeyword = {},
                    onRemoveAllowedSender = {},
                )
            }
        }

        composeRule.onNodeWithText("Quarantined Messages (1)").assertIsDisplayed()
        composeRule.onNodeWithText("+15550192834").assertIsDisplayed()
        composeRule.onNodeWithText("Political").assertIsDisplayed()
        composeRule.onNodeWithText("SMS • Deleted").assertIsDisplayed()
        composeRule.onNodeWithText("Chip in now via ActBlue!").assertIsDisplayed()

        composeRule.onNodeWithText("Allow & Restore").performClick()
        assertEquals("+15550192834", allowedSender)

        composeRule.onNodeWithText("Clear All").performClick()
        composeRule.onNodeWithText("Clear all quarantined messages?").assertIsDisplayed()
        composeRule.onNodeWithText("Cancel").performClick()
        assertFalse(cleared)

        composeRule.onNodeWithText("Clear All").performClick()
        composeRule.onNodeWithText("Delete All").performClick()
        assertTrue(cleared)
    }

    @Test
    fun reviewTabDisplaysQuarantinedMmsImagePreviewAndAllowsRestore() {
        val bitmap = android.graphics.Bitmap.createBitmap(16, 16, android.graphics.Bitmap.Config.ARGB_8888)
        val tempFile = java.io.File.createTempFile("ui_mms_preview_", ".png")
        try {
            tempFile.outputStream().use { out ->
                bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
            }
            var allowedMessage: QuarantinedMessage? = null
            val mmsSample = QuarantinedMessage(
                id = 2L,
                sender = "+15550104321",
                body = "[Image attachment]",
                timestamp = 1_700_000_000_000L,
                matchedRule = "Unknown Image",
                source = "MMS",
                deletedFromTelephony = true,
                mediaPath = tempFile.absolutePath,
                mediaMimeType = "image/png",
            )

            composeRule.setContent {
                SmashSMSTheme {
                    SmashSmsContent(
                        status = SetupStatus(
                            runtimePermissionsGranted = true,
                            notificationAccessGranted = true,
                            shizukuRunning = true,
                            shizukuGranted = true,
                        ),
                        selectedTab = SmashTab.REVIEW,
                        onSelectTab = {},
                        messages = listOf(mmsSample),
                        customKeywords = emptyList(),
                        allowedSenders = emptyList(),
                        onRequestRuntimePermissions = {},
                        onOpenNotificationListenerSettings = {},
                        onRequestShizukuPermission = {},
                        onOpenGoogleMessagesNotifications = {},
                        onAllowMessage = { allowedMessage = it },
                        onDeleteMessage = {},
                        onClearAll = {},
                        onAddCustomKeyword = { _, _ -> },
                        onToggleCustomKeyword = { _, _ -> },
                        onDeleteCustomKeyword = {},
                        onRemoveAllowedSender = {},
                    )
                }
            }

            composeRule.onNodeWithText("+15550104321").assertIsDisplayed()
            composeRule.onNodeWithText("Unknown Image").assertIsDisplayed()
            composeRule.onNodeWithText("MMS • Deleted").assertIsDisplayed()
            composeRule.onNodeWithText("[Image attachment]").assertIsDisplayed()
            composeRule.onNodeWithContentDescription("Quarantined image attachment").assertDoesNotExist()
            composeRule.onNodeWithText("View Image").assertIsDisplayed().performClick()
            composeRule.onNodeWithContentDescription("Quarantined image attachment").assertIsDisplayed()
            composeRule.onNodeWithText("Hide Image").assertIsDisplayed()

            composeRule.onNodeWithText("[Image attachment]").performClick()
            composeRule.onNodeWithContentDescription("Quarantined image attachment").assertDoesNotExist()
            composeRule.onNodeWithText("View Image").assertIsDisplayed()

            composeRule.onNodeWithText("Allow & Restore").performClick()
            assertEquals(mmsSample.id, allowedMessage?.id)
            assertEquals("image/png", allowedMessage?.mediaMimeType)
        } finally {
            bitmap.recycle()
            tempFile.delete()
        }
    }

    @Test
    fun reviewTabTogglesMultipleBackedUpMmsImages() {
        val bitmap = android.graphics.Bitmap.createBitmap(16, 16, android.graphics.Bitmap.Config.ARGB_8888)
        val backupDir = java.nio.file.Files.createTempDirectory("ui_multi_mms_").toFile()
        try {
            val img1 = java.io.File(backupDir, "part_0.png")
            val img2 = java.io.File(backupDir, "part_1.png")
            img1.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            img2.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            val manifest = MmsMediaBackup.MmsBackupManifest(
                sender = "+15550107777",
                addresses = listOf(MmsMediaBackup.BackedUpAddress(address = "+15550107777", type = 137)),
                parts = listOf(
                    MmsMediaBackup.BackedUpPart(0, "image/png", 0, "", "", "", null, img1.name),
                    MmsMediaBackup.BackedUpPart(1, "image/png", 0, "", "", "", null, img2.name),
                ),
            )
            java.io.File(backupDir, "manifest.txt").writeText(manifest.serialize(), Charsets.UTF_8)

            val mmsSample = QuarantinedMessage(
                id = 3L,
                sender = "+15550107777",
                body = "[Image attachment]",
                timestamp = 1_700_000_000_000L,
                matchedRule = "Unknown Image",
                source = "MMS",
                deletedFromTelephony = true,
                mediaPath = img1.absolutePath,
                mediaMimeType = "image/png",
                mmsBackupPath = backupDir.absolutePath,
            )

            composeRule.setContent {
                SmashSMSTheme {
                    SmashSmsContent(
                        status = SetupStatus(
                            runtimePermissionsGranted = true,
                            notificationAccessGranted = true,
                            shizukuRunning = true,
                            shizukuGranted = true,
                        ),
                        selectedTab = SmashTab.REVIEW,
                        onSelectTab = {},
                        messages = listOf(mmsSample),
                        customKeywords = emptyList(),
                        allowedSenders = emptyList(),
                        onRequestRuntimePermissions = {},
                        onOpenNotificationListenerSettings = {},
                        onRequestShizukuPermission = {},
                        onOpenGoogleMessagesNotifications = {},
                        onAllowMessage = {},
                        onDeleteMessage = {},
                        onClearAll = {},
                        onAddCustomKeyword = { _, _ -> },
                        onToggleCustomKeyword = { _, _ -> },
                        onDeleteCustomKeyword = {},
                        onRemoveAllowedSender = {},
                    )
                }
            }

            composeRule.onNodeWithContentDescription("Quarantined image attachment 1").assertDoesNotExist()
            composeRule.onNodeWithContentDescription("Quarantined image attachment 2").assertDoesNotExist()
            composeRule.onNodeWithText("View 2 Images").assertIsDisplayed().performClick()
            composeRule.onNodeWithContentDescription("Quarantined image attachment 1").assertIsDisplayed()
            composeRule.onNodeWithContentDescription("Quarantined image attachment 2").assertIsDisplayed()
            composeRule.onNodeWithText("Hide Images").assertIsDisplayed()
        } finally {
            bitmap.recycle()
            backupDir.deleteRecursively()
        }
    }

    @Test
    fun rulesTabAddsCustomKeywordAndSwitchesTabs() {
        var addedKeyword: String? = null
        var exported = false
        var resetStats = false
        var blockUnknownImages by mutableStateOf(true)
        var allowVerifiedBusinesses by mutableStateOf(true)
        var currentTab by mutableStateOf(SmashTab.REVIEW)

        composeRule.setContent {
            SmashSMSTheme {
                SmashSmsContent(
                    status = SetupStatus(
                        runtimePermissionsGranted = true,
                        notificationAccessGranted = true,
                        shizukuRunning = true,
                        shizukuGranted = true,
                    ),
                    selectedTab = currentTab,
                    onSelectTab = { currentTab = it },
                    messages = emptyList(),
                    customKeywords = listOf(
                        CustomKeyword(id = 1L, keyword = "crypto giveaway"),
                    ),
                    allowedSenders = listOf(
                        AllowedSender(id = 1L, sender = "+15550192834"),
                    ),
                    ruleStats = listOf(
                        RuleStat(ruleName = "Political", blockedCount = 3, overrideCount = 1),
                    ),
                    blockUnknownImages = blockUnknownImages,
                    allowVerifiedBusinesses = allowVerifiedBusinesses,
                    onToggleBlockUnknownImages = { blockUnknownImages = it },
                    onToggleAllowVerifiedBusinesses = { allowVerifiedBusinesses = it },
                    onRequestRuntimePermissions = {},
                    onOpenNotificationListenerSettings = {},
                    onRequestShizukuPermission = {},
                    onOpenGoogleMessagesNotifications = {},
                    onAllowMessage = {},
                    onDeleteMessage = {},
                    onClearAll = {},
                    onAddCustomKeyword = { kw, _ -> addedKeyword = kw },
                    onToggleCustomKeyword = { _, _ -> },
                    onDeleteCustomKeyword = {},
                    onRemoveAllowedSender = {},
                    onExportManifest = { exported = true },
                    onResetRuleStats = { resetStats = true },
                )
            }
        }

        composeRule.onNodeWithText("3 Blocked • Nothing New").assertDoesNotExist()
        composeRule.onNodeWithText("Ready to Smash Spam").assertIsDisplayed()
        composeRule.onNodeWithText("Inbox clean — nothing new").assertIsDisplayed()
        composeRule.onNodeWithText("2 blocked, 1 restored, 0 waiting for review. Messages from saved contacts and verified businesses are never filtered.").assertIsDisplayed()

        composeRule.onNodeWithText("Rules").performClick()
        composeRule.onNodeWithText("Block Unknown Images").assertIsDisplayed()
        composeRule.onNodeWithText("Allow Verified Businesses").assertIsDisplayed()
        composeRule.onNodeWithText("Test Filter").assertDoesNotExist()
        composeRule.onNodeWithText("Custom Block Keywords (1)").assertDoesNotExist()

        composeRule.onNodeWithText("3 blocks • 1 overrides • 1 custom patterns")
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText("Export Manifest")
            .performScrollTo()
            .performClick()
        assertTrue(exported)

        composeRule.onNodeWithText("Reset Stats")
            .performScrollTo()
            .performClick()
        assertTrue(resetStats)

        composeRule.onNodeWithText("Political • 3💥 1📥").assertExists()

        composeRule.onNodeWithText("Keywords").performClick()
        composeRule.onNodeWithText("Custom Allow Keywords (0)").assertIsDisplayed()
        composeRule.onNodeWithText("Custom Block Keywords (1)")
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText("crypto giveaway")
            .performScrollTo()
            .assertIsDisplayed()

        composeRule.onNodeWithText("Block keyword or phrase")
            .performScrollTo()
            .performTextInput("solar rebate")
        composeRule.onNodeWithText("Add Keyword")
            .performScrollTo()
            .performClick()
        assertEquals("solar rebate", addedKeyword)
    }

    @Test
    fun setupTabTriggersRecentScanAndShowsScanningState() {
        var scanClicked = false
        var isScanning by mutableStateOf(false)

        composeRule.setContent {
            SmashSMSTheme {
                SmashSmsContent(
                    status = SetupStatus(
                        runtimePermissionsGranted = true,
                        notificationAccessGranted = true,
                        shizukuRunning = false,
                        shizukuGranted = false,
                    ),
                    selectedTab = SmashTab.SETUP,
                    onSelectTab = {},
                    messages = emptyList(),
                    customKeywords = emptyList(),
                    allowedSenders = emptyList(),
                    isScanningRecent = isScanning,
                    onScanRecentMessages = {
                        scanClicked = true
                        isScanning = true
                    },
                    onRequestRuntimePermissions = {},
                    onOpenNotificationListenerSettings = {},
                    onRequestShizukuPermission = {},
                    onOpenGoogleMessagesNotifications = {},
                    onAllowMessage = {},
                    onDeleteMessage = {},
                    onClearAll = {},
                    onAddCustomKeyword = { _, _ -> },
                    onToggleCustomKeyword = { _, _ -> },
                    onDeleteCustomKeyword = {},
                    onRemoveAllowedSender = {},
                )
            }
        }

        composeRule.onNodeWithText("Filter Recent Messages").assertIsDisplayed()
        composeRule.onNodeWithText("Scan Last 24 Hours").performClick()
        assertTrue(scanClicked)
        composeRule.onNodeWithText("Scanning Last 24 Hours…").assertIsDisplayed()
    }

    @Test
    fun swipingLeftAndRightSwitchesAcrossAllTabs() {
        var currentTab by mutableStateOf(SmashTab.REVIEW)

        composeRule.setContent {
            SmashSMSTheme {
                SmashSmsContent(
                    status = SetupStatus(
                        runtimePermissionsGranted = true,
                        notificationAccessGranted = true,
                        shizukuRunning = true,
                        shizukuGranted = true,
                    ),
                    selectedTab = currentTab,
                    onSelectTab = { currentTab = it },
                    messages = emptyList(),
                    customKeywords = emptyList(),
                    allowedSenders = emptyList(),
                    onRequestRuntimePermissions = {},
                    onOpenNotificationListenerSettings = {},
                    onRequestShizukuPermission = {},
                    onOpenGoogleMessagesNotifications = {},
                    onAllowMessage = {},
                    onDeleteMessage = {},
                    onClearAll = {},
                    onAddCustomKeyword = { _, _ -> },
                    onToggleCustomKeyword = { _, _ -> },
                    onDeleteCustomKeyword = {},
                    onRemoveAllowedSender = {},
                )
            }
        }

        composeRule.onNodeWithText("Ready to Smash Spam").assertIsDisplayed()

        composeRule.onRoot().performTouchInput { swipeLeft() }
        composeRule.waitForIdle()
        assertEquals(SmashTab.RULES, currentTab)
        composeRule.onNodeWithText("Allow Verified Businesses").assertIsDisplayed()

        composeRule.onRoot().performTouchInput { swipeLeft() }
        composeRule.waitForIdle()
        assertEquals(SmashTab.KEYWORDS, currentTab)
        composeRule.onNodeWithText("Custom Allow Keywords (0)").assertIsDisplayed()

        composeRule.onRoot().performTouchInput { swipeLeft() }
        composeRule.waitForIdle()
        assertEquals(SmashTab.SETUP, currentTab)
        composeRule.onNodeWithText("Setup & Permissions").assertIsDisplayed()

        composeRule.onRoot().performTouchInput { swipeRight() }
        composeRule.waitForIdle()
        assertEquals(SmashTab.KEYWORDS, currentTab)
        composeRule.onNodeWithText("Custom Block Keywords (0)").assertIsDisplayed()

        composeRule.onRoot().performTouchInput { swipeRight() }
        composeRule.waitForIdle()
        assertEquals(SmashTab.RULES, currentTab)
        composeRule.onNodeWithText("Block Unknown Images").assertIsDisplayed()

        composeRule.onRoot().performTouchInput { swipeRight() }
        composeRule.waitForIdle()
        assertEquals(SmashTab.REVIEW, currentTab)
        composeRule.onNodeWithText("Ready to Smash Spam").assertIsDisplayed()
    }

    @Test
    fun rulesTabLongAllowedSenderKeepsRemoveButtonClickable() {
        var removedId: Long? = null
        val longRbmSender = "very_long_corner_pharmacy_verified_business_agent@rbm.goog"

        composeRule.setContent {
            SmashSMSTheme {
                SmashSmsContent(
                    status = SetupStatus(
                        runtimePermissionsGranted = true,
                        notificationAccessGranted = true,
                        shizukuRunning = true,
                        shizukuGranted = true,
                    ),
                    selectedTab = SmashTab.RULES,
                    onSelectTab = {},
                    messages = emptyList(),
                    customKeywords = emptyList(),
                    allowedSenders = listOf(AllowedSender(id = 7L, sender = longRbmSender)),
                    onRequestRuntimePermissions = {},
                    onOpenNotificationListenerSettings = {},
                    onRequestShizukuPermission = {},
                    onOpenGoogleMessagesNotifications = {},
                    onAllowMessage = {},
                    onDeleteMessage = {},
                    onClearAll = {},
                    onAddCustomKeyword = { _, _ -> },
                    onToggleCustomKeyword = { _, _ -> },
                    onDeleteCustomKeyword = {},
                    onRemoveAllowedSender = { removedId = it },
                )
            }
        }

        composeRule.onNodeWithText(longRbmSender)
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText("Remove")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        assertEquals(7L, removedId)
    }

    @Test
    fun keywordsTabAddsAndDisplaysAllowKeyword() {
        var addedAllowKeyword: String? = null

        composeRule.setContent {
            SmashSMSTheme {
                SmashSmsContent(
                    status = SetupStatus(
                        runtimePermissionsGranted = true,
                        notificationAccessGranted = true,
                        shizukuRunning = true,
                        shizukuGranted = true,
                    ),
                    selectedTab = SmashTab.KEYWORDS,
                    onSelectTab = {},
                    messages = emptyList(),
                    customKeywords = emptyList(),
                    allowedKeywords = listOf(AllowedKeyword(id = 1L, keyword = "appointment")),
                    allowedSenders = emptyList(),
                    onRequestRuntimePermissions = {},
                    onOpenNotificationListenerSettings = {},
                    onRequestShizukuPermission = {},
                    onOpenGoogleMessagesNotifications = {},
                    onAllowMessage = {},
                    onDeleteMessage = {},
                    onClearAll = {},
                    onAddCustomKeyword = { _, _ -> },
                    onToggleCustomKeyword = { _, _ -> },
                    onDeleteCustomKeyword = {},
                    onAddAllowedKeyword = { kw, _ -> addedAllowKeyword = kw },
                    onRemoveAllowedSender = {},
                )
            }
        }

        composeRule.onNodeWithText("Custom Allow Keywords (1)")
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText("appointment")
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText("Allow keyword or phrase")
            .performScrollTo()
            .performTextInput("dentist")
        composeRule.onNodeWithText("Add Allow Keyword")
            .performScrollTo()
            .performClick()
        assertEquals("dentist", addedAllowKeyword)
    }

    @Test
    fun reviewTabShowsClearAndRetryButtonsForAllowedAndRestoredMessages() {
        var retriedId: Long? = null
        var clearedId: Long? = null
        val restoredMsg = QuarantinedMessage(
            id = 21L,
            sender = "Corner Dental",
            body = "Confirming your Tuesday cleaning. Reply STOP to end.",
            timestamp = 1_700_000_000_000L,
            matchedRule = "Opt-Out Prompt",
            source = "SMS",
            deletedFromTelephony = true,
            allowed = true,
            restored = true,
        )
        val failedMsg = QuarantinedMessage(
            id = 22L,
            sender = "+15550108888",
            body = "Reminder: appointment tomorrow. Reply STOP to end.",
            timestamp = 1_699_999_000_000L,
            matchedRule = "Opt-Out Prompt",
            source = "SMS",
            deletedFromTelephony = true,
            allowed = true,
            restored = false,
        )

        composeRule.setContent {
            SmashSMSTheme {
                SmashSmsContent(
                    status = SetupStatus(
                        runtimePermissionsGranted = true,
                        notificationAccessGranted = true,
                        shizukuRunning = true,
                        shizukuGranted = true,
                    ),
                    selectedTab = SmashTab.REVIEW,
                    onSelectTab = {},
                    messages = listOf(restoredMsg, failedMsg),
                    customKeywords = emptyList(),
                    allowedSenders = emptyList(),
                    onRequestRuntimePermissions = {},
                    onOpenNotificationListenerSettings = {},
                    onRequestShizukuPermission = {},
                    onOpenGoogleMessagesNotifications = {},
                    onAllowMessage = { retriedId = it.id },
                    onDeleteMessage = {},
                    onClearMessage = { clearedId = it.id },
                    onClearAll = {},
                    onAddCustomKeyword = { _, _ -> },
                    onToggleCustomKeyword = { _, _ -> },
                    onDeleteCustomKeyword = {},
                    onRemoveAllowedSender = {},
                )
            }
        }

        composeRule.onNodeWithText("Allowed • Restored").assertIsDisplayed()
        composeRule.onNodeWithText("Allowed • Restore Failed").performScrollTo().assertIsDisplayed()

        composeRule.onAllNodes(androidx.compose.ui.test.hasText("Clear"))[0].performClick()
        assertEquals(21L, clearedId)

        composeRule.onAllNodes(androidx.compose.ui.test.hasText("Retry Restore"))[1]
            .performScrollTo()
            .performClick()
        assertEquals(22L, retriedId)
    }
}
