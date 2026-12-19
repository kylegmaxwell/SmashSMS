package com.smashsms.filter

import com.smashsms.data.AllowedKeyword
import com.smashsms.data.CustomKeyword
import java.util.regex.PatternSyntaxException

object SpamDetector {

    data class SpamRule(
        val name: String,
        val matcher: (String) -> Boolean,
    ) {
        constructor(name: String, regexes: List<Regex>) : this(
            name = name,
            matcher = { text -> regexes.any { it.containsMatchIn(text) } },
        )

        constructor(name: String, regex: Regex) : this(name, listOf(regex))
    }

    data class SpamMatch(
        val isSpam: Boolean,
        val matchedRule: String? = null,
    )

    const val RULE_UNKNOWN_IMAGE = "Unknown Image"
    private const val OPT_OUT_TAIL_LENGTH = 12

    private val optOutWordRegex = Regex(
        """(?<![a-z])(?:stop|end|quit|cancel|opt[\s-]*out|unsubscribe)(?![a-z])""",
        RegexOption.IGNORE_CASE,
    )

    private fun hasOptOutWordInTail(text: String): Boolean {
        val trimmed = text.trimEnd()
        if (trimmed.isEmpty()) return false
        val tailStart = (trimmed.length - OPT_OUT_TAIL_LENGTH).coerceAtLeast(0)
        return optOutWordRegex.findAll(trimmed).any { it.range.first >= tailStart }
    }

    private val rules: List<SpamRule> = listOf(
        SpamRule(
            "Political",
            listOf(
                Regex("""actblue|\b[a-z0-9-]+pac\.(?:com|org|net)/\S+""", RegexOption.IGNORE_CASE),
                Regex("""\bPAC\b"""),
                Regex("""\b(?:senate|senators?)\b""", RegexOption.IGNORE_CASE),
            ),
        ),
        SpamRule(
            "Opt-Out Prompt",
            ::hasOptOutWordInTail,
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
            if (rule.matcher(text)) {
                return SpamMatch(isSpam = true, matchedRule = rule.name)
            }
        }
        return SpamMatch(isSpam = false)
    }

    fun isPoliticalSpam(text: String?): Boolean = detect(text).isSpam
}
