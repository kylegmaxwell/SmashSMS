package com.smashsms

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.smashsms.data.AllowedKeyword
import com.smashsms.data.AllowedKeywordDao
import com.smashsms.data.AllowedSender
import com.smashsms.data.AllowedSenderDao
import com.smashsms.data.CustomKeyword
import com.smashsms.data.CustomKeywordDao
import com.smashsms.data.DecisionLog
import com.smashsms.data.DecisionLogDao
import com.smashsms.data.QuarantinedMessage
import com.smashsms.data.QuarantinedMessageDao
import com.smashsms.data.RuleStatDao
import com.smashsms.data.SmashSmsDatabase
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SmashSmsDatabaseTest {

    private lateinit var db: SmashSmsDatabase
    private lateinit var dao: QuarantinedMessageDao
    private lateinit var keywordDao: CustomKeywordDao
    private lateinit var allowedKeywordDao: AllowedKeywordDao
    private lateinit var allowedDao: AllowedSenderDao
    private lateinit var ruleStatDao: RuleStatDao
    private lateinit var decisionLogDao: DecisionLogDao

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, SmashSmsDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.quarantinedMessageDao()
        keywordDao = db.customKeywordDao()
        allowedKeywordDao = db.allowedKeywordDao()
        allowedDao = db.allowedSenderDao()
        ruleStatDao = db.ruleStatDao()
        decisionLogDao = db.decisionLogDao()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun insertObserveDeduplicateAndClear() = runBlocking {
        val older = QuarantinedMessage(
            sender = "+15550001111",
            body = "Chip in via ActBlue",
            timestamp = 1_000L,
            matchedRule = "ActBlue",
            source = "SMS",
            deletedFromTelephony = true,
        )
        val newer = QuarantinedMessage(
            sender = "+15550002222",
            body = "Reply STOP to end",
            timestamp = 20_000L,
            matchedRule = "Stop to End",
            source = "Notification",
            deletedFromTelephony = false,
        )

        dao.insert(older)
        dao.insert(newer)

        val all = dao.observeAll().first()
        assertEquals(2, all.size)
        assertEquals("+15550002222", all[0].sender)
        assertEquals("+15550001111", all[1].sender)

        assertTrue(dao.existsRecent("+15550002222", "Reply STOP to end", sinceTimestamp = 10_000L))
        assertFalse(dao.existsRecent("+15550001111", "Chip in via ActBlue", sinceTimestamp = 10_000L))

        dao.deleteById(all[0].id)
        assertEquals(1, dao.observeAll().first().size)

        dao.clearAll()
        assertTrue(dao.observeAll().first().isEmpty())
    }

    @Test
    fun updateDeliveryStatusPersistsMmsMediaMetadata() = runBlocking {
        val initial = QuarantinedMessage(
            sender = "+15550103333",
            body = "[Image attachment]",
            timestamp = 30_000L,
            matchedRule = "Unknown Image",
            source = "Notification",
            deletedFromTelephony = false,
        )
        dao.insert(initial)
        val inserted = dao.observeAll().first().single()

        dao.updateDeliveryStatus(
            id = inserted.id,
            sender = "+15550103333",
            source = "MMS",
            deletedFromTelephony = true,
            mediaPath = "/data/user/0/com.smashsms/files/quarantined_media/mms_1_1000/part_0.jpg",
            mediaMimeType = "image/jpeg",
            mmsBackupPath = "/data/user/0/com.smashsms/files/quarantined_media/mms_1_1000",
        )

        val updated = dao.observeAll().first().single()
        assertEquals("MMS", updated.source)
        assertTrue(updated.deletedFromTelephony)
        assertEquals("/data/user/0/com.smashsms/files/quarantined_media/mms_1_1000/part_0.jpg", updated.mediaPath)
        assertEquals("image/jpeg", updated.mediaMimeType)
        assertEquals("/data/user/0/com.smashsms/files/quarantined_media/mms_1_1000", updated.mmsBackupPath)
    }

    @Test
    fun customKeywordsAndAllowedSendersCrud() = runBlocking {
        val kwId = keywordDao.insert(CustomKeyword(keyword = "crypto giveaway"))
        assertEquals(1, keywordDao.getEnabled().size)

        keywordDao.setEnabled(kwId, false)
        assertTrue(keywordDao.getEnabled().isEmpty())

        keywordDao.deleteById(kwId)
        assertTrue(keywordDao.observeAll().first().isEmpty())

        val allowKwId = allowedKeywordDao.insert(AllowedKeyword(keyword = "dentist"))
        assertEquals(1, allowedKeywordDao.getEnabled().size)

        allowedKeywordDao.setEnabled(allowKwId, false)
        assertTrue(allowedKeywordDao.getEnabled().isEmpty())

        allowedKeywordDao.deleteById(allowKwId)
        assertTrue(allowedKeywordDao.observeAll().first().isEmpty())

        val allowId = allowedDao.insert(AllowedSender(sender = "+15550192834"))
        val saved = allowedDao.getAll()
        assertEquals(1, saved.size)
        assertTrue(saved[0].matches("(555) 019-2834"))

        allowedDao.deleteById(allowId)
        assertTrue(allowedDao.getAll().isEmpty())
    }

    @Test
    fun ruleStatsIncrementsBlockedAndOverrides() = runBlocking {
        ruleStatDao.incrementBlocked("ActBlue", now = 1_000L)
        ruleStatDao.incrementBlocked("ActBlue", now = 2_000L)
        ruleStatDao.incrementOverride("ActBlue", now = 3_000L)
        ruleStatDao.incrementOverride("Reply STOP/END", now = 4_000L)

        val actBlue = ruleStatDao.getByRuleName("ActBlue")
        assertEquals(2, actBlue?.blockedCount)
        assertEquals(1, actBlue?.overrideCount)

        val stopToEnd = ruleStatDao.getByRuleName("Reply STOP/END")
        assertEquals(0, stopToEnd?.blockedCount)
        assertEquals(1, stopToEnd?.overrideCount)

        ruleStatDao.clearAll()
        assertTrue(ruleStatDao.getAll().isEmpty())
    }

    @Test
    fun seedDefaultAllowKeywordsInsertsOnlyDentistWhenEmpty() = runBlocking {
        val sqliteDb = db.openHelper.writableDatabase
        SmashSmsDatabase.seedDefaultAllowKeywordsIfEmpty(sqliteDb)

        val seeded = allowedKeywordDao.getEnabled()
        assertEquals(1, seeded.size)
        assertEquals("dentist", seeded.single().keyword)
        assertFalse(seeded.single().isRegex)
        assertTrue(seeded.single().enabled)

        // Calling again does not duplicate, and adding a custom entry prevents re-seeding.
        SmashSmsDatabase.seedDefaultAllowKeywordsIfEmpty(sqliteDb)
        assertEquals(1, allowedKeywordDao.observeAll().first().size)
    }

    @Test
    fun decisionLogDaoInsertAndPruneKeepsLatestTen() = runBlocking {
        for (i in 1..12) {
            decisionLogDao.insertAndPrune(
                DecisionLog(
                    timestamp = i * 1_000L,
                    source = "Notification",
                    sender = "+155501000$i",
                    body = "Synthetic message $i",
                    outcome = DecisionLogDao.OUTCOME_ALLOWED,
                    reason = "No rule matched",
                ),
            )
        }
        val rows = decisionLogDao.getAll()
        assertEquals(10, rows.size)
        assertEquals("Synthetic message 12", rows.first().body)
        assertEquals("Synthetic message 3", rows.last().body)
    }
}
