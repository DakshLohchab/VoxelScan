package com.example.data

import android.content.Context
import androidx.annotation.Keep
import com.example.R
import com.example.data.local.MeasurementEntity
import com.example.data.local.ScanDao
import com.example.data.local.ScanEntity
import com.example.data.local.SemanticObjectEntity
import com.example.data.local.VoxelScanDatabase
import com.example.spatial.CaptureMode
import com.example.spatial.MeasurementPointPair
import com.example.spatial.SemanticCategory
import com.example.spatial.SemanticObject3D
import com.example.spatial.Vec3
import com.example.spatial.VisionSource
import com.google.firebase.Firebase
import com.google.firebase.Timestamp
import com.google.firebase.auth.auth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.IgnoreExtraProperties
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.ServerTimestamp
import com.google.firebase.firestore.DocumentId
import com.google.firebase.firestore.snapshots
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.tasks.await
import java.io.File
import java.util.UUID

@Keep
@IgnoreExtraProperties
data class FirestoreScanRecord(
    @DocumentId val id: String = "",
    val userId: String = "",
    val title: String = "",
    val pointCount: Long = 0L,
    val triangleCount: Long = 0L,
    val voxelSizeMeters: Double = 0.02,
    val widthMeters: Double = 0.0,
    val depthMeters: Double = 0.0,
    val heightMeters: Double = 0.0,
    val captureMode: String = CaptureMode.SIMULATION_FALLBACK.name,
    val aiSummary: String? = null,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
)

@Keep
@IgnoreExtraProperties
data class FirestoreMeasurementRecord(
    @DocumentId val id: String = "",
    val userId: String = "",
    val scanId: String = "",
    val label: String = "",
    val startX: Double = 0.0,
    val startY: Double = 0.0,
    val startZ: Double = 0.0,
    val endX: Double = 0.0,
    val endY: Double = 0.0,
    val endZ: Double = 0.0,
    val distanceMeters: Double = 0.0,
    @ServerTimestamp val createdAt: Timestamp? = null
)

@Keep
@IgnoreExtraProperties
data class FirestoreSemanticObjectRecord(
    @DocumentId val id: String = "",
    val userId: String = "",
    val scanId: String = "",
    val label: String = "",
    val category: String = SemanticCategory.OTHER.name,
    val confidence: Double = 0.8,
    val centerX: Double = 0.0,
    val centerY: Double = 0.0,
    val centerZ: Double = 0.0,
    val sizeX: Double = 0.5,
    val sizeY: Double = 0.5,
    val sizeZ: Double = 0.5,
    val source: String = VisionSource.ML_KIT.name,
    val exitMarker: Boolean = false,
    @ServerTimestamp val createdAt: Timestamp? = null
)

