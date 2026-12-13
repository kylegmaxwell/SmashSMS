package com.smashsms.data

import com.smashsms.filter.MessageFilterEvaluator
import kotlin.math.abs

internal object DecisionLogRecorder {
    private const val DEDUP_WINDOW_MS = 60_000L

    fun shouldRecord(result: MessageFilterEvaluator.EvaluationResult): Boolean {
        return result !is MessageFilterEvaluator.EvaluationResult.Allowed ||
            result.reason != MessageFilterEvaluator.AllowReason.SAVED_CONTACT
    }

    suspend fun record(
        dao: DecisionLogDao,
        timestamp: Long,
        source: String,
        sender: String,
        body: String,
        outcome: String,
        reason: String,
        usedFallback: Boolean = false,
        deletedFromTelephony: Boolean = false,
        maxEntries: Int = DecisionLogDao.MAX_ENTRIES,
    ) {
        val normalizedSender = AllowedSender.normalize(sender)
        val trimmedBody = body.trim()
        val existing = dao.getRecent((timestamp - DEDUP_WINDOW_MS).coerceAtLeast(0L)).firstOrNull {
            val senderMatches = if (normalizedSender.isNotEmpty()) {
                AllowedSender.normalize(it.sender) == normalizedSender
            } else {
                it.sender.trim().equals(sender.trim(), ignoreCase = true)
            }
            senderMatches &&
                it.body.trim() == trimmedBody &&
                abs(it.timestamp - timestamp) <= DEDUP_WINDOW_MS
        }

        if (existing != null) {
            val resolvedOutcome = if (
                existing.outcome == DecisionLogDao.OUTCOME_BLOCKED ||
                outcome == DecisionLogDao.OUTCOME_BLOCKED
            ) {
                DecisionLogDao.OUTCOME_BLOCKED
            } else {
                outcome
            }
            val resolvedReason = if (existing.outcome == DecisionLogDao.OUTCOME_BLOCKED) {
                existing.reason
            } else {
                reason
            }
            val resolvedSource = if (source == "SMS" && existing.source.startsWith("Notification")) {
                "SMS"
            } else {
                existing.source
            }
            dao.updateEntry(
                id = existing.id,
                source = resolvedSource,
                outcome = resolvedOutcome,
                reason = resolvedReason,
                usedFallback = existing.usedFallback || usedFallback,
                deletedFromTelephony = existing.deletedFromTelephony || deletedFromTelephony,
            )
            return
        }

        dao.insertAndPrune(
            log = DecisionLog(
                timestamp = timestamp,
                source = source,
                sender = sender,
                body = body,
                outcome = outcome,
                reason = reason,
                usedFallback = usedFallback,
                deletedFromTelephony = deletedFromTelephony,
            ),
            maxEntries = maxEntries,
        )
    }
}
