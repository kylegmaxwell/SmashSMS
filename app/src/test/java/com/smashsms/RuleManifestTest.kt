package com.smashsms

import com.smashsms.data.AllowedKeyword
import com.smashsms.data.AllowedSender
import com.smashsms.data.CustomKeyword
import com.smashsms.data.DecisionLog
import com.smashsms.data.DecisionLogDao
import com.smashsms.data.QuarantinedMessage
import com.smashsms.data.RuleManifest
import com.smashsms.data.RuleStat
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RuleManifestTest {

    @Test
    fun buildJsonIncludesSettingsBreakdownsTimestampsPatternsAndRecentDecisionLogs() {
        val secretPhone = "+15550192834"
        val secretRbm = "corner_pharmacy_1234_agent@rbm.goog"
        val secretBusiness = "Tax Service Alerts"
        val secretBody = "Private quarantined message text not in decision logs"
        val debugSender = "+15550101234"
        val debugBody = "Synthetic debug log body with ActBlue and End2End"

        val logs = (1..12).map { index ->
            DecisionLog(
                id = index.toLong(),
                timestamp = 1_700_000_000_000L + index * 1_000L,
                source = if (index % 2 == 0) "Notification (Fallback)" else "SMS",
                sender = "$debugSender-$index",
                body = "$debugBody #$index",
                outcome = if (index % 2 == 0) DecisionLogDao.OUTCOME_BLOCKED else DecisionLogDao.OUTCOME_ALLOWED,
                reason = if (index % 2 == 0) "Political" else "No rule matched",
                usedFallback = index % 2 == 0,
                deletedFromTelephony = index % 2 == 0,
            )
        }

        val json = RuleManifest.buildJson(
            appVersionName = "1.0",
            appVersionCode = 1L,
            builtInRuleNames = listOf("Political", "Opt-Out Prompt"),
            stats = listOf(
                RuleStat(
                    ruleName = "Political",
                    blockedCount = 12,
                    overrideCount = 0,
                    lastUpdatedAt = 1_700_000_000_000L,
                ),
                RuleStat(
                    ruleName = "Opt-Out Prompt",
                    blockedCount = 5,
                    overrideCount = 3,
                    lastUpdatedAt = 1_700_000_060_000L,
                ),
                RuleStat(
                    ruleName = "Keyword: crypto \"drop\"",
                    blockedCount = 4,
                    overrideCount = 1,
                    lastUpdatedAt = 1_700_000_120_000L,
                ),
                RuleStat(
                    ruleName = "Legacy Rule",
                    blockedCount = 2,
                    overrideCount = 0,
                    lastUpdatedAt = 1_700_000_180_000L,
                ),
            ),
            customKeywords = listOf(
                CustomKeyword(id = 1L, keyword = "crypto \"drop\"", isRegex = false, enabled = true),
                CustomKeyword(id = 2L, keyword = """\bsolar\b""", isRegex = true, enabled = false),
            ),
            allowedSendersCount = 3,
            quarantinedMessagesCount = 2,
            blockUnknownImages = true,
            allowVerifiedBusinesses = false,
            allowedSenders = listOf(
                AllowedSender(id = 1L, sender = secretPhone),
                AllowedSender(id = 2L, sender = secretRbm),
                AllowedSender(id = 3L, sender = secretBusiness),
            ),
            allowedKeywords = listOf(
                AllowedKeyword(id = 1L, keyword = "dentist", isRegex = false, enabled = true),
            ),
            quarantinedMessages = listOf(
                QuarantinedMessage(
                    id = 10L,
                    sender = secretPhone,
                    body = secretBody,
                    timestamp = 1_700_000_000_000L,
                    matchedRule = "Political",
                    source = "MMS",
                    deletedFromTelephony = true,
                ),
                QuarantinedMessage(
                    id = 11L,
                    sender = secretPhone,
                    body = secretBody,
                    timestamp = 1_700_000_010_000L,
                    matchedRule = "Opt-Out Prompt",
                    source = "Notification",
                    deletedFromTelephony = false,
                ),
            ),
            exportedAtIso = "2026-11-25T18:00:00Z",
            decisionLogs = logs,
        )

        assertTrue(json.contains("\"schemaVersion\": 3"))
        assertTrue(json.contains("\"exportedAt\": \"2026-11-25T18:00:00Z\""))
        assertTrue(json.contains("\"blockUnknownImages\": true"))
        assertTrue(json.contains("\"allowVerifiedBusinesses\": false"))
        assertTrue(json.contains("\"totalBlocks\": 23"))
        assertTrue(json.contains("\"totalOverrides\": 4"))
        assertTrue(json.contains("\"allowedSendersCount\": 3"))
        assertTrue(json.contains("\"allowedKeywordsCount\": 1"))
        assertTrue(json.contains("\"phoneNumbers\": 1"))
        assertTrue(json.contains("\"rbmAgents\": 1"))
        assertTrue(json.contains("\"namedSenders\": 1"))
        assertTrue(json.contains("\"quarantinedMessagesCount\": 2"))
        assertTrue(json.contains("\"deletedFromTelephonyCount\": 1"))
        assertTrue(json.contains("\"quarantinedBySource\": { \"MMS\": 1, \"Notification\": 1 }"))
        assertTrue(json.contains("\"recentDecisionLogs\": ["))
        assertTrue(json.contains("\"$debugBody #1\""))
        assertTrue(json.contains("\"$debugBody #10\""))
        assertFalse(json.contains("\"$debugBody #11\""))
        assertFalse(json.contains("\"$debugBody #12\""))

        assertFalse(json.contains("\"patterns\""))
        assertFalse(json.contains(secretPhone))
        assertFalse(json.contains(secretRbm))
        assertFalse(json.contains(secretBusiness))
        assertFalse(json.contains(secretBody))
    }
}
