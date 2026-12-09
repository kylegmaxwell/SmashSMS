package com.smashsms.data

import android.content.Context
import androidx.core.content.edit
import com.smashsms.filter.ContactChecker
import com.smashsms.filter.VerifiedBusinessDetector
import java.time.Instant

object RuleStatsTracker {
    private const val PREFS_NAME = "smash_sms_prefs"
    private const val KEY_APP_VERSION = "rule_stats_app_version"

    @Volatile
    private var syncedVersionKey: String? = null
    private val lock = Any()

    fun currentAppVersionKey(context: Context): String {
        val pkgInfo = context.packageManager.getPackageInfo(context.packageName, 0)
        return "${pkgInfo.longVersionCode}:${pkgInfo.versionName.orEmpty()}"
    }

    suspend fun syncVersionIfNeeded(context: Context, db: SmashSmsDatabase) {
        val appContext = context.applicationContext
        val currentKey = currentAppVersionKey(appContext)
        if (syncedVersionKey == currentKey) return

        val needsReset = synchronized(lock) {
            if (syncedVersionKey == currentKey) {
                false
            } else {
                val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val stored = prefs.getString(KEY_APP_VERSION, null)
                if (stored != currentKey) {
                    true
                } else {
                    syncedVersionKey = currentKey
                    false
                }
            }
        }

        if (needsReset) {
            db.ruleStatDao().clearAll()
            synchronized(lock) {
                val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                prefs.edit { putString(KEY_APP_VERSION, currentKey) }
                syncedVersionKey = currentKey
            }
        }
    }
}

object RuleManifest {
    const val SCHEMA_VERSION = 3

