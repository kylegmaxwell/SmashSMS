package com.smashsms

import com.smashsms.data.AllowedKeyword
import com.smashsms.data.AllowedSender
import com.smashsms.data.CustomKeyword
import com.smashsms.filter.SpamDetector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpamDetectorTest {

    @Test
    fun detectsPoliticalFundraisingAndOptOutPatterns() {
        val spamSamples = listOf(
            "Donate today at https://secure.actblue.com/donate/example",
            "Urgent alert! Reply STOP to end.",
            "Text STOP2END to opt out.",
            "Can you chip in \$5 before midnight?",
            "UNLOCK YOUR 400% MATCH BEFORE MIDNIGHT!",
            "FEC deadline is tonight at 11:59 PM.",
            "Reply STOP to quit.",
            "Urgent alert! Take a look >> example-campaign.org/l/abc123 End2End",
            "Just voted! Share this: examplepac.com/l/def456 End2End",
            "Will you donate now? https://charity-example.org/xyz789 Example Org Stop To End",
            "Take our survey here: https://survey-example.co/sample123 Thanks! STOP to quit",
            "A new role matching your preferences is available. Reply STOP to opt out.",
            "Example Org has grassroots donors like you & a 2x match! > example-dems.org/l/ghi789 End2End",
            "I'm working with realtors in Springfield and there are buyers actively looking... do you have any plans of moving in the next 12 months?",
            "Link without footer: https://sample-pac.com/l/jkl012",
            "Check out this message Stop=End",
            "Help us flip the Senate this November!",
            "Join Senator Smith at tomorrow's town hall.",
        )

        for (sample in spamSamples) {
            assertTrue("Expected spam match for: $sample", SpamDetector.isPoliticalSpam(sample))
        }
    }

    @Test
    fun allowsNormalMessages() {
        val hamSamples = listOf(
            "Hey, are we still on for dinner at 6?",
            "Your verification code is 482910.",
            "Please stop by the grocery store on your way home.",
            "Running 10 minutes late!",
            "We support end to end encryption.",
            "Did you talk to your realtor about the inspection?",
            "Want to play pac-man or visit the pacific coast?",
            "Support the campaign on WinRed right now!",
            "Link from ngpvan.com/xyz",
            "See you this weekend!",
            "Thanks my friend!",
            "Please send it soon!",
        )

        for (sample in hamSamples) {
            assertFalse("Expected non-spam for: $sample", SpamDetector.isPoliticalSpam(sample))
        }
        assertFalse(SpamDetector.isPoliticalSpam(null))
        assertFalse(SpamDetector.isPoliticalSpam("   "))
    }

    @Test
    fun detectReturnsMatchedRuleName() {
        val match = SpamDetector.detect("Donate via ActBlue before the FEC deadline")
        assertTrue(match.isSpam)
        assertEquals("Political", match.matchedRule)
    }

    @Test
    fun politicalVariantsAllMapToSinglePoliticalRule() {
        val politicalSamples = listOf(
            "Donate today at https://secure.actblue.com/donate/example",
            "Just voted! Share this: examplepac.com/l/def456",
            "Link without footer: https://sample-pac.com/l/jkl012",
            "Asking for \$5 for EXAMPLE PAC today.",
            "Important update from the Senate race.",
            "Meet Senator Jane Doe this Friday.",
            "Two senators signed the letter.",
        )
        for (sample in politicalSamples) {
            val match = SpamDetector.detect(sample)
            assertTrue("Expected political match for: $sample", match.isSpam)
            assertEquals("Political", match.matchedRule)
        }
        assertFalse(SpamDetector.builtInRuleNames().contains("ActBlue"))
        assertFalse(SpamDetector.builtInRuleNames().contains("PAC Shortlink"))
    }

    @Test
    fun optOutVariantsAllMapToSingleOptOutPromptRule() {
        val optOutSamples = listOf(
            "Urgent alert! End2End",
            "Text STOP2END to opt out.",
            "Example Org Stop To End",
            "Example Org Stop=End",
            "Example Org End=Stop",
            "Example Org Stop to stop",
            "Reply STOP to quit.",
            "Text STOP to unsubscribe",
            "Reply STOP to cancel",
            "Txt END",
        )
        for (sample in optOutSamples) {
            val match = SpamDetector.detect(sample)
            assertTrue("Expected opt-out match for: $sample", match.isSpam)
            assertEquals("Opt-Out Prompt", match.matchedRule)
        }
        assertFalse(SpamDetector.builtInRuleNames().contains("End2End"))
        assertFalse(SpamDetector.builtInRuleNames().contains("Stop2End"))
        assertFalse(SpamDetector.builtInRuleNames().contains("Stop to End"))
        assertFalse(SpamDetector.builtInRuleNames().contains("Reply STOP/END"))
    }

    @Test
    fun fundraisingVariantsAllMapToSingleFundraisingRule() {
        val fundraisingSamples = listOf(
            "Can you chip in \$5 before midnight?",
            "UNLOCK YOUR 400% MATCH BEFORE MIDNIGHT!",
            "2x match available now",
            "FEC deadline is tonight at 11:59 PM.",
            "End-of-quarter goal tonight",
            "Mid-month deadline approaching",
            "Urgent match for grassroots donors",
            "Triple match or quadruple match",
            "Please donate any amount today",
            "Please make a donation of \$5 today",
            "We are asking for \$10 before midnight",
        )
        for (sample in fundraisingSamples) {
            val match = SpamDetector.detect(sample)
            assertTrue("Expected fundraising match for: $sample", match.isSpam)
            assertEquals("Fundraising", match.matchedRule)
        }
        assertFalse(SpamDetector.builtInRuleNames().contains("Chip In"))
        assertFalse(SpamDetector.builtInRuleNames().contains("Match Multiplier"))
        assertFalse(SpamDetector.builtInRuleNames().contains("FEC Deadline"))
        assertFalse(SpamDetector.builtInRuleNames().contains("Fundraising Deadline"))
    }

    @Test
    fun realEstateVariantsAllMapToRealEstateRule() {
        val realEstateSamples = listOf(
            "I'm working with realtors in Springfield and there are buyers looking.",
            "Do you have any plans to sell this year?",
            "Any plans of moving soon?",
            "Interested in selling your house as-is?",
            "We have cash buyers ready to purchase your property.",
            "Looking for an all-cash offer on your home?",
            "Buying off-market properties in your area.",
        )
        for (sample in realEstateSamples) {
            val match = SpamDetector.detect(sample)
            assertTrue("Expected real estate match for: $sample", match.isSpam)
            assertEquals("Real Estate", match.matchedRule)
        }
        assertFalse(SpamDetector.builtInRuleNames().contains("Realtor Cold Text"))
    }

    @Test
    fun detectMatchesEnabledCustomKeywordsAndSkipsDisabledOnes() {
        val keywords = listOf(
            CustomKeyword(id = 1, keyword = "crypto giveaway", isRegex = false, enabled = true),
            CustomKeyword(id = 2, keyword = "lunch", isRegex = false, enabled = false),
            CustomKeyword(id = 3, keyword = """\bfree\s+solar\b""", isRegex = true, enabled = true),
            CustomKeyword(id = 4, keyword = "[invalid(", isRegex = true, enabled = true),
        )

        val phraseMatch = SpamDetector.detect("Claim your CRYPTO GIVEAWAY now", keywords)
        assertTrue(phraseMatch.isSpam)
        assertEquals("Keyword: crypto giveaway", phraseMatch.matchedRule)

        val regexMatch = SpamDetector.detect("Get FREE   SOLAR panels installed", keywords)
        assertTrue(regexMatch.isSpam)
        assertEquals("""Keyword: \bfree\s+solar\b""", regexMatch.matchedRule)

        val disabledMatch = SpamDetector.detect("Hey, lunch at 12:30?", keywords)
        assertFalse(disabledMatch.isSpam)
    }

    @Test
    fun detectAllowsMatchingAllowKeywordsBeforeCustomAndBuiltInBlockRules() {
        val blockKeywords = listOf(
            CustomKeyword(id = 1, keyword = "poll", isRegex = false, enabled = true),
            CustomKeyword(id = 2, keyword = "survey", isRegex = false, enabled = true),
        )
        val allowKeywords = listOf(
            AllowedKeyword(id = 1, keyword = "dentist", isRegex = false, enabled = true),
            AllowedKeyword(id = 2, keyword = "disabled-allow", isRegex = false, enabled = false),
            AllowedKeyword(id = 3, keyword = """\bappointment\s+reminder\b""", isRegex = true, enabled = true),
            AllowedKeyword(id = 4, keyword = "[invalid(", isRegex = true, enabled = true),
        )

        val dentistMsg = "Corner Dentist: Please complete our quick survey. Reply STOP to end."
        val allowedMatch = SpamDetector.detect(dentistMsg, blockKeywords, allowKeywords)
        assertFalse(allowedMatch.isSpam)

        val regexAllowed = SpamDetector.detect(
            "Appointment reminder: take our poll. Reply STOP to opt out.",
            blockKeywords,
            allowKeywords,
        )
        assertFalse(regexAllowed.isSpam)

        val disabledNotAllowed = SpamDetector.detect(
            "disabled-allow: take our survey! Reply STOP to end.",
            blockKeywords,
            allowKeywords,
        )
        assertTrue(disabledNotAllowed.isSpam)
        assertEquals("Keyword: survey", disabledNotAllowed.matchedRule)
    }

    @Test
    fun isAllowedByKeywordMatchesNonNumericSenderDisplayButNotPhoneDigits() {
        val allowKeywords = listOf(
            AllowedKeyword(id = 1, keyword = "dental", isRegex = false, enabled = true),
            AllowedKeyword(id = 2, keyword = "555", isRegex = false, enabled = true),
        )

        assertTrue(
            SpamDetector.isAllowedByKeyword(
                body = "Your visit is confirmed. Reply STOP to end.",
                sender = "Corner Dental",
                allowedKeywords = allowKeywords,
            ),
        )
        assertFalse(
            SpamDetector.isAllowedByKeyword(
                body = "Reply STOP to end.",
                sender = "+15550101234",
                allowedKeywords = allowKeywords,
            ),
        )
    }

    @Test
    fun allowedSenderNormalizesPhoneNumbersAcrossFormats() {
        val allowed = AllowedSender(sender = "+15550192834")
        assertTrue(allowed.matches("(555) 019-2834"))
        assertTrue(allowed.matches("555-019-2834"))
        assertTrue(allowed.matches("+1 555 019 2834"))
        assertFalse(allowed.matches("+15550199999"))
    }

    @Test
    fun surveyRuleMatchesSurveyAndPollWords() {
        assertTrue(SpamDetector.builtInRuleNames().contains("Survey"))

        val surveySamples = listOf(
            "Please take our quick survey.",
            "Can you answer a 1-question poll?",
            "SURVEY link enclosed",
            "Vote in this Poll today",
        )
        for (sample in surveySamples) {
            val match = SpamDetector.detect(sample)
            assertTrue("Expected Survey match for: $sample", match.isSpam)
            assertEquals("Survey", match.matchedRule)
        }

        val nonMatches = listOf(
            "Watch out for tree pollen today.",
            "Meet me at Apollo theater.",
        )
        for (sample in nonMatches) {
            assertFalse("Expected non-spam for: $sample", SpamDetector.detect(sample).isSpam)
        }

        val allowKeywords = listOf(AllowedKeyword(id = 1, keyword = "dentist"))
        assertFalse(
            SpamDetector.detect(
                text = "Corner Dentist: Please complete our quick survey.",
                allowedKeywords = allowKeywords,
            ).isSpam,
        )
    }

    @Test
    fun defaultAllowKeywordsContainsOnlyDentist() {
        assertEquals(listOf("dentist"), com.smashsms.data.SmashSmsDatabase.DEFAULT_ALLOW_KEYWORDS)
    }
}
