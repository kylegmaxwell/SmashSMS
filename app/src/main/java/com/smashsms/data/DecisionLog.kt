package com.smashsms.data

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "decision_logs")
data class DecisionLog(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val timestamp: Long,
    val source: String,
    val sender: String,
    val body: String,
    val outcome: String,
    val reason: String,
    val usedFallback: Boolean = false,
    val deletedFromTelephony: Boolean = false,
)
