package com.example.data.local

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "scans",
    indices = [Index(value = ["userId"])]
)
data class ScanEntity(
    @PrimaryKey val id: String,
    val userId: String,
    val title: String,
    val createdAtEpochMs: Long,
    val updatedAtEpochMs: Long,
    val pointCount: Int,
    val triangleCount: Int,
    val voxelSizeMeters: Float,
    val widthMeters: Float,
    val depthMeters: Float,
    val heightMeters: Float,
    val plyFilePath: String,
    val glbFilePath: String?,
    val posesJsonPath: String?,
    val thumbnailPath: String?,
    val captureMode: String,
    val aiSummary: String?,
    val cloudSynced: Boolean
)

@Entity(
    tableName = "measurements",
    foreignKeys = [
        ForeignKey(
            entity = ScanEntity::class,
            parentColumns = ["id"],
            childColumns = ["scanId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index(value = ["scanId"])]
)
data class MeasurementEntity(
    @PrimaryKey val id: String,
    val scanId: String,
    val userId: String,
    val label: String,
    val startX: Float,
    val startY: Float,
    val startZ: Float,
    val endX: Float,
    val endY: Float,
    val endZ: Float,
    val distanceMeters: Float,
    val createdAtEpochMs: Long
)

@Entity(
    tableName = "semantic_objects",
    foreignKeys = [
        ForeignKey(
            entity = ScanEntity::class,
            parentColumns = ["id"],
            childColumns = ["scanId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index(value = ["scanId"])]
)
data class SemanticObjectEntity(
    @PrimaryKey val id: String,
    val scanId: String,
    val userId: String,
    val label: String,
    val category: String,
    val confidence: Float,
    val centerX: Float,
    val centerY: Float,
    val centerZ: Float,
    val sizeX: Float,
    val sizeY: Float,
    val sizeZ: Float,
    val source: String,
    val exitMarker: Boolean,
    val createdAtEpochMs: Long
)