    fun buildJson(
        appVersionName: String,
        appVersionCode: Long,
        builtInRuleNames: List<String>,
        stats: List<RuleStat>,
        customKeywords: List<CustomKeyword>,
        allowedSendersCount: Int,
        quarantinedMessagesCount: Int,
        blockUnknownImages: Boolean = true,
        allowVerifiedBusinesses: Boolean = true,
        allowedSenders: List<AllowedSender> = emptyList(),
        quarantinedMessages: List<QuarantinedMessage> = emptyList(),
        exportedAtIso: String = Instant.now().toString(),
        allowedKeywords: List<AllowedKeyword> = emptyList(),
        decisionLogs: List<DecisionLog> = emptyList(),
    ): String {
        val statsByRule = stats.associateBy { it.ruleName }
        val builtInSet = builtInRuleNames.toSet()
        val customStatKeys = customKeywords.map { "Keyword: ${it.keyword.trim()}" }.toSet()

        val totalBlocks = stats.sumOf { it.blockedCount }
        val totalOverrides = stats.sumOf { it.overrideCount }

        val unmatchedStats = stats.filter { stat ->
            stat.ruleName !in builtInSet && stat.ruleName !in customStatKeys
        }

        var allowedRbmAgents = 0
        var allowedPhoneNumbers = 0
        var allowedNamedSenders = 0
        for (entry in allowedSenders) {
            val value = entry.sender.trim()
            when {
                VerifiedBusinessDetector.isRbmAgentAddress(value) -> allowedRbmAgents++
                ContactChecker.looksLikePhoneNumber(value) -> allowedPhoneNumbers++
                else -> allowedNamedSenders++
            }
        }

        val quarantinedBySource = quarantinedMessages
            .groupingBy { it.source.ifBlank { "Unknown" } }
            .eachCount()
            .toSortedMap()
        val deletedFromTelephonyCount = quarantinedMessages.count { it.deletedFromTelephony }

        val sb = StringBuilder()
        sb.appendLine("{")
        sb.appendLine("  \"schemaVersion\": $SCHEMA_VERSION,")
        sb.appendLine("  \"exportedAt\": ${jsonString(exportedAtIso)},")
        sb.appendLine("  \"appVersion\": ${jsonString(appVersionName)},")
        sb.appendLine("  \"appVersionCode\": $appVersionCode,")
        sb.appendLine("  \"settings\": {")
        sb.appendLine("    \"blockUnknownImages\": $blockUnknownImages,")
        sb.appendLine("    \"allowVerifiedBusinesses\": $allowVerifiedBusinesses")
        sb.appendLine("  },")
        sb.appendLine("  \"summary\": {")
        sb.appendLine("    \"totalBlocks\": $totalBlocks,")
        sb.appendLine("    \"totalOverrides\": $totalOverrides,")
        sb.appendLine("    \"allowedSendersCount\": $allowedSendersCount,")
        sb.appendLine("    \"allowedKeywordsCount\": ${allowedKeywords.size},")
        sb.appendLine("    \"allowedSendersBreakdown\": {")
        sb.appendLine("      \"phoneNumbers\": $allowedPhoneNumbers,")
        sb.appendLine("      \"rbmAgents\": $allowedRbmAgents,")
        sb.appendLine("      \"namedSenders\": $allowedNamedSenders")
        sb.appendLine("    },")
        sb.appendLine("    \"quarantinedMessagesCount\": $quarantinedMessagesCount,")
        sb.appendLine("    \"deletedFromTelephonyCount\": $deletedFromTelephonyCount,")
        sb.appendLine("    \"quarantinedBySource\": {${formatCountMap(quarantinedBySource)}}")
        sb.appendLine("  },")

        sb.appendLine("  \"builtInRules\": [")
        builtInRuleNames.forEachIndexed { index, ruleName ->
            val stat = statsByRule[ruleName]
            val comma = if (index < builtInRuleNames.lastIndex) "," else ""
            sb.appendLine(
                "    { \"name\": ${jsonString(ruleName)}, " +
                    "\"blockedCount\": ${stat?.blockedCount ?: 0}, " +
                    "\"overrideCount\": ${stat?.overrideCount ?: 0}, " +
                    "\"lastTriggeredAt\": ${formatTimestampJson(stat?.lastUpdatedAt)} }$comma",
            )
        }
        sb.appendLine("  ],")

        sb.appendLine("  \"customBlockPatterns\": [")
        customKeywords.forEachIndexed { index, kw ->
            val stat = statsByRule["Keyword: ${kw.keyword.trim()}"]
            val comma = if (index < customKeywords.lastIndex) "," else ""
            sb.appendLine(
                "    { \"keyword\": ${jsonString(kw.keyword)}, " +
                    "\"isRegex\": ${kw.isRegex}, " +
                    "\"enabled\": ${kw.enabled}, " +
                    "\"blockedCount\": ${stat?.blockedCount ?: 0}, " +
                    "\"overrideCount\": ${stat?.overrideCount ?: 0}, " +
                    "\"lastTriggeredAt\": ${formatTimestampJson(stat?.lastUpdatedAt)} }$comma",
            )
        }
        sb.appendLine("  ],")

        sb.appendLine("  \"customAllowPatterns\": [")
        allowedKeywords.forEachIndexed { index, kw ->
            val comma = if (index < allowedKeywords.lastIndex) "," else ""
            sb.appendLine(
                "    { \"keyword\": ${jsonString(kw.keyword)}, " +
                    "\"isRegex\": ${kw.isRegex}, " +
                    "\"enabled\": ${kw.enabled} }$comma",
            )
        }
        sb.appendLine("  ],")

        sb.appendLine("  \"otherRuleStats\": [")
        unmatchedStats.forEachIndexed { index, stat ->
            val comma = if (index < unmatchedStats.lastIndex) "," else ""
            sb.appendLine(
                "    { \"ruleName\": ${jsonString(stat.ruleName)}, " +
                    "\"blockedCount\": ${stat.blockedCount}, " +
                    "\"overrideCount\": ${stat.overrideCount}, " +
                    "\"lastTriggeredAt\": ${formatTimestampJson(stat.lastUpdatedAt)} }$comma",
            )
        }
        sb.appendLine("  ],")

        val recentLogs = decisionLogs.take(DecisionLogDao.MAX_ENTRIES)
        sb.appendLine("  \"recentDecisionLogs\": [")
        recentLogs.forEachIndexed { index, entry ->
            val comma = if (index < recentLogs.lastIndex) "," else ""
            sb.appendLine(
                "    { \"timestamp\": ${formatTimestampJson(entry.timestamp)}, " +
                    "\"source\": ${jsonString(entry.source)}, " +
                    "\"sender\": ${jsonString(entry.sender)}, " +
                    "\"body\": ${jsonString(entry.body)}, " +
                    "\"outcome\": ${jsonString(entry.outcome)}, " +
                    "\"reason\": ${jsonString(entry.reason)}, " +
                    "\"usedFallback\": ${entry.usedFallback}, " +
                    "\"deletedFromTelephony\": ${entry.deletedFromTelephony} }$comma",
            )
        }
        sb.appendLine("  ]")
        sb.append("}")
        return sb.toString()
    }

    private fun formatCountMap(counts: Map<String, Int>): String {
        if (counts.isEmpty()) return ""
        return counts.entries.joinToString(", ", prefix = " ", postfix = " ") { (key, count) ->
            "${jsonString(key)}: $count"
        }
    }

    private fun formatTimestampJson(epochMs: Long?): String {
        return if (epochMs != null && epochMs > 0L) {
            jsonString(Instant.ofEpochMilli(epochMs).toString())
        } else {
            "null"
        }
    }

    private fun jsonString(value: String): String {
        val out = StringBuilder(value.length + 2)
        out.append('"')
        for (ch in value) {
            when (ch) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                else -> {
                    if (ch.code < 0x20) {
                        out.append(String.format("\\u%04x", ch.code))
                    } else {
                        out.append(ch)
                    }
                }
            }
        }
        out.append('"')
        return out.toString()
    }
}
