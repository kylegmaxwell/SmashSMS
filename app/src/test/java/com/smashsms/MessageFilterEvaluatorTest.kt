package com.smashsms

import com.smashsms.data.AllowedKeyword
import com.smashsms.data.AllowedSender
import com.smashsms.data.CustomKeyword
import com.smashsms.filter.MessageFilterEvaluator
import com.smashsms.filter.SpamDetector
import com.smashsms.filter.TelephonyMessageLookup
import com.smashsms.filter.VerifiedBusinessDetector
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageFilterEvaluatorTest {

    private fun baseConfig(
        allowVerifiedBusinesses: Boolean = true,
        blockUnknownImages: Boolean = true,
        allowedSenders: List<AllowedSender> = emptyList(),
        allowedKeywords: List<AllowedKeyword> = emptyList(),
        customKeywords: List<CustomKeyword> = emptyList(),
        contacts: Set<String> = emptySet(),
    ) = MessageFilterEvaluator.FilterConfig(
        allowVerifiedBusinesses = allowVerifiedBusinesses,
        blockUnknownImages = blockUnknownImages,
        allowedSenders = allowedSenders,
        allowedKeywords = allowedKeywords,
        customKeywords = customKeywords,
        isContact = { num, disp ->
            (num != null && num in contacts) || (disp != null && disp in contacts)
        },
    )

    @Test
    fun truncatedLongNotificationFallsBackToFullTelephonyBodyAndBlocks() = runBlocking {
        val intro = "Synthetic campaign update paragraph without matching keywords. ".repeat(16)
        assertTrue(intro.length > 900)
        val fullMessage = "$intro\nhttps://secure.actblue.com/donate/synthetic-campaign\nEnd2End"
        val truncatedNotification = intro.take(350)

        var fallbackCalled = false
        val result = MessageFilterEvaluator.evaluate(
            input = MessageFilterEvaluator.FilterInput(
                senderNumber = "+15550101234",
                senderDisplay = "(555) 010-1234",
                notificationBody = truncatedNotification,
            ),
            config = baseConfig(),
            fetchTelephonyFallback = {
                fallbackCalled = true
                MessageFilterEvaluator.TelephonyFallbackMatch(
                    messageId = 42L,
                    sender = "+15550101234",
                    body = fullMessage,
                    timestamp = 1_700_000_000_000L,
                    isMms = true,
                )
            },
        )

        assertTrue(fallbackCalled)
        assertTrue(result is MessageFilterEvaluator.EvaluationResult.Blocked)
        val blocked = result as MessageFilterEvaluator.EvaluationResult.Blocked
        assertEquals("Political", blocked.matchedRule)
        assertTrue(blocked.usedTelephonyFallback)
        assertEquals(fullMessage, blocked.inspectedBody)
        assertEquals(42L, blocked.fallbackMatch?.messageId)
    }

    @Test
    fun savedContactsAllowedSendersAndVerifiedBusinessesShortCircuitWithoutFallback() = runBlocking {
        val cases = listOf(
            MessageFilterEvaluator.FilterInput(
                senderNumber = "+15550109999",
                senderDisplay = "Friend Name",
                notificationBody = "Check out actblue",
            ) to baseConfig(contacts = setOf("+15550109999")),
            MessageFilterEvaluator.FilterInput(
                senderNumber = "+15550108888",
                senderDisplay = "(555) 010-8888",
                notificationBody = "Reply STOP to end",
            ) to baseConfig(allowedSenders = listOf(AllowedSender(sender = "+15550108888"))),
            MessageFilterEvaluator.FilterInput(
                senderNumber = null,
                senderDisplay = "Corner Pharmacy",
                notificationBody = "Reply STOP to end",
                mapiConversationKind = VerifiedBusinessDetector.CONVERSATION_KIND_BUSINESS,
            ) to baseConfig(allowVerifiedBusinesses = true),
        )

        for ((input, config) in cases) {
            var fallbackCalled = false
            val result = MessageFilterEvaluator.evaluate(
                input = input,
                config = config,
                fetchTelephonyFallback = {
                    fallbackCalled = true
                    null
                },
            )
            assertFalse("Expected zero-delay short-circuit for ${input.senderDisplay}", fallbackCalled)
            assertTrue(result is MessageFilterEvaluator.EvaluationResult.Allowed)
        }
    }

    @Test
    fun cleanUnknownMessageUsesFallbackAndRecordsNoRuleMatched() = runBlocking {
        val fullBody = "Hey, can you confirm our 3pm meeting tomorrow?"
        var fallbackCalled = false

        val result = MessageFilterEvaluator.evaluate(
            input = MessageFilterEvaluator.FilterInput(
                senderNumber = "+15550107777",
                senderDisplay = "(555) 010-7777",
                notificationBody = "Hey, can you confirm...",
            ),
            config = baseConfig(),
            fetchTelephonyFallback = {
                fallbackCalled = true
                MessageFilterEvaluator.TelephonyFallbackMatch(
                    messageId = 99L,
                    sender = "+15550107777",
                    body = fullBody,
                    timestamp = 1_700_000_000_000L,
                    isMms = false,
                )
            },
        )

        assertTrue(fallbackCalled)
        assertTrue(result is MessageFilterEvaluator.EvaluationResult.Allowed)
        val allowed = result as MessageFilterEvaluator.EvaluationResult.Allowed
        assertEquals(MessageFilterEvaluator.AllowReason.NO_RULE_MATCHED, allowed.reason)
        assertTrue(allowed.usedTelephonyFallback)
        assertEquals(fullBody, allowed.inspectedBody)
    }

    @Test
    fun groupMmsFallbackSuppressesUnknownImageRule() = runBlocking {
        val result = MessageFilterEvaluator.evaluate(
            input = MessageFilterEvaluator.FilterInput(
                senderNumber = "+15550105555",
                senderDisplay = "(555) 010-5555",
                notificationBody = "Look at this photo",
                hasImage = false,
            ),
            config = baseConfig(blockUnknownImages = true),
            fetchTelephonyFallback = {
                MessageFilterEvaluator.TelephonyFallbackMatch(
                    messageId = 77L,
                    sender = "+15550105555",
                    body = "Look at this photo",
                    timestamp = 1_700_000_000_000L,
                    isMms = true,
                    hasImage = true,
                    allowUnknownImageBlock = false,
                )
            },
        )

        assertTrue(result is MessageFilterEvaluator.EvaluationResult.Allowed)
        val allowed = result as MessageFilterEvaluator.EvaluationResult.Allowed
        assertEquals(MessageFilterEvaluator.AllowReason.NO_RULE_MATCHED, allowed.reason)
    }

    @Test
    fun directNotificationSpamMatchBlocksImmediatelyWithoutFallback() = runBlocking {
        var fallbackCalled = false
        val result = MessageFilterEvaluator.evaluate(
            input = MessageFilterEvaluator.FilterInput(
                senderNumber = "+15550104444",
                senderDisplay = "(555) 010-4444",
                notificationBody = "Please take our quick survey",
            ),
            config = baseConfig(),
            fetchTelephonyFallback = {
                fallbackCalled = true
                null
            },
        )

        assertFalse(fallbackCalled)
        assertTrue(result is MessageFilterEvaluator.EvaluationResult.Blocked)
        assertEquals("Survey", (result as MessageFilterEvaluator.EvaluationResult.Blocked).matchedRule)
    }

    @Test
    fun allowedKeywordInFallbackPreventsBlock() = runBlocking {
        val result = MessageFilterEvaluator.evaluate(
            input = MessageFilterEvaluator.FilterInput(
                senderNumber = "+15550103333",
                senderDisplay = "Corner Dental",
                notificationBody = "Appointment update",
            ),
            config = baseConfig(
                allowedKeywords = listOf(AllowedKeyword(keyword = "dentist", enabled = true)),
                customKeywords = listOf(CustomKeyword(keyword = "survey", enabled = true)),
            ),
            fetchTelephonyFallback = {
                MessageFilterEvaluator.TelephonyFallbackMatch(
                    messageId = 88L,
                    sender = "+15550103333",
                    body = "Your dentist visit survey: Reply STOP to end.",
                    timestamp = 1_700_000_000_000L,
                    isMms = false,
                )
            },
        )

        assertTrue(result is MessageFilterEvaluator.EvaluationResult.Allowed)
        assertEquals(
            MessageFilterEvaluator.AllowReason.ALLOWED_KEYWORD,
            (result as MessageFilterEvaluator.EvaluationResult.Allowed).reason,
        )
    }

    @Test
    fun selectLatestCandidatePrefersMatchingNotificationPrefixOverOlderMessage() {
        val older = TelephonyMessageLookup.TelephonyCandidate(
            id = 1L,
            sender = "+15550102222",
            body = "Earlier message from same sender",
            timestamp = 1_700_000_010_000L,
            isMms = false,
        )
        val matching = TelephonyMessageLookup.TelephonyCandidate(
            id = 2L,
            sender = "(555) 010-2222",
            body = "Synthetic long opening line that matches notification\nhttps://secure.actblue.com/donate/test",
            timestamp = 1_700_000_005_000L,
            isMms = true,
        )

        val selected = TelephonyMessageLookup.selectLatestCandidateForSender(
            candidates = listOf(older, matching),
            senderNumber = "+15550102222",
            senderDisplay = "(555) 010-2222",
            notificationBody = "Synthetic long opening line...",
        )

        assertEquals(2L, selected?.id)
        assertEquals(SpamDetector.RULE_UNKNOWN_IMAGE, "Unknown Image")
    }
}
