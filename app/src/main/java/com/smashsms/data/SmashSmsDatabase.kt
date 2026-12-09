package com.smashsms.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        QuarantinedMessage::class,
        CustomKeyword::class,
        AllowedKeyword::class,
        AllowedSender::class,
        RuleStat::class,
        DecisionLog::class,
    ],
    version = 8,
    exportSchema = false,
)
abstract class SmashSmsDatabase : RoomDatabase() {
    abstract fun quarantinedMessageDao(): QuarantinedMessageDao
    abstract fun customKeywordDao(): CustomKeywordDao
    abstract fun allowedKeywordDao(): AllowedKeywordDao
    abstract fun allowedSenderDao(): AllowedSenderDao
    abstract fun ruleStatDao(): RuleStatDao
    abstract fun decisionLogDao(): DecisionLogDao

    companion object {
        @Volatile
        private var instance: SmashSmsDatabase? = null

        internal val DEFAULT_ALLOW_KEYWORDS = listOf("dentist")

        internal fun seedDefaultAllowKeywordsIfEmpty(db: SupportSQLiteDatabase) {
            val hasAny = db.query("SELECT 1 FROM `allowed_keywords` LIMIT 1").use { it.moveToFirst() }
            if (hasAny) return
            val now = System.currentTimeMillis()
            DEFAULT_ALLOW_KEYWORDS.forEach { keyword ->
                db.execSQL(
                    """
                    INSERT INTO `allowed_keywords` (`keyword`, `isRegex`, `enabled`, `createdAt`)
                    VALUES (?, 0, 1, ?)
                    """.trimIndent(),
                    arrayOf<Any>(keyword, now),
                )
            }
        }

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `custom_keywords` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `keyword` TEXT NOT NULL,
                        `isRegex` INTEGER NOT NULL,
                        `enabled` INTEGER NOT NULL,
                        `createdAt` INTEGER NOT NULL
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `allowed_senders` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `sender` TEXT NOT NULL,
                        `normalizedKey` TEXT NOT NULL,
                        `createdAt` INTEGER NOT NULL
                    )
                    """.trimIndent(),
                )
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `rule_stats` (
                        `ruleName` TEXT NOT NULL,
                        `blockedCount` INTEGER NOT NULL,
                        `overrideCount` INTEGER NOT NULL,
                        `lastUpdatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`ruleName`)
                    )
                    """.trimIndent(),
                )
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `quarantined_messages` ADD COLUMN `mediaPath` TEXT")
                db.execSQL("ALTER TABLE `quarantined_messages` ADD COLUMN `mediaMimeType` TEXT")
                db.execSQL("ALTER TABLE `quarantined_messages` ADD COLUMN `mmsBackupPath` TEXT")
            }
        }

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `allowed_keywords` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `keyword` TEXT NOT NULL,
                        `isRegex` INTEGER NOT NULL,
                        `enabled` INTEGER NOT NULL,
                        `createdAt` INTEGER NOT NULL
                    )
                    """.trimIndent(),
                )
                seedDefaultAllowKeywordsIfEmpty(db)
            }
        }

        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                seedDefaultAllowKeywordsIfEmpty(db)
            }
        }

        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `quarantined_messages` ADD COLUMN `allowed` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `quarantined_messages` ADD COLUMN `restored` INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `decision_logs` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `timestamp` INTEGER NOT NULL,
                        `source` TEXT NOT NULL,
                        `sender` TEXT NOT NULL,
                        `body` TEXT NOT NULL,
                        `outcome` TEXT NOT NULL,
                        `reason` TEXT NOT NULL,
                        `usedFallback` INTEGER NOT NULL,
                        `deletedFromTelephony` INTEGER NOT NULL
                    )
                    """.trimIndent(),
                )
            }
        }

        fun getInstance(context: Context): SmashSmsDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    SmashSmsDatabase::class.java,
                    "smash_sms.db",
                )
                    .addMigrations(
                        MIGRATION_1_2,
                        MIGRATION_2_3,
                        MIGRATION_3_4,
                        MIGRATION_4_5,
                        MIGRATION_5_6,
                        MIGRATION_6_7,
                        MIGRATION_7_8,
                    )
                    .addCallback(
                        object : Callback() {
                            override fun onCreate(db: SupportSQLiteDatabase) {
                                super.onCreate(db)
                                seedDefaultAllowKeywordsIfEmpty(db)
                            }
                        },
                    )
                    .build()
                    .also { instance = it }
            }
        }
    }
}
