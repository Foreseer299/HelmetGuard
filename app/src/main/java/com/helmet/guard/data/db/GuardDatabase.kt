package com.helmet.guard.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        EmergencyContactEntity::class,
        TelemetrySessionEntity::class,
        TelemetrySampleEntity::class,
        AccidentEntity::class,
        SmsPartEntity::class,
        SystemLogEntity::class
    ],
    version = 5,
    exportSchema = true
)
abstract class GuardDatabase : RoomDatabase() {
    abstract fun contacts(): ContactDao
    abstract fun telemetry(): TelemetryDao
    abstract fun accidents(): AccidentDao
    abstract fun smsParts(): SmsPartDao
    abstract fun logs(): LogDao

    companion object {
        @Volatile private var instance: GuardDatabase? = null

        fun create(context: Context): GuardDatabase = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(
                context.applicationContext,
                GuardDatabase::class.java,
                "helmet_guard_v2.db"
            ).addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5)
                .build().also { instance = it }
        }

        internal val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE telemetry_samples ADD COLUMN powerValid INTEGER")
                db.execSQL("ALTER TABLE telemetry_samples ADD COLUMN voltageMv INTEGER")
                db.execSQL("ALTER TABLE telemetry_samples ADD COLUMN currentMa REAL")
                db.execSQL("ALTER TABLE telemetry_samples ADD COLUMN powerMw REAL")
            }
        }

        internal val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE telemetry_sessions ADD COLUMN eventSummary TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE telemetry_samples ADD COLUMN linearAccG REAL")
                db.execSQL("ALTER TABLE telemetry_samples ADD COLUMN jerkGps REAL")
                db.execSQL("ALTER TABLE telemetry_samples ADD COLUMN preImpactMotion REAL")
                db.execSQL("ALTER TABLE telemetry_samples ADD COLUMN postImpactGyroRms REAL")
                db.execSQL("ALTER TABLE telemetry_samples ADD COLUMN alarmTriggered TEXT")
                db.execSQL("ALTER TABLE telemetry_samples ADD COLUMN eventTag TEXT")
                db.execSQL("ALTER TABLE telemetry_samples ADD COLUMN eventMarkerId INTEGER")
            }
        }

        internal val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE accidents ADD COLUMN hardwareDeviceId INTEGER")
                db.execSQL("ALTER TABLE accidents ADD COLUMN hardwareEventId INTEGER")
                db.execSQL("ALTER TABLE accidents ADD COLUMN hardwareAddress TEXT")
                db.execSQL("CREATE UNIQUE INDEX index_accidents_hardwareDeviceId_hardwareEventId ON accidents(hardwareDeviceId, hardwareEventId)")
            }
        }

        /** Adds the battery-valid flag without discarding contacts, recordings or incidents. */
        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE telemetry_samples ADD COLUMN batteryValid INTEGER")
            }
        }
    }
}
