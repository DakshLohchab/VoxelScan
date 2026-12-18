package com.example.spatial

import com.squareup.moshi.JsonClass
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.logging.HttpLoggingInterceptor
import retrofit2.Retrofit
import retrofit2.converter.moshi.MoshiConverterFactory
import retrofit2.http.Multipart
import retrofit2.http.POST
import retrofit2.http.Part
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit

@JsonClass(generateAdapter = true)
data class CloudReconstructionJobResponse(
    val jobId: String,
    val status: String,
    val pipeline: String,
    val message: String,
    val estimatedMinutes: Int
)

/**
 * Retrofit contract for uploading raw scan capture assets (MP4 video + poses.json trajectory + .ply seed)
 * to an external 3D Gaussian Splatting / photogrammetry backend.
 */
interface CloudReconstructionService {
    @Multipart
    @POST("v1/reconstructions/gaussian-splat")
    suspend fun uploadScanTrajectory(
        @Part("scan_id") scanId: RequestBody,
        @Part("room_title") roomTitle: RequestBody,
        @Part posesJson: MultipartBody.Part,
        @Part plySeed: MultipartBody.Part?,
        @Part rawVideoMp4: MultipartBody.Part?
    ): CloudReconstructionJobResponse
}

class CloudReconstructionRepository(
    baseUrl: String = DEFAULT_STUB_BASE_URL,
    private val useLocalStubInterceptor: Boolean = (baseUrl == DEFAULT_STUB_BASE_URL)
) {
    private val moshi = Moshi.Builder()
        .addLast(KotlinJsonAdapterFactory())
        .build()

    private val stubInterceptor = Interceptor { chain ->
        if (!useLocalStubInterceptor) {
            return@Interceptor chain.proceed(chain.request())
        }
        val jobId = "gsplat_${UUID.randomUUID().toString().take(8)}"
        val payload = """
            {
              "jobId": "$jobId",
              "status": "DEMO_OFFLINE_STUB",
              "pipeline": "3DGS-Photogrammetry (Demo/Offline)",
              "message": "Demo/Offline mode: packaged poses.json & PLY seed locally without remote upload. Configure a real GPU server URL to process on your backend.",
              "estimatedMinutes": 4
            }
        """.trimIndent()
        Response.Builder()
            .request(chain.request())
            .protocol(Protocol.HTTP_1_1)
            .code(202)
            .message("Accepted (Demo/Offline Stub)")
            .body(payload.toResponseBody("application/json".toMediaType()))
            .build()
    }

    private val okHttpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .addInterceptor(stubInterceptor)
        .addInterceptor(HttpLoggingInterceptor().apply {
            level = HttpLoggingInterceptor.Level.BASIC
        })
        .build()

    private val api: CloudReconstructionService = Retrofit.Builder()
        .baseUrl(baseUrl)
        .client(okHttpClient)
        .addConverterFactory(MoshiConverterFactory.create(moshi))
        .build()
        .create(CloudReconstructionService::class.java)

    suspend fun enqueueGaussianSplatUpload(
        scanId: String,
        roomTitle: String,
        posesFile: File?,
        plyFile: File?,
        videoMp4File: File? = null
    ): Result<CloudReconstructionJobResponse> {
        return try {
            val posesPart = if (posesFile != null && posesFile.exists()) {
                MultipartBody.Part.createFormData(
                    name = "poses_json",
                    filename = posesFile.name,
                    body = posesFile.asRequestBody("application/json".toMediaType())
                )
            } else {
                MultipartBody.Part.createFormData(
                    name = "poses_json",
                    filename = "${scanId}_poses.json",
                    body = """{"scanId":"$scanId","poses":[]}""".toRequestBody("application/json".toMediaType())
                )
            }

            val plyPart = plyFile?.takeIf { it.exists() }?.let { file ->
                MultipartBody.Part.createFormData(
                    name = "ply_seed",
                    filename = file.name,
                    body = file.asRequestBody("application/octet-stream".toMediaType())
                )
            }

            val videoPart = videoMp4File?.takeIf { it.exists() }?.let { file ->
                MultipartBody.Part.createFormData(
                    name = "video_mp4",
                    filename = file.name,
                    body = file.asRequestBody("video/mp4".toMediaType())
                )
            }

            val response = api.uploadScanTrajectory(
                scanId = scanId.toRequestBody("text/plain".toMediaType()),
                roomTitle = roomTitle.toRequestBody("text/plain".toMediaType()),
                posesJson = posesPart,
                plySeed = plyPart,
                rawVideoMp4 = videoPart
            )
            Result.success(response)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    companion object {
        const val DEFAULT_STUB_BASE_URL = "https://api.voxelscan.local/"
    }
}
