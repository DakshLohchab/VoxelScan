package com.example.mcp

import android.app.Activity
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.activity.result.IntentSenderRequest
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import okio.source
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

private const val DRIVE_TAG = "ColabDriveBridge"
private const val DRIVE_FILE_SCOPE = "https://www.googleapis.com/auth/drive.file"
private const val DRIVE_API_BASE = "https://www.googleapis.com/drive/v3"
private const val DRIVE_UPLOAD_BASE = "https://www.googleapis.com/upload/drive/v3"

data class ColabDriveWorkspace(
    val rootFolderId: String,
    val inboxFolderId: String,
    val outboxFolderId: String,
    val assetsFolderId: String,
    val rendersFolderId: String,
    val notebookFileId: String,
    val colabLaunchUrl: String
)

/**
 * Handles Google Identity Services OAuth 2.0 scope authorization for Google Drive (`drive.file`)
 * bound to the user's active Google Account without storing tokens on disk.
 */
object GoogleDriveOAuthManager {

    fun requestDriveAuthorization(
        activity: Activity,
        onNeedConsent: (IntentSenderRequest) -> Unit,
        onAccessTokenReady: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        val request = AuthorizationRequest.builder()
            .setRequestedScopes(listOf(Scope(DRIVE_FILE_SCOPE)))
            .build()

        Identity.getAuthorizationClient(activity)
            .authorize(request)
            .addOnSuccessListener { result ->
                if (result.hasResolution()) {
                    val pendingIntent = result.pendingIntent
                    if (pendingIntent != null) {
                        onNeedConsent(IntentSenderRequest.Builder(pendingIntent.intentSender).build())
                    } else {
                        onError("Google Drive consent screen was unavailable.")
                    }
                } else {
                    val token = result.accessToken
                    if (!token.isNullOrBlank()) {
                        onAccessTokenReady(token)
                    } else {
                        onError("Google Drive did not return an access token.")
                    }
                }
            }
            .addOnFailureListener { e ->
                Log.w(DRIVE_TAG, "Drive authorization failed", e)
                onError(e.localizedMessage ?: "Failed to authorize Google Drive.")
            }
    }