class ScanRepository(
    private val scanDao: ScanDao,
    private val db: FirebaseFirestore,
    private val scansDir: File
) {
    constructor(context: Context) : this(
        scanDao = VoxelScanDatabase.getInstance(context).scanDao(),
        db = FirebaseFirestore.getInstance(
            context.applicationContext.getString(R.string.firestore_database_id)
        ),
        scansDir = File(context.applicationContext.filesDir, "scans").apply { mkdirs() }
    )

    private val auth = Firebase.auth

    fun getScansDirectory(): File = scansDir.apply { if (!exists()) mkdirs() }

    private fun requireUserId(): String {
        return auth.currentUser?.uid?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("User must be signed in with Google before accessing scans.")
    }

    fun observeLocalScans(userId: String): Flow<List<ScanEntity>> {
        return scanDao.observeScansForUser(userId)
    }

    fun observeLocalScanById(scanId: String, userId: String): Flow<ScanEntity?> {
        return scanDao.observeScanById(scanId, userId)
    }

    fun observeLocalMeasurements(scanId: String, userId: String): Flow<List<MeasurementPointPair>> {
        return scanDao.observeMeasurements(scanId, userId).map { list ->
            list.map { entity ->
                MeasurementPointPair(
                    id = entity.id,
                    label = entity.label,
                    start = Vec3(entity.startX, entity.startY, entity.startZ),
                    end = Vec3(entity.endX, entity.endY, entity.endZ),
                    distanceMeters = entity.distanceMeters
                )
            }
        }
    }

    fun observeLocalSemanticObjects(scanId: String, userId: String): Flow<List<SemanticObject3D>> {
        return scanDao.observeSemanticObjects(scanId, userId).map { list ->
            list.map { entity ->
                SemanticObject3D(
                    id = entity.id,
                    label = entity.label,
                    category = SemanticCategory.fromRaw(entity.category),
                    confidence = entity.confidence,
                    center = Vec3(entity.centerX, entity.centerY, entity.centerZ),
                    size = Vec3(entity.sizeX, entity.sizeY, entity.sizeZ),
                    source = VisionSource.fromRaw(entity.source),
                    isExit = entity.exitMarker
                )
            }
        }
    }

    /**
     * Observes Firestore user scans in real time and reconciles cloud records into Room
     * while preserving local .ply/.glb/thumbnail paths on this device.
     */
    fun observeAndSyncCloudScans(userId: String): Flow<List<FirestoreScanRecord>> = flow {
        if (userId.isBlank() || auth.currentUser?.uid != userId) {
            emit(emptyList())
            return@flow
        }
        val path = "users/$userId/scans"
        emitAll(
            db.collection("users").document(userId).collection("scans")
                .orderBy("createdAt", Query.Direction.DESCENDING)
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        FirestoreScanRecord::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    )
                }
                .onEach { remoteRecords ->
                    for (remote in remoteRecords) {
                        if (remote.id.isBlank()) continue
                        val existing = scanDao.getScanById(remote.id, userId)
                        val createdMs = remote.createdAt?.toDate()?.time ?: System.currentTimeMillis()
                        val updatedMs = remote.updatedAt?.toDate()?.time ?: createdMs
                        val merged = ScanEntity(
                            id = remote.id,
                            userId = userId,
                            title = remote.title.ifBlank { "Untitled Space" },
                            createdAtEpochMs = existing?.createdAtEpochMs ?: createdMs,
                            updatedAtEpochMs = updatedMs,
                            pointCount = remote.pointCount.toInt().coerceAtLeast(0),
                            triangleCount = remote.triangleCount.toInt().coerceAtLeast(0),
                            voxelSizeMeters = remote.voxelSizeMeters.toFloat().coerceIn(0.005f, 1f),
                            widthMeters = remote.widthMeters.toFloat().coerceAtLeast(0f),
                            depthMeters = remote.depthMeters.toFloat().coerceAtLeast(0f),
                            heightMeters = remote.heightMeters.toFloat().coerceAtLeast(0f),
                            plyFilePath = existing?.plyFilePath
                                ?: File(scansDir, "${remote.id}.ply").absolutePath,
                            glbFilePath = existing?.glbFilePath,
                            posesJsonPath = existing?.posesJsonPath
                                ?: File(scansDir, "${remote.id}_poses.json").absolutePath,
                            thumbnailPath = existing?.thumbnailPath
                                ?: File(scansDir, "${remote.id}_thumb.png").takeIf { it.exists() }?.absolutePath,
                            captureMode = CaptureMode.fromRaw(remote.captureMode).name,
                            aiSummary = remote.aiSummary ?: existing?.aiSummary,
                            cloudSynced = true
                        )
                        scanDao.upsertScan(merged)
                    }
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val exceptionToLog = firestoreError ?: (error as? Exception)
                    if (exceptionToLog != null && auth.currentUser?.uid == userId) {
                        handleFirestoreError(exceptionToLog, OperationType.LIST, path)
                    }
                    throw error
                }
        )
    }

    /**
     * Observes saved 3D measurements from Firestore for a scan and mirrors into Room.
     */
    fun observeAndSyncCloudMeasurements(userId: String, scanId: String): Flow<List<FirestoreMeasurementRecord>> = flow {
        if (userId.isBlank() || scanId.isBlank() || auth.currentUser?.uid != userId) {
            emit(emptyList())
            return@flow
        }
        val path = "users/$userId/scans/$scanId/measurements"
        emitAll(
            db.collection("users").document(userId)
                .collection("scans").document(scanId)
                .collection("measurements")
                .orderBy("createdAt", Query.Direction.ASCENDING)
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        FirestoreMeasurementRecord::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    )
                }
                .onEach { remoteList ->
                    val parentExists = scanDao.getScanById(scanId, userId) != null
                    if (parentExists) {
                        for (m in remoteList) {
                            if (m.id.isBlank()) continue
                            scanDao.upsertMeasurement(
                                MeasurementEntity(
                                    id = m.id,
                                    scanId = scanId,
                                    userId = userId,
                                    label = m.label.ifBlank { "Span" },
                                    startX = m.startX.toFloat(),
                                    startY = m.startY.toFloat(),
                                    startZ = m.startZ.toFloat(),
                                    endX = m.endX.toFloat(),
                                    endY = m.endY.toFloat(),
                                    endZ = m.endZ.toFloat(),
                                    distanceMeters = m.distanceMeters.toFloat(),
                                    createdAtEpochMs = m.createdAt?.toDate()?.time ?: System.currentTimeMillis()
                                )
                            )
                        }
                    }
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val exceptionToLog = firestoreError ?: (error as? Exception)
                    if (exceptionToLog != null && auth.currentUser?.uid == userId) {
                        handleFirestoreError(exceptionToLog, OperationType.LIST, path)
                    }
                    throw error
                }
        )
    }

    /**
     * Saves a newly reconstructed 3D scan to Room immediately and synchronizes metadata to Firestore.
     */
    suspend fun saveNewScan(entity: ScanEntity): Result<Unit> {
        val sanitizedTitle = entity.title.trim().ifBlank { "Spatial Scan" }.take(120)
        val cleanEntity = entity.copy(title = sanitizedTitle)
        scanDao.upsertScan(cleanEntity)

        var docPath = "users/${auth.currentUser?.uid ?: "unauthenticated"}/scans/${cleanEntity.id}"
        return try {
            val uid = requireUserId()
            val docRef = db.collection("users").document(uid)
                .collection("scans").document(cleanEntity.id)
            docPath = docRef.path

            val payload = mutableMapOf<String, Any?>(
                "userId" to uid,
                "title" to cleanEntity.title,
                "pointCount" to cleanEntity.pointCount.coerceIn(0, 5_000_000),
                "triangleCount" to cleanEntity.triangleCount.coerceIn(0, 5_000_000),
                "voxelSizeMeters" to cleanEntity.voxelSizeMeters.toDouble().coerceIn(0.005, 1.0),
                "widthMeters" to cleanEntity.widthMeters.toDouble().coerceIn(0.0, 500.0),
                "depthMeters" to cleanEntity.depthMeters.toDouble().coerceIn(0.0, 500.0),
                "heightMeters" to cleanEntity.heightMeters.toDouble().coerceIn(0.0, 500.0),
                "captureMode" to CaptureMode.fromRaw(cleanEntity.captureMode).name,
                "aiSummary" to cleanEntity.aiSummary?.take(4000),
                "createdAt" to FieldValue.serverTimestamp(),
                "updatedAt" to FieldValue.serverTimestamp()
            ).filterValues { it != null }

            docRef.set(payload).await()
            scanDao.markCloudSynced(cleanEntity.id, true)
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, docPath)
            Result.failure(e)
        }
    }

    suspend fun renameScan(scanId: String, newTitle: String): Result<Unit> {
        val sanitized = newTitle.trim().take(120)
        if (sanitized.isEmpty()) {
            return Result.failure(IllegalArgumentException("Scan title cannot be empty."))
        }
        var docPath = "users/${auth.currentUser?.uid ?: "unauthenticated"}/scans/$scanId"
        return try {
            val uid = requireUserId()
            scanDao.updateScanTitle(scanId, uid, sanitized, System.currentTimeMillis())
            val docRef = db.collection("users").document(uid).collection("scans").document(scanId)
            docPath = docRef.path
            docRef.update(
                mapOf(
                    "title" to sanitized,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            ).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, docPath)
            Result.failure(e)
        }
    }

    suspend fun saveAiSpatialSummary(scanId: String, summary: String): Result<Unit> {
        val trimmed = summary.trim().take(4000)
        if (trimmed.isEmpty()) return Result.success(Unit)
        var docPath = "users/${auth.currentUser?.uid ?: "unauthenticated"}/scans/$scanId"
        return try {
            val uid = requireUserId()
            scanDao.updateScanAiSummary(scanId, uid, trimmed, System.currentTimeMillis())
            val docRef = db.collection("users").document(uid).collection("scans").document(scanId)
            docPath = docRef.path
            docRef.update(
                mapOf(
                    "aiSummary" to trimmed,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            ).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, docPath)
            Result.failure(e)
        }
    }

    suspend fun deleteScan(scanId: String): Result<Unit> {
        var docPath = "users/${auth.currentUser?.uid ?: "unauthenticated"}/scans/$scanId"
        return try {
            val uid = requireUserId()
            val existing = scanDao.getScanById(scanId, uid)
            scanDao.deleteScanById(scanId, uid)

            // Clean up local .ply, .glb, .obj, poses.json, and thumbnail files
            existing?.plyFilePath?.let { File(it).takeIf(File::exists)?.delete() }
            existing?.glbFilePath?.let { File(it).takeIf(File::exists)?.delete() }
            File(getScansDirectory(), "$scanId.obj").takeIf(File::exists)?.delete()
            existing?.posesJsonPath?.let { File(it).takeIf(File::exists)?.delete() }
            existing?.thumbnailPath?.let { File(it).takeIf(File::exists)?.delete() }

            val docRef = db.collection("users").document(uid).collection("scans").document(scanId)
            docPath = docRef.path
            val subDocs = docRef.collection("measurements").get().await().documents +
                docRef.collection("objects").get().await().documents
            for (chunk in subDocs.chunked(400)) {
                val batch = db.batch()
                chunk.forEach { batch.delete(it.reference) }
                batch.commit().await()
            }
            docRef.delete().await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, docPath)
            Result.failure(e)
        }
    }

    suspend fun saveMeasurement(
        scanId: String,
        label: String,
        start: Vec3,
        end: Vec3
    ): Result<MeasurementPointPair> {
        val sanitizedLabel = label.trim().ifBlank { "Measured Span" }.take(80)
        val distanceMeters = start.distanceTo(end).coerceIn(0f, 1000f)
        val measurementId = "m_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        var docPath = "users/${auth.currentUser?.uid ?: "unauthenticated"}/scans/$scanId/measurements/$measurementId"

        return try {
            val uid = requireUserId()
            val entity = MeasurementEntity(
                id = measurementId,
                scanId = scanId,
                userId = uid,
                label = sanitizedLabel,
                startX = start.x,
                startY = start.y,
                startZ = start.z,
                endX = end.x,
                endY = end.y,
                endZ = end.z,
                distanceMeters = distanceMeters,
                createdAtEpochMs = System.currentTimeMillis()
            )
            scanDao.upsertMeasurement(entity)

            val docRef = db.collection("users").document(uid)
                .collection("scans").document(scanId)
                .collection("measurements").document(measurementId)
            docPath = docRef.path

            val payload = mapOf(
                "userId" to uid,
                "scanId" to scanId,
                "label" to sanitizedLabel,
                "startX" to start.x.toDouble(),
                "startY" to start.y.toDouble(),
                "startZ" to start.z.toDouble(),
                "endX" to end.x.toDouble(),
                "endY" to end.y.toDouble(),
                "endZ" to end.z.toDouble(),
                "distanceMeters" to distanceMeters.toDouble(),
                "createdAt" to FieldValue.serverTimestamp()
            )
            docRef.set(payload).await()

            Result.success(
                MeasurementPointPair(
                    id = measurementId,
                    label = sanitizedLabel,
                    start = start,
                    end = end,
                    distanceMeters = distanceMeters
                )
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, docPath)
            Result.failure(e)
        }
    }

    suspend fun deleteMeasurement(scanId: String, measurementId: String): Result<Unit> {
        var docPath = "users/${auth.currentUser?.uid ?: "unauthenticated"}/scans/$scanId/measurements/$measurementId"
        return try {
            val uid = requireUserId()
            scanDao.deleteMeasurement(measurementId, uid)
            val docRef = db.collection("users").document(uid)
                .collection("scans").document(scanId)
                .collection("measurements").document(measurementId)
            docPath = docRef.path
            docRef.delete().await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, docPath)
            Result.failure(e)
        }
    }

    /**
     * Observes saved 3D semantic objects from Firestore for a scan and mirrors them into Room.
     */
    fun observeAndSyncCloudSemanticObjects(
        userId: String,
        scanId: String
    ): Flow<List<FirestoreSemanticObjectRecord>> = flow {
        if (userId.isBlank() || scanId.isBlank() || auth.currentUser?.uid != userId) {
            emit(emptyList())
            return@flow
        }
        val path = "users/$userId/scans/$scanId/objects"
        emitAll(
            db.collection("users").document(userId)
                .collection("scans").document(scanId)
                .collection("objects")
                .orderBy("createdAt", Query.Direction.ASCENDING)
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        FirestoreSemanticObjectRecord::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    )
                }
                .onEach { remoteList ->
                    val parentExists = scanDao.getScanById(scanId, userId) != null
                    if (parentExists && remoteList.isNotEmpty()) {
                        val entities = remoteList.mapNotNull { obj ->
                            if (obj.id.isBlank()) return@mapNotNull null
                            SemanticObjectEntity(
                                id = obj.id,
                                scanId = scanId,
                                userId = userId,
                                label = obj.label.ifBlank { "Object" },
                                category = SemanticCategory.fromRaw(obj.category).name,
                                confidence = obj.confidence.toFloat().coerceIn(0f, 1f),
                                centerX = obj.centerX.toFloat(),
                                centerY = obj.centerY.toFloat(),
                                centerZ = obj.centerZ.toFloat(),
                                sizeX = obj.sizeX.toFloat().coerceAtLeast(0.05f),
                                sizeY = obj.sizeY.toFloat().coerceAtLeast(0.05f),
                                sizeZ = obj.sizeZ.toFloat().coerceAtLeast(0.05f),
                                source = VisionSource.fromRaw(obj.source).name,
                                exitMarker = obj.exitMarker,
                                createdAtEpochMs = obj.createdAt?.toDate()?.time ?: System.currentTimeMillis()
                            )
                        }
                        if (entities.isNotEmpty()) {
                            scanDao.upsertSemanticObjects(entities)
                        }
                    }
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val exceptionToLog = firestoreError ?: (error as? Exception)
                    if (exceptionToLog != null && auth.currentUser?.uid == userId) {
                        handleFirestoreError(exceptionToLog, OperationType.LIST, path)
                    }
                    throw error
                }
        )
    }

    /**
     * Persists opt-in detected 3D objects to Room and syncs to Firestore under /scans/{scanId}/objects.
     */
    suspend fun saveSemanticObjects(
        scanId: String,
        objects: List<SemanticObject3D>
    ): Result<Unit> {
        if (objects.isEmpty()) return Result.success(Unit)
        var docPath = "users/${auth.currentUser?.uid ?: "unauthenticated"}/scans/$scanId/objects"
        return try {
            val uid = requireUserId()
            val nowMs = System.currentTimeMillis()
            val entities = objects.map { obj ->
                val safeId = obj.id.replace(Regex("[^a-zA-Z0-9_\\-]"), "_").ifBlank {
                    "obj_${UUID.randomUUID().toString().replace("-", "").take(10)}"
                }.take(64)
                SemanticObjectEntity(
                    id = safeId,
                    scanId = scanId,
                    userId = uid,
                    label = obj.label.trim().ifBlank { "Object" }.take(64),
                    category = obj.category.name,
                    confidence = obj.confidence.coerceIn(0f, 1f),
                    centerX = obj.center.x,
                    centerY = obj.center.y,
                    centerZ = obj.center.z,
                    sizeX = obj.size.x.coerceIn(0.05f, 50f),
                    sizeY = obj.size.y.coerceIn(0.05f, 50f),
                    sizeZ = obj.size.z.coerceIn(0.05f, 50f),
                    source = obj.source.name,
                    exitMarker = obj.isExit,
                    createdAtEpochMs = nowMs
                )
            }
            scanDao.upsertSemanticObjects(entities)

            val objectsCol = db.collection("users").document(uid)
                .collection("scans").document(scanId)
                .collection("objects")

            for (entity in entities) {
                val docRef = objectsCol.document(entity.id)
                docPath = docRef.path
                val existingSnap = docRef.get().await()
                if (existingSnap.exists()) {
                    docRef.update(
                        mapOf(
                            "label" to entity.label,
                            "category" to entity.category,
                            "confidence" to entity.confidence.toDouble(),
                            "centerX" to entity.centerX.toDouble(),
                            "centerY" to entity.centerY.toDouble(),
                            "centerZ" to entity.centerZ.toDouble(),
                            "sizeX" to entity.sizeX.toDouble(),
                            "sizeY" to entity.sizeY.toDouble(),
                            "sizeZ" to entity.sizeZ.toDouble(),
                            "source" to entity.source,
                            "exitMarker" to entity.exitMarker
                        )
                    ).await()
                } else {
                    docRef.set(
                        mapOf(
                            "userId" to uid,
                            "scanId" to scanId,
                            "label" to entity.label,
                            "category" to entity.category,
                            "confidence" to entity.confidence.toDouble(),
                            "centerX" to entity.centerX.toDouble(),
                            "centerY" to entity.centerY.toDouble(),
                            "centerZ" to entity.centerZ.toDouble(),
                            "sizeX" to entity.sizeX.toDouble(),
                            "sizeY" to entity.sizeY.toDouble(),
                            "sizeZ" to entity.sizeZ.toDouble(),
                            "source" to entity.source,
                            "exitMarker" to entity.exitMarker,
                            "createdAt" to FieldValue.serverTimestamp()
                        )
                    ).await()
                }
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, docPath)
            Result.failure(e)
        }
    }

    suspend fun deleteSemanticObject(scanId: String, objectId: String): Result<Unit> {
        var docPath = "users/${auth.currentUser?.uid ?: "unauthenticated"}/scans/$scanId/objects/$objectId"
        return try {
            val uid = requireUserId()
            scanDao.deleteSemanticObject(objectId, uid)
            val docRef = db.collection("users").document(uid)
                .collection("scans").document(scanId)
                .collection("objects").document(objectId)
            docPath = docRef.path
            docRef.delete().await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, docPath)
            Result.failure(e)
        }
    }
}
