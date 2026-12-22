package com.helmet.guard

import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.platform.app.InstrumentationRegistry
import com.helmet.guard.data.db.GuardDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DatabaseMigrationTest {
    @Test fun upgradingIncidentColumnsPreservesExistingRows() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "migration-regression.db"
        context.deleteDatabase(name)
        fun open(version: Int) = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context).name(name).callback(
                object : SupportSQLiteOpenHelper.Callback(version) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE accidents(eventId INTEGER PRIMARY KEY NOT NULL, detail TEXT NOT NULL)")
                        db.execSQL("INSERT INTO accidents VALUES (42, '保留原事故')")
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {
                        GuardDatabase.MIGRATION_2_3.migrate(db)
                    }
                }
            ).build()
        )
        try {
            open(2).use { it.writableDatabase }
            open(3).use { helper ->
                helper.writableDatabase.query("SELECT * FROM accidents WHERE eventId=42").use { cursor ->
                    assertTrue(cursor.moveToFirst())
                    assertEquals("保留原事故", cursor.getString(cursor.getColumnIndexOrThrow("detail")))
                    for (field in listOf("hardwareDeviceId", "hardwareEventId", "hardwareAddress")) {
                        assertTrue(cursor.isNull(cursor.getColumnIndexOrThrow(field)))
                    }
                }
            }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun upgradingToV4PreservesSessionsAndSamplesAndAddsTaggingColumns() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "migration-v4-regression.db"
        context.deleteDatabase(name)
        fun open(version: Int) = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context).name(name).callback(
                object : SupportSQLiteOpenHelper.Callback(version) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE telemetry_sessions(id INTEGER PRIMARY KEY NOT NULL, notes TEXT NOT NULL)")
                        db.execSQL("CREATE TABLE telemetry_samples(id INTEGER PRIMARY KEY NOT NULL, sessionId INTEGER NOT NULL)")
                        db.execSQL("INSERT INTO telemetry_sessions VALUES (7, '保留会话')")
                        db.execSQL("INSERT INTO telemetry_samples VALUES (11, 7)")
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {
                        GuardDatabase.MIGRATION_3_4.migrate(db)
                    }
                }
            ).build()
        )
        try {
            open(3).use { it.writableDatabase }
            open(4).use { helper ->
                helper.writableDatabase.query("SELECT notes, eventSummary FROM telemetry_sessions WHERE id=7").use { c ->
                    assertTrue(c.moveToFirst())
                    assertEquals("保留会话", c.getString(0))
                    assertEquals("", c.getString(1))
                }
                helper.writableDatabase.query("SELECT eventTag, alarmTriggered, jerkGps FROM telemetry_samples WHERE id=11").use { c ->
                    assertTrue(c.moveToFirst())
                    assertTrue(c.isNull(0))
                    assertTrue(c.isNull(1))
                    assertTrue(c.isNull(2))
                }
            }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun upgradingToV5PreservesSamplesAndAddsPowerColumns() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "migration-v5-regression.db"
        context.deleteDatabase(name)
        fun open(version: Int) = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context).name(name).callback(
                object : SupportSQLiteOpenHelper.Callback(version) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE telemetry_samples(id INTEGER PRIMARY KEY NOT NULL, sessionId INTEGER NOT NULL)")
                        db.execSQL("INSERT INTO telemetry_samples VALUES (19, 3)")
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {
                        GuardDatabase.MIGRATION_4_5.migrate(db)
                    }
                }
            ).build()
        )
        try {
            open(4).use { it.writableDatabase }
            open(5).use { helper ->
                helper.writableDatabase.query("SELECT sessionId, powerValid, voltageMv, currentMa, powerMw FROM telemetry_samples WHERE id=19").use { c ->
                    assertTrue(c.moveToFirst())
                    assertEquals(3, c.getInt(0))
                    assertTrue(c.isNull(1))
                    assertTrue(c.isNull(2))
                    assertTrue(c.isNull(3))
                    assertTrue(c.isNull(4))
                }
            }
        } finally { context.deleteDatabase(name) }
    }
}
