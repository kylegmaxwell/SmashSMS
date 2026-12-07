package com.smashsms

import com.smashsms.data.AllowedKeyword
import com.smashsms.data.AllowedSender
import com.smashsms.data.CustomKeyword
import com.smashsms.data.QuarantinedMessage
import com.smashsms.data.RuleManifest
import com.smashsms.data.RuleStat
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RuleManifestTest {

    @Test
    fun buildJsonIncludesSettingsBreakdownsTimestampsPatternsAndExcludesPii() {
        val secretPhone = "+15550192834"
        val secretRbm = "corner_pharmacy_1234_agent@rbm.goog"
        val secretBusiness = "Tax Service Alerts"
        val secretBody = "Private message text that must never appear"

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
        )

        assertTrue(json.contains("\"schemaVersion\": 2"))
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
        assertTrue(
            json.contains(
                "{ \"name\": \"Political\", \"blockedCount\": 12, \"overrideCount\": 0, " +
                    "\"lastTriggeredAt\": \"2023-11-14T22:13:20Z\" }",
            ),
        )
        assertTrue(
            json.contains(
                "{ \"name\": \"Opt-Out Prompt\", \"blockedCount\": 5, \"overrideCount\": 3, " +
                    "\"lastTriggeredAt\": \"2023-11-14T22:14:20Z\" }",
            ),
        )
        assertTrue(
            json.contains(
                "{ \"keyword\": \"crypto \\\"drop\\\"\", \"isRegex\": false, \"enabled\": true, " +
                    "\"blockedCount\": 4, \"overrideCount\": 1, \"lastTriggeredAt\": \"2023-11-14T22:15:20Z\" }",
            ),
        )
        assertTrue(
            json.contains(
                "{ \"keyword\": \"\\\\bsolar\\\\b\", \"isRegex\": true, \"enabled\": false, " +
                    "\"blockedCount\": 0, \"overrideCount\": 0, \"lastTriggeredAt\": null }",
            ),
        )
        assertTrue(
            json.contains(
                "{ \"keyword\": \"dentist\", \"isRegex\": false, \"enabled\": true }",
            ),
        )
        assertTrue(
            json.contains(
                "{ \"ruleName\": \"Legacy Rule\", \"blockedCount\": 2, \"overrideCount\": 0, " +
                    "\"lastTriggeredAt\": \"2023-11-14T22:16:20Z\" }",
            ),
        )

        assertFalse(json.contains("\"patterns\""))
        assertFalse(json.contains(secretPhone))
        assertFalse(json.contains(secretRbm))
        assertFalse(json.contains(secretBusiness))
        assertFalse(json.contains(secretBody))
    }
}
