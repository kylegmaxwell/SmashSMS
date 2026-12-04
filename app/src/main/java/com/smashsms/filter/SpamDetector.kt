package com.smashsms.filter

import com.smashsms.data.CustomKeyword
import java.util.regex.PatternSyntaxException

object SpamDetector {

    data class SpamRule(
        val name: String,
        val regex: Regex,
    )

    data class SpamMatch(
        val isSpam: Boolean,
        val matchedRule: String? = null,
    )

    const val RULE_UNKNOWN_IMAGE = "Unknown Image"

    private val rules: List<SpamRule> = listOf(
        SpamRule("ActBlue", Regex("actblue", RegexOption.IGNORE_CASE)),
        SpamRule(
            "Opt-Out Prompt",
            Regex(
                """\b(?:end\s*2\s*end|stop\s*2\s*end|stop\s+to\s+end|(?:(?:reply|txt|text)\s+)?(?:stop\s+to\s+(?:opt[\s-]*out|quit|cancel|unsubscribe|end)|end\s+to\s+(?:opt[\s-]*out|quit|cancel|unsubscribe))|(?:reply|txt|text)\s+(?:stop|end))\b""",
                RegexOption.IGNORE_CASE,
            ),
        ),
        SpamRule("Chip In", Regex("""\bchip\s+in\b""", RegexOption.IGNORE_CASE)),
        SpamRule("Match Multiplier", Regex("""\b(?:\d{2,4}%|\d+x)\s*match\b""", RegexOption.IGNORE_CASE)),
        SpamRule("FEC Deadline", Regex("""\bfec\s+deadline\b""", RegexOption.IGNORE_CASE)),
        SpamRule(
            "Fundraising Deadline",
            Regex(
                """\b(end[-\s]+of[-\s]+quarter|mid[-\s]+month\s+deadline|urgent\s+match|triple\s+match|quadruple\s+match|grassroots\s+donors|donate\s+any\s+amount)\b""",
                RegexOption.IGNORE_CASE,
            ),
        ),
        SpamRule(
            "PAC Shortlink",
            Regex("""\b[a-z0-9-]+pac\.(?:com|org|net)/\S+""", RegexOption.IGNORE_CASE),
        ),
        SpamRule(
            "Realtor Cold Text",
            Regex(
                """\bworking\s+with\s+realtors\b|\bplans\s+of\s+(?:moving|selling)\b""",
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

    fun detect(
        text: String?,
        customKeywords: List<CustomKeyword> = emptyList(),
    ): SpamMatch {
        if (text.isNullOrBlank()) return SpamMatch(isSpam = false)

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
            if (rule.regex.containsMatchIn(text)) {
                return SpamMatch(isSpam = true, matchedRule = rule.name)
            }
        }
        return SpamMatch(isSpam = false)
    }

    fun isPoliticalSpam(text: String?): Boolean = detect(text).isSpam
}
