package com.example.data

import androidx.room.Entity
import androidx.room.PrimaryKey
import kotlinx.serialization.Serializable

@Serializable
@Entity(tableName = "backup_snapshots")
data class BackupSnapshotEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val timestampMs: Long,
    val ecuName: String,
    val ecuHeader: String,
    val snapshotType: String, // "INJECTOR_BACKUP" or "DDT_ROLLBACK"
    val screenName: String,
    val reason: String,
    val payloadJson: String,
    val didCount: Int
)

@Serializable
@Entity(tableName = "driving_log_sessions")
data class DrivingLogSessionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val startedAtMs: Long,
    val endedAtMs: Long,
    val presetName: String,
    val rowCount: Int,
    val filePath: String,
    val maxSootG: Double,
    val maxEgtPreDpfC: Double,
    val activeRegenDetected: Boolean
)

@Serializable
@Entity(tableName = "dtc_scan_records")
data class DtcScanRecordEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val scannedAtMs: Long,
    val vehicleProject: String,
    val modulesResponded: Int,
    val totalDtcs: Int,
    val summaryJson: String
)
