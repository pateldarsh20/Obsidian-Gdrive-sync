package com.obsidian.drivesync

import android.app.Application
import androidx.room.Room
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.obsidian.drivesync.data.AppDb
import com.obsidian.drivesync.data.SettingsRepo
import com.obsidian.drivesync.drive.AuthManager
import com.obsidian.drivesync.sync.Notifications

class DriveSyncApp : Application() {
    val settings by lazy { SettingsRepo(this) }
    val db by lazy {
        Room.databaseBuilder(this, AppDb::class.java, "sync.db").addMigrations(MIGRATION_1_2, MIGRATION_2_3).build()
    }
    val auth by lazy { AuthManager(this) }

    private companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS `scheduled_alarms` (`alarmKey` TEXT NOT NULL, `title` TEXT NOT NULL, `hour` INTEGER NOT NULL, `minute` INTEGER NOT NULL, `onDate` TEXT, `requestCode` INTEGER NOT NULL, `nextTrigger` INTEGER NOT NULL, PRIMARY KEY(`alarmKey`))")
            }
        }
    }

    private val MIGRATION_2_3 = object : Migration(2, 3) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `scheduled_alarms` ADD COLUMN `enabled` INTEGER NOT NULL DEFAULT 1")
            db.execSQL("ALTER TABLE `scheduled_alarms` ADD COLUMN `source` TEXT NOT NULL DEFAULT 'note'")
            db.execSQL("ALTER TABLE `scheduled_alarms` ADD COLUMN `repeats` INTEGER NOT NULL DEFAULT 1")
            db.execSQL("UPDATE `scheduled_alarms` SET `repeats` = CASE WHEN `onDate` IS NULL THEN 1 ELSE 0 END")
        }
    }

    override fun onCreate() {
        super.onCreate()
        Notifications.createChannels(this)
    }
}
