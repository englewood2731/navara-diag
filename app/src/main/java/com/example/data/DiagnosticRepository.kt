package com.example.data

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

interface BackupSnapshotStore {
    val snapshots: Flow<List<BackupSnapshotEntity>>
    suspend fun save(snapshot: BackupSnapshotEntity): Long
    suspend fun getById(id: Long): BackupSnapshotEntity?
    suspend fun deleteById(id: Long)
}

class RoomBackupSnapshotStore(
    private val dao: BackupSnapshotDao
) : BackupSnapshotStore {
    override val snapshots: Flow<List<BackupSnapshotEntity>> = dao.observeAll()
    override suspend fun save(snapshot: BackupSnapshotEntity): Long = dao.insert(snapshot)
    override suspend fun getById(id: Long): BackupSnapshotEntity? = dao.getById(id)
    override suspend fun deleteById(id: Long) = dao.deleteById(id)
}

/**
 * In-memory snapshot store used for deterministic JVM unit tests without SQLite setup.
 */
class InMemoryBackupSnapshotStore : BackupSnapshotStore {
    private val _items = MutableStateFlow<List<BackupSnapshotEntity>>(emptyList())
    private var nextId = 1L

    override val snapshots: Flow<List<BackupSnapshotEntity>> = _items.asStateFlow()

    override suspend fun save(snapshot: BackupSnapshotEntity): Long {
        val assignedId = if (snapshot.id == 0L) nextId++ else snapshot.id
        val saved = snapshot.copy(id = assignedId)
        _items.value = listOf(saved) + _items.value.filterNot { it.id == assignedId }
        return assignedId
    }

    override suspend fun getById(id: Long): BackupSnapshotEntity? =
        _items.value.firstOrNull { it.id == id }

    override suspend fun deleteById(id: Long) {
        _items.value = _items.value.filterNot { it.id == id }
    }
}

class DiagnosticRepository(
    private val database: DiagnosticDatabase
) {
    val backupStore: BackupSnapshotStore = RoomBackupSnapshotStore(database.backupSnapshotDao())
    val backups: Flow<List<BackupSnapshotEntity>> = backupStore.snapshots
    val drivingSessions: Flow<List<DrivingLogSessionEntity>> =
        database.drivingLogSessionDao().observeAll()
    val dtcHistory: Flow<List<DtcScanRecordEntity>> =
        database.dtcScanRecordDao().observeRecent()

    suspend fun saveDrivingSession(session: DrivingLogSessionEntity): Long =
        database.drivingLogSessionDao().insert(session)

    suspend fun deleteDrivingSession(id: Long) =
        database.drivingLogSessionDao().deleteById(id)

    suspend fun saveDtcScan(record: DtcScanRecordEntity): Long =
        database.dtcScanRecordDao().insert(record)
}
