package com.example.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import kotlinx.coroutines.flow.Flow

@Dao
interface BackupSnapshotDao {
    @Query("SELECT * FROM backup_snapshots ORDER BY timestampMs DESC")
    fun observeAll(): Flow<List<BackupSnapshotEntity>>

    @Query("SELECT * FROM backup_snapshots WHERE id = :id LIMIT 1")
    suspend fun getById(id: Long): BackupSnapshotEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(snapshot: BackupSnapshotEntity): Long

    @Query("DELETE FROM backup_snapshots WHERE id = :id")
    suspend fun deleteById(id: Long)
}

@Dao
interface DrivingLogSessionDao {
    @Query("SELECT * FROM driving_log_sessions ORDER BY startedAtMs DESC")
    fun observeAll(): Flow<List<DrivingLogSessionEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(session: DrivingLogSessionEntity): Long

    @Query("DELETE FROM driving_log_sessions WHERE id = :id")
    suspend fun deleteById(id: Long)
}

@Dao
interface DtcScanRecordDao {
    @Query("SELECT * FROM dtc_scan_records ORDER BY scannedAtMs DESC LIMIT 20")
    fun observeRecent(): Flow<List<DtcScanRecordEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(record: DtcScanRecordEntity): Long
}

@Database(
    entities = [
        BackupSnapshotEntity::class,
        DrivingLogSessionEntity::class,
        DtcScanRecordEntity::class
    ],
    version = 1,
    exportSchema = false
)
abstract class DiagnosticDatabase : RoomDatabase() {
    abstract fun backupSnapshotDao(): BackupSnapshotDao
    abstract fun drivingLogSessionDao(): DrivingLogSessionDao
    abstract fun dtcScanRecordDao(): DtcScanRecordDao

    companion object {
        @Volatile
        private var INSTANCE: DiagnosticDatabase? = null

        fun getInstance(context: Context): DiagnosticDatabase =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    DiagnosticDatabase::class.java,
                    "navara_diag.db"
                ).build().also { INSTANCE = it }
            }
    }
}
