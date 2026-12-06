package com.smashsms

import com.smashsms.receiver.SmsReceiver
import org.junit.Assert.assertEquals
import org.junit.Test

class SmsReceiverTest {

    @Test
    fun selectMatchingSmsIdsDeletesOnlyNewMatchingMessageAndPreservesOlderMessagesFromSameSender() {
        val now = 1_700_000_000_000L
        val rows = listOf(
            SmsReceiver.TelephonySmsRow(
                id = 101L,
                sender = "+15550101234",
                body = "Hey, are you free later?",
                timestamp = now - 3_600_000L, // 1 hour earlier
            ),
            SmsReceiver.TelephonySmsRow(
                id = 102L,
                sender = "555-010-1234",
                body = "URGENT: Chip in via ActBlue before midnight!",
                timestamp = now - 86_400_000L, // identical body from yesterday
            ),
            SmsReceiver.TelephonySmsRow(
                id = 103L,
                sender = "(555) 010-1234",
                body = "URGENT: Chip in via ActBlue before midnight!",
                timestamp = now + 1_200L, // newly persisted row
            ),
            SmsReceiver.TelephonySmsRow(
                id = 104L,
                sender = "+15550109999",
                body = "URGENT: Chip in via ActBlue before midnight!",
                timestamp = now + 1_200L, // different sender
            ),
        )

        val matchedIds = SmsReceiver.selectMatchingSmsIds(
            rows = rows,
            targetSender = "+15550101234",
            targetBody = "URGENT: Chip in via ActBlue before midnight!",
            targetTimestampMs = now,
        )

        assertEquals(listOf(103L), matchedIds)
    }
}
