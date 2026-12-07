package com.smashsms.filter

import com.smashsms.data.AllowedKeyword
import com.smashsms.data.CustomKeyword
import java.util.regex.PatternSyntaxException

object SpamDetector {

    data class SpamRule(
        val name: String,
        val regexes: List<Regex>,
    ) {
        constructor(name: String, regex: Regex) : this(name, listOf(regex))
    }

    data class SpamMatch(
        val isSpam: Boolean,
        val matchedRule: String? = null,
    )

    const val RULE_UNKNOWN_IMAGE = "Unknown Image"

    private val rules: List<SpamRule> = listOf(
        SpamRule(
            "Political",
            listOf(
                Regex("""actblue|\b[a-z0-9-]+pac\.(?:com|org|net)/\S+""", RegexOption.IGNORE_CASE),
                Regex("""\bPAC\b"""),
            ),
        ),
        SpamRule(
            "Opt-Out Prompt",
            Regex(
                """\b(?:end\s*2\s*end|stop\s*2\s*end|stop\s+to\s+end|(?:(?:reply|txt|text)\s+)?(?:stop\s+to\s+(?:opt[\s-]*out|quit|cancel|unsubscribe|end)|end\s+to\s+(?:opt[\s-]*out|quit|cancel|unsubscribe))|(?:reply|txt|text)\s+(?:stop|end))\b""",
                RegexOption.IGNORE_CASE,
            ),
        ),
        SpamRule(
            "Fundraising",
            Regex(
                """\b(?:chip\s+in|(?:\d{2,4}%|\d+x)\s*match|fec\s+deadline|end[-\s]+of[-\s]+quarter|mid[-\s]+month\s+deadline|urgent\s+match|triple\s+match|quadruple\s+match|grassroots\s+donors|donate\s+any\s+amount|make\s+a\s+donation|asking\s+for\s+\$\d+)\b""",
                RegexOption.IGNORE_CASE,
            ),
        ),
        SpamRule(
            "Real Estate",
            Regex(
                """\b(?:working\s+with\s+realtors?|plans\s+(?:of|to)\s+(?:moving|move|selling|sell)|(?:buy|buying|purchase|purchasing|sell|selling)\s+your\s+(?:home|house|property)|(?:all[-\s]+)?cash\s+(?:offer|buyers?)|off[-\s]+market\s+(?:homes?|houses?|propert(?:y|ies)|offers?|buyers?))\b""",
                RegexOption.IGNORE_CASE,
            ),
        ),
        SpamRule(
            "Survey",
            Regex(
                """\b(?:survey|poll)\b""",
                RegexOption.IGNORE_CASE,
            ),
        ),
    )

    fun builtInRuleNames(): List<String> = rules.map { it.name }

    fun isValidRegex(pattern: String): Boolean {
        return try {
            Regex(pattern, RegexOption.IGNORE_CASE)
            true
        } catch (_: PatternSyntaxException) {
            false
        }
    }

    fun matchesAllowedKeyword(
        text: String?,
        allowedKeywords: List<AllowedKeyword>,
    ): Boolean {
        if (text.isNullOrBlank() || allowedKeywords.isEmpty()) return false
        for (allow in allowedKeywords) {
            if (!allow.enabled) continue
            val term = allow.keyword.trim()
            if (term.isEmpty()) continue
            val matched = if (allow.isRegex) {
                try {
                    Regex(term, RegexOption.IGNORE_CASE).containsMatchIn(text)
                } catch (_: PatternSyntaxException) {
                    false
                }
            } else {
                text.contains(term, ignoreCase = true)
            }
            if (matched) return true
        }
        return false
    }

    fun isAllowedByKeyword(
        body: String?,
        sender: String?,
        allowedKeywords: List<AllowedKeyword>,
    ): Boolean {
        if (allowedKeywords.isEmpty()) return false
        if (matchesAllowedKeyword(body, allowedKeywords)) return true
        val trimmedSender = sender?.trim().orEmpty()
        if (trimmedSender.isNotEmpty() && !ContactChecker.looksLikePhoneNumber(trimmedSender)) {
            return matchesAllowedKeyword(trimmedSender, allowedKeywords)
        }
        return false
    }

    fun detect(
        text: String?,
        customKeywords: List<CustomKeyword> = emptyList(),
        allowedKeywords: List<AllowedKeyword> = emptyList(),
    ): SpamMatch {
        if (text.isNullOrBlank()) return SpamMatch(isSpam = false)

        if (matchesAllowedKeyword(text, allowedKeywords)) {
            return SpamMatch(isSpam = false)
        }

        for (custom in customKeywords) {
            if (!custom.enabled) continue
            val term = custom.keyword.trim()
            if (term.isEmpty()) continue
            val matched = if (custom.isRegex) {
                try {
                    Regex(term, RegexOption.IGNORE_CASE).containsMatchIn(text)
                } catch (_: PatternSyntaxException) {
                    false
                }
            } else {
                text.contains(term, ignoreCase = true)
            }
            if (matched) {
                return SpamMatch(isSpam = true, matchedRule = "Keyword: $term")
            }
        }

        for (rule in rules) {
            if (rule.regexes.any { it.containsMatchIn(text) }) {
                return SpamMatch(isSpam = true, matchedRule = rule.name)
            }
        }
        return SpamMatch(isSpam = false)
    }

    fun isPoliticalSpam(text: String?): Boolean = detect(text).isSpam
}
