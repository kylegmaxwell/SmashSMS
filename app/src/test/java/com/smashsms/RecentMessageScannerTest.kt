package com.smashsms

import com.smashsms.data.AllowedSender
import com.smashsms.data.CustomKeyword
import com.smashsms.data.QuarantinedMessage
import com.smashsms.filter.RecentMessageScanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RecentMessageScannerTest {

    @Test
    fun quarantinesSpamFromUnknownSendersAndSkipsContactsAllowedAndClean() {
        val now = 1_700_000_000_000L
        val candidates = listOf(
            RecentMessageScanner.SmsCandidate(
                id = 1L,
                sender = "+15551110001",
                body = "Chip in now via ActBlue!",
                timestamp = now - 60_000L,
            ),
            RecentMessageScanner.SmsCandidate(
                id = 2L,
                sender = "+15551110002",
                body = "Donate via ActBlue before midnight!",
                timestamp = now - 120_000L,
            ),
            RecentMessageScanner.SmsCandidate(
                id = 3L,
                sender = "(555) 111-0003",
                body = "Urgent match! Reply STOP to end",
                timestamp = now - 180_000L,
            ),
            RecentMessageScanner.SmsCandidate(
                id = 4L,
                sender = "+15551110004",
                body = "Hey, see you at 6pm",
                timestamp = now - 240_000L,
            ),
            RecentMessageScanner.SmsCandidate(
                id = 5L,
                sender = "+15551110005",
                body = "Exclusive crypto giveaway today",
                timestamp = now - 300_000L,
            ),
        )

        val decisions = RecentMessageScanner.planScanDecisions(
            candidates = candidates,
            allowedSenders = listOf(AllowedSender(sender = "+15551110003")),
            customKeywords = listOf(CustomKeyword(keyword = "crypto giveaway")),
            existingQuarantined = emptyList(),
            isContact = { sender -> sender == "+15551110002" },
        )

        assertEquals(2, decisions.size)
        val first = decisions[0] as RecentMessageScanner.ScanDecision.QuarantineNew
        assertEquals(1L, first.candidate.id)
        assertEquals("Political", first.matchedRule)

        val second = decisions[1] as RecentMessageScanner.ScanDecision.QuarantineNew
        assertEquals(5L, second.candidate.id)
        assertEquals("Keyword: crypto giveaway", second.matchedRule)
    }

    @Test
    fun deduplicatesAlreadyDeletedMessagesAndUpgradesNotificationOnlyRows() {
        val now = 1_700_000_000_000L
        val candidates = listOf(
            RecentMessageScanner.SmsCandidate(
                id = 10L,
                sender = "+15552220001",
                body = "FEC deadline tonight! Reply STOP to quit",
                timestamp = now - 10_000L,
            ),
            RecentMessageScanner.SmsCandidate(
                id = 11L,
                sender = "+15552220002",
                body = "400% match before midnight!",
                timestamp = now - 20_000L,
            ),
            RecentMessageScanner.SmsCandidate(
                id = 12L,
                sender = "+15552220003",
                body = "End2End urgent alert",
                timestamp = now - 30_000L,
            ),
            RecentMessageScanner.SmsCandidate(
                id = 13L,
                sender = "555-222-0003",
                body = "End2End urgent alert",
                timestamp = now - 29_000L,
            ),
        )

        val existing = listOf(
            QuarantinedMessage(
                id = 100L,
                sender = "5552220001",
                body = "FEC deadline tonight! Reply STOP to quit",
                timestamp = now - 9_000L,
                matchedRule = "Opt-Out Prompt",
                source = "SMS",
                deletedFromTelephony = true,
            ),
            QuarantinedMessage(
                id = 101L,
                sender = "+15552220002",
                body = "400% match before midnight!",
                timestamp = now - 18_500L,
                matchedRule = "Match Multiplier",
                source = "Notification",
                deletedFromTelephony = false,
            ),
        )

        val decisions = RecentMessageScanner.planScanDecisions(
            candidates = candidates,
            allowedSenders = emptyList(),
            customKeywords = emptyList(),
            existingQuarantined = existing,
            isContact = { false },
        )

        assertEquals(2, decisions.size)
        assertTrue(decisions[0] is RecentMessageScanner.ScanDecision.DeleteExistingOnly)
        val upgrade = decisions[0] as RecentMessageScanner.ScanDecision.DeleteExistingOnly
        assertEquals(11L, upgrade.candidate.id)
        assertEquals(101L, upgrade.existing.id)

        assertTrue(decisions[1] is RecentMessageScanner.ScanDecision.QuarantineNew)
        val newEntry = decisions[1] as RecentMessageScanner.ScanDecision.QuarantineNew
        assertEquals(12L, newEntry.candidate.id)
    }
}
