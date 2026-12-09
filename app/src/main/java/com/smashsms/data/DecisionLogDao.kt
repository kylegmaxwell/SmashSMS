package com.smashsms.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Transaction

@Dao
interface DecisionLogDao {
    @Insert
    suspend fun insert(log: DecisionLog): Long

    @Query("SELECT * FROM decision_logs ORDER BY timestamp DESC, id DESC")
    suspend fun getAll(): List<DecisionLog>

    @Query("SELECT * FROM decision_logs WHERE timestamp >= :sinceTimestamp ORDER BY timestamp DESC, id DESC")
    suspend fun getRecent(sinceTimestamp: Long): List<DecisionLog>

    @Query(
        "UPDATE decision_logs " +
            "SET source = :source, outcome = :outcome, reason = :reason, " +
            "usedFallback = :usedFallback, deletedFromTelephony = :deletedFromTelephony " +
            "WHERE id = :id",
    )
    suspend fun updateEntry(
        id: Long,
        source: String,
        outcome: String,
        reason: String,
        usedFallback: Boolean,
        deletedFromTelephony: Boolean,
    )

    @Query(
        "DELETE FROM decision_logs WHERE id NOT IN (" +
            "SELECT id FROM decision_logs ORDER BY timestamp DESC, id DESC LIMIT :maxEntries" +
            ")",
    )
    suspend fun pruneToLatest(maxEntries: Int = MAX_ENTRIES)

    @Query("DELETE FROM decision_logs")
    suspend fun clearAll()

    @Transaction
    suspend fun insertAndPrune(log: DecisionLog, maxEntries: Int = MAX_ENTRIES) {
        insert(log)
        pruneToLatest(maxEntries)
    }

    companion object {
        const val MAX_ENTRIES = 10
        const val OUTCOME_BLOCKED = "BLOCKED"
        const val OUTCOME_ALLOWED = "ALLOWED"
    }
}
