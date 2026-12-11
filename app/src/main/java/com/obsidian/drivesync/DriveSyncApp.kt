package com.obsidian.drivesync

import android.app.Application
import androidx.room.Room
import com.obsidian.drivesync.data.AppDb
import com.obsidian.drivesync.data.SettingsRepo
import com.obsidian.drivesync.drive.AuthManager
import com.obsidian.drivesync.sync.Notifications

class DriveSyncApp : Application() {
    val settings by lazy { SettingsRepo(this) }
    val db by lazy { Room.databaseBuilder(this, AppDb::class.java, "sync.db").build() }
    val auth by lazy { AuthManager(this) }

    override fun onCreate() {
        super.onCreate()
        Notifications.createChannels(this)
    }
}
