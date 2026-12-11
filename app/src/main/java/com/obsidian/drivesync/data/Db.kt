package com.obsidian.drivesync.data

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Upsert

/** One row per Drive file that has been mirrored to the device. */
@Entity(tableName = "synced_files")
data class SyncedFile(
    @PrimaryKey val driveId: String,
    val relPath: String,
    val localUri: String,
    /** "md5:<hash>" or "mt:<modifiedTime>" – whatever identified the remote content we downloaded. */
    val version: String,
    val size: Long,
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

@Database(entities = [SyncedFile::class], version = 1, exportSchema = false)
abstract class AppDb : RoomDatabase() {
    abstract fun dao(): SyncedFileDao
}
