package com.example.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface ScanDao {
    @Query("SELECT * FROM scans WHERE userId = :userId ORDER BY createdAtEpochMs DESC")
    fun observeScansForUser(userId: String): Flow<List<ScanEntity>>

    @Query("SELECT * FROM scans WHERE id = :scanId AND userId = :userId LIMIT 1")
    fun observeScanById(scanId: String, userId: String): Flow<ScanEntity?>

    @Query("SELECT * FROM scans WHERE id = :scanId AND userId = :userId LIMIT 1")
    suspend fun getScanById(scanId: String, userId: String): ScanEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertScan(scan: ScanEntity)

    @Query("UPDATE scans SET title = :title, updatedAtEpochMs = :updatedAtMs WHERE id = :scanId AND userId = :userId")
    suspend fun updateScanTitle(scanId: String, userId: String, title: String, updatedAtMs: Long)

    @Query("UPDATE scans SET aiSummary = :summary, updatedAtEpochMs = :updatedAtMs WHERE id = :scanId AND userId = :userId")
    suspend fun updateScanAiSummary(scanId: String, userId: String, summary: String, updatedAtMs: Long)

    @Query("UPDATE scans SET cloudSynced = :synced WHERE id = :scanId")
    suspend fun markCloudSynced(scanId: String, synced: Boolean)

    @Query("DELETE FROM scans WHERE id = :scanId AND userId = :userId")
    suspend fun deleteScanById(scanId: String, userId: String)

    @Query("SELECT * FROM measurements WHERE scanId = :scanId AND userId = :userId ORDER BY createdAtEpochMs ASC")
    fun observeMeasurements(scanId: String, userId: String): Flow<List<MeasurementEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMeasurement(measurement: MeasurementEntity)

    @Query("DELETE FROM measurements WHERE id = :measurementId AND userId = :userId")
    suspend fun deleteMeasurement(measurementId: String, userId: String)

    @Query("SELECT * FROM semantic_objects WHERE scanId = :scanId AND userId = :userId ORDER BY exitMarker DESC, confidence DESC")
    fun observeSemanticObjects(scanId: String, userId: String): Flow<List<SemanticObjectEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSemanticObjects(objects: List<SemanticObjectEntity>)

    @Query("DELETE FROM semantic_objects WHERE id = :objectId AND userId = :userId")
    suspend fun deleteSemanticObject(objectId: String, userId: String)
}
