package com.obsidian.drivesync.data

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

/** One row per Drive file that has been mirrored to the device. */
@Entity(tableName = "synced_files")
data class SyncedFile(
    @PrimaryKey val driveId: String,
    val relPath: String,
    val localUri: String,
    /** "md5:<hash>" or "mt:<modifiedTime>" – whatever identified the remote content we downloaded. */
    val version: String,
    val size: Long,
    /** Local last-modified time right after we last synced this file; used to detect edits made on the phone. */
    @ColumnInfo(defaultValue = "-1") val localMtime: Long = -1,
)

@Dao
interface SyncedFileDao {
    @Query("SELECT * FROM synced_files")
    suspend fun all(): List<SyncedFile>

    @Upsert
    suspend fun upsert(file: SyncedFile)

    @Query("DELETE FROM synced_files WHERE driveId = :id")
    suspend fun delete(id: String)

    @Query("DELETE FROM synced_files")
    suspend fun clear()
}

/** A reminder derived from the alarm note. [onDate] == null means it repeats daily. */
@Entity(tableName = "scheduled_alarms")
data class ScheduledAlarm(
    @PrimaryKey val alarmKey: String,
    val title: String,
    val hour: Int,
    val minute: Int,
    val onDate: String?,
    val requestCode: Int,
    val nextTrigger: Long,
    @ColumnInfo(defaultValue = "1") val enabled: Boolean = true,
    /** "note" = derived from the Obsidian note, "manual" = created in the app. */
    @ColumnInfo(defaultValue = "'note'") val source: String = "note",
    @ColumnInfo(defaultValue = "1") val repeats: Boolean = true,
)

@Dao
interface AlarmDao {
    @Query("SELECT * FROM scheduled_alarms ORDER BY hour, minute")
    fun observe(): Flow<List<ScheduledAlarm>>

    @Query("SELECT * FROM scheduled_alarms")
    suspend fun all(): List<ScheduledAlarm>

    @Query("SELECT * FROM scheduled_alarms WHERE alarmKey = :key")
    suspend fun get(key: String): ScheduledAlarm?

    @Upsert
    suspend fun upsert(a: ScheduledAlarm)

    @Query("DELETE FROM scheduled_alarms WHERE alarmKey = :key")
    suspend fun delete(key: String)

    @Query("DELETE FROM scheduled_alarms")
    suspend fun clear()
}

@Database(entities = [SyncedFile::class, ScheduledAlarm::class], version = 4, exportSchema = false)
abstract class AppDb : RoomDatabase() {
    abstract fun dao(): SyncedFileDao
    abstract fun alarmDao(): AlarmDao
}
