package com.example.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [ScanEntity::class, MeasurementEntity::class, SemanticObjectEntity::class],
    version = 2,
    exportSchema = false
)
abstract class VoxelScanDatabase : RoomDatabase() {
    abstract fun scanDao(): ScanDao

    companion object {
        @Volatile
        private var INSTANCE: VoxelScanDatabase? = null

        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `semantic_objects` (
                        `id` TEXT NOT NULL,
                        `scanId` TEXT NOT NULL,
                        `userId` TEXT NOT NULL,
                        `label` TEXT NOT NULL,
                        `category` TEXT NOT NULL,
                        `confidence` REAL NOT NULL,
                        `centerX` REAL NOT NULL,
                        `centerY` REAL NOT NULL,
                        `centerZ` REAL NOT NULL,
                        `sizeX` REAL NOT NULL,
                        `sizeY` REAL NOT NULL,
                        `sizeZ` REAL NOT NULL,
                        `source` TEXT NOT NULL,
                        `exitMarker` INTEGER NOT NULL,
                        `createdAtEpochMs` INTEGER NOT NULL,
                        PRIMARY KEY(`id`),
                        FOREIGN KEY(`scanId`) REFERENCES `scans`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_semantic_objects_scanId` ON `semantic_objects` (`scanId`)"
                )
            }
        }

        fun getInstance(context: Context): VoxelScanDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    VoxelScanDatabase::class.java,
                    "voxelscan_local.db"
                )
                    .addMigrations(MIGRATION_1_2)
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