    fun extractTokenFromConsentResult(context: Context, data: Intent?): Result<String> {
        return try {
            val authResult = Identity.getAuthorizationClient(context)
                .getAuthorizationResultFromIntent(data)
            val token = authResult.accessToken
            if (!token.isNullOrBlank()) {
                Result.success(token)
            } else {
                Result.failure(IllegalStateException("Google Drive authorization returned no token."))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}

/**
 * Lightweight Google Drive REST v3 client built directly on OkHttp (no heavy Play Drive jars).
 * Manages the `VoxelScan_Colab_MCP` workspace, Colab `.ipynb` notebook, MCP inbox/outbox files,
 * and streaming `.glb`/`.ply`/`.mp4` transfers.
 */
class GoogleDriveRestClient(
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(180, TimeUnit.SECONDS)
        .build()
) {

    fun ensureBridgeWorkspace(accessToken: String): Result<ColabDriveWorkspace> {
        return runCatching {
            val rootId = findOrCreateFolder(accessToken, ColabNotebookGenerator.WORKSPACE_FOLDER_NAME, parentId = null)
            val inboxId = findOrCreateFolder(accessToken, "inbox", parentId = rootId)
            val outboxId = findOrCreateFolder(accessToken, "outbox", parentId = rootId)
            val assetsId = findOrCreateFolder(accessToken, "assets", parentId = rootId)
            val rendersId = findOrCreateFolder(accessToken, "renders", parentId = rootId)

            val notebookJson = ColabNotebookGenerator.buildNotebookJson()
            val notebookId = upsertTextFile(
                accessToken = accessToken,
                parentId = rootId,
                fileName = ColabNotebookGenerator.NOTEBOOK_FILENAME,
                mimeType = "application/x-ipynb+json",
                content = notebookJson
            )
            ensurePlaceholderFile(
                accessToken = accessToken,
                parentId = rootId,
                fileName = "colab_worker_status.json",
                mimeType = "application/json"
            )

            ColabDriveWorkspace(
                rootFolderId = rootId,
                inboxFolderId = inboxId,
                outboxFolderId = outboxId,
                assetsFolderId = assetsId,
                rendersFolderId = rendersId,
                notebookFileId = notebookId,
                colabLaunchUrl = "https://colab.research.google.com/drive/$notebookId"
            )
        }
    }

    fun findOrCreateFolder(
        accessToken: String,
        folderName: String,
        parentId: String?
    ): String {
        val safeName = folderName.replace("'", "\\'")
        val parentClause = if (!parentId.isNullOrBlank()) " and '$parentId' in parents" else ""
        val query = "name = '$safeName' and mimeType = 'application/vnd.google-apps.folder' and trashed = false$parentClause"
        val existing = findFileIdByQuery(accessToken, query)
        if (existing != null) return existing

        val meta = JSONObject().apply {
            put("name", folderName)
            put("mimeType", "application/vnd.google-apps.folder")
            if (!parentId.isNullOrBlank()) {
                put("parents", org.json.JSONArray().put(parentId))
            }
        }
        val req = Request.Builder()
            .url("$DRIVE_API_BASE/files?fields=id")
            .header("Authorization", "Bearer $accessToken")
            .post(meta.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        httpClient.newCall(req).execute().use { resp ->
            val bodyStr = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IOException("Drive folder create failed (${resp.code}): ${bodyStr.take(240)}")
            }
            return JSONObject(bodyStr).getString("id")
        }
    }

    fun upsertTextFile(
        accessToken: String,
        parentId: String,
        fileName: String,
        mimeType: String,
        content: String
    ): String {
        val safeName = fileName.replace("'", "\\'")
        val existingId = findFileIdByQuery(
            accessToken,
            "name = '$safeName' and '$parentId' in parents and trashed = false"
        )
        return if (existingId != null) {
            val req = Request.Builder()
                .url("$DRIVE_UPLOAD_BASE/files/$existingId?uploadType=media&fields=id")
                .header("Authorization", "Bearer $accessToken")
                .patch(content.toRequestBody(mimeType.toMediaType()))
                .build()
            httpClient.newCall(req).execute().use { resp ->
                val bodyStr = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    throw IOException("Drive file update failed (${resp.code}): ${bodyStr.take(240)}")
                }
                JSONObject(bodyStr).getString("id")
            }
        } else {
            uploadMultipart(
                accessToken = accessToken,
                parentId = parentId,
                fileName = fileName,
                mimeType = mimeType,
                payloadBody = content.toRequestBody(mimeType.toMediaType())
            )
        }
    }

    fun ensurePlaceholderFile(
        accessToken: String,
        parentId: String,
        fileName: String,
        mimeType: String,
        initialContent: String = ""
    ): String {
        val safeName = fileName.replace("'", "\\'")
        val existingId = findFileIdByQuery(
            accessToken,
            "name = '$safeName' and '$parentId' in parents and trashed = false"
        )
        if (existingId != null) return existingId
        val payload = initialContent.toByteArray(Charsets.UTF_8)
            .toRequestBody(mimeType.toMediaType())
        return uploadMultipart(
            accessToken = accessToken,
            parentId = parentId,
            fileName = fileName,
            mimeType = mimeType,
            payloadBody = payload
        )
    }

    fun uploadFile(
        accessToken: String,
        parentId: String,
        fileName: String,
        mimeType: String,
        file: File
    ): String {
        return uploadMultipart(
            accessToken = accessToken,
            parentId = parentId,
            fileName = fileName,
            mimeType = mimeType,
            payloadBody = file.asRequestBody(mimeType.toMediaType())
        )
    }

    fun uploadContentUri(
        accessToken: String,
        parentId: String,
        fileName: String,
        mimeType: String,
        contentResolver: ContentResolver,
        uri: Uri
    ): String {
        val streamBody = object : RequestBody() {
            override fun contentType() = mimeType.toMediaType()
            override fun writeTo(sink: BufferedSink) {
                contentResolver.openInputStream(uri)?.use { input ->
                    sink.writeAll(input.source())
                } ?: throw IOException("Unable to read selected video URI.")
            }
        }
        return uploadMultipart(
            accessToken = accessToken,
            parentId = parentId,
            fileName = fileName,
            mimeType = mimeType,
            payloadBody = streamBody
        )
    }

    fun readFileTextByName(
        accessToken: String,
        parentId: String,
        fileName: String
    ): String? {
        val safeName = fileName.replace("'", "\\'")
        val fileId = findFileIdByQuery(
            accessToken,
            "name = '$safeName' and '$parentId' in parents and trashed = false"
        ) ?: return null

        val req = Request.Builder()
            .url("$DRIVE_API_BASE/files/$fileId?alt=media")
            .header("Authorization", "Bearer $accessToken")
            .get()
            .build()

        httpClient.newCall(req).execute().use { resp ->
            if (resp.code == 404) return null
            val text = resp.body?.string()
            if (!resp.isSuccessful) {
                throw IOException("Drive file read failed (${resp.code})")
            }
            return text
        }
    }

    fun downloadFileByName(
        accessToken: String,
        parentId: String,
        fileName: String,
        allowedDestDir: File,
        destFileName: String
    ): File? {
        val safeDestName = sanitizeFileName(destFileName)
        val baseDirCanonical = allowedDestDir.apply { mkdirs() }.canonicalPath
        val target = File(allowedDestDir, safeDestName)
        if (!target.canonicalPath.startsWith("$baseDirCanonical${File.separator}")) {
            throw SecurityException("Destination path escaped allowed render directory.")
        }

        val safeName = fileName.replace("'", "\\'")
        val fileId = findFileIdByQuery(
            accessToken,
            "name = '$safeName' and '$parentId' in parents and trashed = false"
        ) ?: return null

        val req = Request.Builder()
            .url("$DRIVE_API_BASE/files/$fileId?alt=media")
            .header("Authorization", "Bearer $accessToken")
            .get()
            .build()

        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("Drive download failed (${resp.code})")
            }
            val body = resp.body ?: throw IOException("Empty Drive response body.")
            target.outputStream().use { out ->
                body.byteStream().copyTo(out)
            }
        }
        return target
    }

