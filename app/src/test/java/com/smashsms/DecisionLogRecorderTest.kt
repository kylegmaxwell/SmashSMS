package com.smashsms

import com.smashsms.data.DecisionLog
import com.smashsms.data.DecisionLogDao
import com.smashsms.data.DecisionLogRecorder
import com.smashsms.filter.MessageFilterEvaluator
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DecisionLogRecorderTest {

    private class FakeDecisionLogDao : DecisionLogDao {
        private var nextId = 1L
        val items = mutableListOf<DecisionLog>()

        override suspend fun insert(log: DecisionLog): Long {
            val id = nextId++
            items += log.copy(id = id)
            return id
        }

        override suspend fun getAll(): List<DecisionLog> {
            return items.sortedWith(compareByDescending<DecisionLog> { it.timestamp }.thenByDescending { it.id })
        }

        override suspend fun getRecent(sinceTimestamp: Long): List<DecisionLog> {
            return getAll().filter { it.timestamp >= sinceTimestamp }
        }

        override suspend fun updateEntry(
            id: Long,
            source: String,
            outcome: String,
            reason: String,
            usedFallback: Boolean,
            deletedFromTelephony: Boolean,
        ) {
            val index = items.indexOfFirst { it.id == id }
            if (index >= 0) {
                items[index] = items[index].copy(
                    source = source,
                    outcome = outcome,
                    reason = reason,
                    usedFallback = usedFallback,
                    deletedFromTelephony = deletedFromTelephony,
                )
            }
        }

        override suspend fun pruneToLatest(maxEntries: Int) {
            val keepIds = getAll().take(maxEntries).map { it.id }.toSet()
            items.removeAll { it.id !in keepIds }
        }

        override suspend fun clearAll() {
            items.clear()
        }
    }

    @Test
    fun shouldRecordSkipsSavedContactsButKeepsOtherOutcomes() {
        val contactAllowed = MessageFilterEvaluator.EvaluationResult.Allowed(
            reason = MessageFilterEvaluator.AllowReason.SAVED_CONTACT,
            detail = MessageFilterEvaluator.AllowReason.SAVED_CONTACT.label,
            resolvedSender = "Friend Name",
            inspectedBody = "Hey!",
            usedTelephonyFallback = false,
        )
        val noRuleAllowed = contactAllowed.copy(
            reason = MessageFilterEvaluator.AllowReason.NO_RULE_MATCHED,
            detail = MessageFilterEvaluator.AllowReason.NO_RULE_MATCHED.label,
        )
        val verifiedBusinessAllowed = contactAllowed.copy(
            reason = MessageFilterEvaluator.AllowReason.VERIFIED_BUSINESS,
            detail = MessageFilterEvaluator.AllowReason.VERIFIED_BUSINESS.label,
        )
        val blocked = MessageFilterEvaluator.EvaluationResult.Blocked(
            matchedRule = "Political",
            resolvedSender = "+15550101234",
            inspectedBody = "Chip in today!",
            usedTelephonyFallback = false,
            hasImage = false,
        )

        assertFalse(DecisionLogRecorder.shouldRecord(contactAllowed))
        assertTrue(DecisionLogRecorder.shouldRecord(noRuleAllowed))
        assertTrue(DecisionLogRecorder.shouldRecord(verifiedBusinessAllowed))
        assertTrue(DecisionLogRecorder.shouldRecord(blocked))
    }

    @Test
    fun capsAtTenEntriesAndDeduplicatesSameMessageAcrossNotificationAndSms() = runBlocking {
        val dao = FakeDecisionLogDao()
        val baseTime = 1_700_000_000_000L

        for (i in 1..12) {
            DecisionLogRecorder.record(
                dao = dao,
                timestamp = baseTime + i * 120_000L,
                source = "Notification",
                sender = "+155501000$i",
                body = "Synthetic message #$i",
                outcome = DecisionLogDao.OUTCOME_ALLOWED,
                reason = "No rule matched",
            )
        }

        val afterTwelve = dao.getAll()
        assertEquals(10, afterTwelve.size)
        assertEquals("Synthetic message #12", afterTwelve.first().body)
        assertEquals("Synthetic message #3", afterTwelve.last().body)

        // Same sender + body within 60s from SmsReceiver updates existing row instead of duplicating.
        DecisionLogRecorder.record(
            dao = dao,
            timestamp = baseTime + 12 * 120_000L + 500L,
            source = "SMS",
            sender = "(555) 010-0012",
            body = "Synthetic message #12",
            outcome = DecisionLogDao.OUTCOME_BLOCKED,
            reason = "Political",
            deletedFromTelephony = true,
        )

        val afterDedup = dao.getAll()
        assertEquals(10, afterDedup.size)
        assertEquals("SMS", afterDedup.first().source)
        assertEquals(DecisionLogDao.OUTCOME_BLOCKED, afterDedup.first().outcome)
        assertEquals("Political", afterDedup.first().reason)
        assertTrue(afterDedup.first().deletedFromTelephony)
    }
}
