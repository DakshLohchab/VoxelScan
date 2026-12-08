package com.example.ui.library

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.ScanRepository
import com.example.data.local.ScanEntity
import com.example.spatial.CloudReconstructionRepository
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.File

data class ScanLibraryUiState(
    val scans: List<ScanEntity> = emptyList(),
    val searchQuery: String = "",
    val isSyncingCloud: Boolean = true,
    val statusMessage: String? = null,
    val errorMessage: String? = null,
    val uploadingScanId: String? = null
)

class ScanLibraryViewModel(
    private val userId: String,
    private val scanRepository: ScanRepository,
    private val cloudReconstructionRepository: CloudReconstructionRepository = CloudReconstructionRepository()
) : ViewModel() {

    private val _searchQuery = MutableStateFlow("")
    private val _statusMessage = MutableStateFlow<String?>(null)
    private val _errorMessage = MutableStateFlow<String?>(null)
    private val _uploadingScanId = MutableStateFlow<String?>(null)
    private val _isSyncingCloud = MutableStateFlow(true)

    val uiState: StateFlow<ScanLibraryUiState> = combine(
        scanRepository.observeLocalScans(userId),
        _searchQuery,
        _isSyncingCloud,
        _statusMessage,
        _errorMessage,
        _uploadingScanId
    ) { values ->
        @Suppress("UNCHECKED_CAST")
        val allScans = values[0] as List<ScanEntity>
        val query = values[1] as String
        val syncing = values[2] as Boolean
        val status = values[3] as String?
        val error = values[4] as String?
        val uploadingId = values[5] as String?

        val filtered = if (query.isBlank()) {
            allScans
        } else {
            allScans.filter { it.title.contains(query, ignoreCase = true) }
        }
        ScanLibraryUiState(
            scans = filtered,
            searchQuery = query,
            isSyncingCloud = syncing,
            statusMessage = status,
            errorMessage = error,
            uploadingScanId = uploadingId
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000L),
        initialValue = ScanLibraryUiState()
    )

    init {
        startCloudSync()
    }

    private fun startCloudSync() {
        viewModelScope.launch {
            scanRepository.observeAndSyncCloudScans(userId)
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    _isSyncingCloud.value = false
                    _errorMessage.value = firestoreError?.localizedMessage
                        ?: error.localizedMessage
                        ?: "Cloud sync interrupted. Showing local Room scans."
                }
                .collect {
                    _isSyncingCloud.value = false
                }
        }
    }

    fun updateSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun renameScan(scanId: String, newTitle: String) {
        viewModelScope.launch {
            val result = scanRepository.renameScan(scanId, newTitle)
            if (result.isSuccess) {
                _statusMessage.value = "Renamed scan to \"$newTitle\"."
            } else {
                _errorMessage.value = result.exceptionOrNull()?.localizedMessage
                    ?: "Failed to rename scan."
            }
        }
    }

    fun deleteScan(scanId: String) {
        viewModelScope.launch {
            val result = scanRepository.deleteScan(scanId)
            if (result.isSuccess) {
                _statusMessage.value = "Deleted 3D scan from device and cloud."
            } else {
                _errorMessage.value = result.exceptionOrNull()?.localizedMessage
                    ?: "Removed locally; cloud delete failed."
            }
        }
    }

    fun uploadToGaussianSplatCloud(scan: ScanEntity) {
        viewModelScope.launch {
            _uploadingScanId.value = scan.id
            val posesFile = scan.posesJsonPath?.let(::File)
            val plyFile = File(scan.plyFilePath)
            val result = cloudReconstructionRepository.enqueueGaussianSplatUpload(
                scanId = scan.id,
                roomTitle = scan.title,
                posesFile = posesFile,
                plyFile = plyFile
            )
            _uploadingScanId.value = null
            result.onSuccess { job ->
                _statusMessage.value = "${job.pipeline} queued (${job.jobId}): ${job.message}"
            }.onFailure { e ->
                _errorMessage.value = e.localizedMessage ?: "Cloud 3DGS upload failed."
            }
        }
    }

    fun clearBannerMessages() {
        _statusMessage.value = null
        _errorMessage.value = null
    }
}