    private fun uploadMultipart(
        accessToken: String,
        parentId: String,
        fileName: String,
        mimeType: String,
        payloadBody: RequestBody
    ): String {
        val metadataJson = JSONObject().apply {
            put("name", fileName)
            put("mimeType", mimeType)
            put("parents", org.json.JSONArray().put(parentId))
        }.toString()

        val multipartBody = MultipartBody.Builder()
            .setType("multipart/related".toMediaType())
            .addPart(metadataJson.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .addPart(payloadBody)
            .build()

        val req = Request.Builder()
            .url("$DRIVE_UPLOAD_BASE/files?uploadType=multipart&fields=id")
            .header("Authorization", "Bearer $accessToken")
            .post(multipartBody)
            .build()

        httpClient.newCall(req).execute().use { resp ->
            val bodyStr = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IOException("Drive upload failed (${resp.code}): ${bodyStr.take(240)}")
            }
            return JSONObject(bodyStr).getString("id")
        }
    }

    private fun findFileIdByQuery(accessToken: String, query: String): String? {
        val encodedQ = URLEncoder.encode(query, "UTF-8")
        val url = "$DRIVE_API_BASE/files?q=$encodedQ&orderBy=modifiedTime%20desc&pageSize=1&fields=files(id,name)"
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $accessToken")
            .get()
            .build()

        httpClient.newCall(req).execute().use { resp ->
            val bodyStr = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IOException("Drive search failed (${resp.code}): ${bodyStr.take(240)}")
            }
            val files = JSONObject(bodyStr).optJSONArray("files") ?: return null
            if (files.length() == 0) return null
            return files.getJSONObject(0).getString("id")
        }
    }

    companion object {
        fun sanitizeFileName(raw: String): String {
            return raw.replace(Regex("[^a-zA-Z0-9._\\-]"), "_")
                .trim('.', '_')
                .ifBlank { "render_output.mp4" }
                .take(96)
        }
    }
}
