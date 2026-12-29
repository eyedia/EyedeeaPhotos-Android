package com.eyediatech.eyedeeaphotos.util

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.eyediatech.eyedeeaphotos.api.RetrofitClient
import com.eyediatech.eyedeeaphotos.data.AppDatabase
import com.eyediatech.eyedeeaphotos.data.QueuedPhoto
import com.eyediatech.eyedeeaphotos.repository.AuthRepository
import com.eyediatech.eyedeeaphotos.repository.PhotoRepository
import com.eyediatech.eyedeeaphotos.utils.FileLogger
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File

class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    private val authRepository = AuthRepository(context)
    private val photoRepository = PhotoRepository(AppDatabase.getDatabase(context).photoDao())

    private suspend fun setupForegroundInfo() {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            val channel = android.app.NotificationChannel(
                "SyncChannel",
                "Photo Sync",
                android.app.NotificationManager.IMPORTANCE_LOW
            )
            val manager = applicationContext.getSystemService(android.content.Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
            manager.createNotificationChannel(channel)
        }

        val notification = androidx.core.app.NotificationCompat.Builder(applicationContext, "SyncChannel")
            .setContentTitle("Syncing Photos")
            .setContentText("Uploading photos in the background")
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setOngoing(true)
            .build()
            
        val foregroundInfo = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            androidx.work.ForegroundInfo(2, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            androidx.work.ForegroundInfo(2, notification)
        }
        
        try {
            setForeground(foregroundInfo)
        } catch (e: Exception) {
            FileLogger.e("SyncWorker", "Failed to set foreground", e)
        }
    }

    private fun ensureUserNotifyChannel() {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            val channel = android.app.NotificationChannel(
                "UploadStatusChannel",
                "Upload Status",
                android.app.NotificationManager.IMPORTANCE_DEFAULT
            )
            val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
            manager.createNotificationChannel(channel)
        }
    }

    private fun notifyUserVisibleFailure(title: String, message: String) {
        try {
            ensureUserNotifyChannel()
            val notification = androidx.core.app.NotificationCompat.Builder(applicationContext, "UploadStatusChannel")
                .setContentTitle(title)
                .setContentText(message)
                .setStyle(androidx.core.app.NotificationCompat.BigTextStyle().bigText(message))
                .setSmallIcon(android.R.drawable.stat_notify_error)
                .setAutoCancel(true)
                .build()
            val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
            manager.notify(3011, notification)
        } catch (e: Exception) {
            FileLogger.e("SyncWorker", "Failed to show failure notification", e)
        }
    }

    private fun notifyUserVisibleSuccess(title: String, message: String) {
        try {
            ensureUserNotifyChannel()
            val notification = androidx.core.app.NotificationCompat.Builder(applicationContext, "UploadStatusChannel")
                .setContentTitle(title)
                .setContentText(message)
                .setStyle(androidx.core.app.NotificationCompat.BigTextStyle().bigText(message))
                .setSmallIcon(android.R.drawable.stat_sys_upload_done)
                .setAutoCancel(true)
                .build()
            val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
            manager.notify(3012, notification)
        } catch (e: Exception) {
            FileLogger.e("SyncWorker", "Failed to show success notification", e)
        }
    }

    override suspend fun doWork(): Result {
        FileLogger.d("SyncWorker", "Sync starting...")
        setupForegroundInfo()
        
        val token = authRepository.getToken() ?: return Result.failure()
        val authHeader = "Bearer $token"
        val householdId = authRepository.getHouseholdId() ?: return Result.failure()
        var sourceId = authRepository.getSourceId()

        if (sourceId == null) {
            val response = RetrofitClient.instance.getSources(authHeader, householdId)
            if (response.isSuccessful && !response.body().isNullOrEmpty()) {
                sourceId = response.body()!![0].id
            } else {
                return Result.failure()
            }
        }

        val photosToUpload = photoRepository.getPhotosToUpload()
        if (photosToUpload.isEmpty()) {
            FileLogger.d("SyncWorker", "No photos to upload")
            return Result.success()
        }
        
        // Check if we are in a block period due to 409 UPLOAD_ALLOWANCE_EXHAUSTED
        if (UploadAllowance.isResumeWindowActive(applicationContext)) {
            FileLogger.w("SyncWorker", "Uploads are blocked until ${UploadAllowance.storedResumeAt(applicationContext)}")
            return Result.success() // Wait for next scheduled sync
        }

        try {
            // If the worker was cancelled or failed previously, some might be stuck in UPLOADING
            photoRepository.resetUploadingStatus()

            // 1. Quota Check
            FileLogger.d("SyncWorker", "Checking quota for Household: $householdId, Source: $sourceId")
            val quotaResponse = RetrofitClient.instance.getQuotaSummary(authHeader, householdId, sourceId!!)
            
            if (!quotaResponse.isSuccessful) {
                FileLogger.e("SyncWorker", "Quota check failed: ${quotaResponse.code()} - ${quotaResponse.errorBody()?.string()}")
                return Result.retry()
            }
            
            if (quotaResponse.body()?.data?.hasQuota == false) {
                FileLogger.w("SyncWorker", "No quota available for upload")
                return Result.success()
            }

            // Determine folder name based on user
            val username = authRepository.getUsername() ?: "user"
            val prefix = username.filter { it.isLetterOrDigit() }.take(6).lowercase()
            val folderName = if (prefix.isNotEmpty()) "${prefix}_droid" else "android"

            val (curatedPhotos, rawPhotos) = photosToUpload.partition { it.destinationAlbum != null }

            var failedCount = 0

            // 2. Upload raw photos, one per request and a few at a time
            if (rawPhotos.isNotEmpty()) {
                FileLogger.d("SyncWorker", "Starting upload of ${rawPhotos.size} raw photos")
                val run = uploadInParallel(rawPhotos) { photo ->
                    uploadPhoto(photo, token, householdId, sourceId, folderName, isRaw = true)
                }
                FileLogger.d("SyncWorker", "Raw upload finished: ${run.uploaded.size} uploaded, ${run.failedCount} failed")
                // The server organizes what arrived on its own if this run ends early.
                run.stopError?.let { throw it }
                failedCount += run.failedCount

                // 3. Explicit Scan Trigger for Raw
                if (run.uploaded.isNotEmpty()) {
                    triggerRawScan(token, householdId, sourceId, run.uploaded.size)
                }
            }

            // 4. Upload curated photos
            if (curatedPhotos.isNotEmpty()) {
                val byAlbum = curatedPhotos.groupBy { it.destinationAlbum!! }
                for ((albumPath, albumPhotos) in byAlbum) {
                    FileLogger.d("SyncWorker", "Starting upload of ${albumPhotos.size} curated photos to $albumPath")
                    val run = uploadInParallel(albumPhotos) { photo ->
                        uploadPhoto(photo, token, householdId, sourceId, albumPath, isRaw = false)
                    }
                    FileLogger.d("SyncWorker", "Curated upload finished: ${run.uploaded.size} uploaded, ${run.failedCount} failed")

                    // Uploaded photos have left the queue, so this is the only chance to analyze them.
                    val uploadedFiles = run.uploaded.flatten()
                    if (uploadedFiles.isNotEmpty()) {
                        try {
                            triggerCuratedAnalysis(token, householdId, sourceId, albumPath, uploadedFiles)
                        } catch (e: java.io.IOException) {
                            // Report why the upload stopped, not this follow-up failure.
                            throw run.stopError ?: e
                        }
                    }
                    run.stopError?.let { throw it }
                    failedCount += run.failedCount
                }
            }

            if (failedCount > 0) {
                FileLogger.w("SyncWorker", "$failedCount photo(s) failed, will retry later")
                return Result.retry()
            }
            return Result.success()
        } catch (e: AllowanceExhaustedException) {
            FileLogger.w("SyncWorker", "Allowance exhausted, stopping sync")
            return Result.success()
        } catch (e: LimitExceededException) {
            FileLogger.w("SyncWorker", "Limit exceeded, will retry later")
            return Result.retry()
        } catch (e: Exception) {
            FileLogger.e("SyncWorker", "Sync exception occurred", e)
            return Result.retry()
        }
    }

    private suspend fun triggerRawScan(token: String, householdId: String, sourceId: String, uploadedCount: Int) {
        FileLogger.d("SyncWorker", "Triggering scan for raw processing...")
        val scanResponse = RetrofitClient.instance.triggerScan(
            "Bearer $token", householdId, sourceId, "raw", "background", 4
        )
        FileLogger.d("SyncWorker", "Scan trigger result: ${scanResponse.code()}")
        if (!scanResponse.isSuccessful) {
            val errorBody = scanResponse.errorBody()?.string().orEmpty()
            FileLogger.e("SyncWorker", "Scan trigger failed: ${scanResponse.code()} $errorBody")
            notifyUserVisibleFailure(
                title = "Could not organize photos",
                message = "Your photos uploaded, but we couldn't start organizing them. Open Upload and tap Auto Curate, or try Sync again later."
            )
        } else {
            notifyUserVisibleSuccess(
                title = "Photos uploaded",
                message = "Uploaded $uploadedCount photo(s). Organizing them in the background."
            )
        }
    }

    /** Sends one photo and records its result in the queue. Runs for several photos at once. */
    private suspend fun uploadPhoto(
        photo: QueuedPhoto,
        token: String,
        householdId: String,
        sourceId: String,
        folderName: String,
        isRaw: Boolean
    ): UploadOutcome<List<com.eyediatech.eyedeeaphotos.data.UploadedFile>> {
        val file = File(photo.internalPath)
        if (!file.exists() || file.length() <= 0L) {
            if (file.exists()) {
                FileLogger.w("SyncWorker", "Skipping empty file: ${file.name}")
                file.delete()
            }
            photoRepository.delete(photo)
            return UploadOutcome.Skipped
        }

        val textType = "text/plain".toMediaTypeOrNull()
        val photoPart = MultipartBody.Part.createFormData(
            "photos", file.name, file.asRequestBody("image/*".toMediaTypeOrNull())
        )
        // Raw photos go to "raw" with the user's folder in the path. Curated photos go straight to their album.
        val folderPath = (if (isRaw) "raw" else folderName).toRequestBody(textType)
        val relativePath = (if (isRaw) "$folderName/${file.name}" else file.name).toRequestBody(textType)
        // Always "false": the scan is triggered once, after every photo is sent.
        val scanAfterUpload = "false".toRequestBody(textType)

        photoRepository.updateStatus(photo.id, "UPLOADING")
        try {
            val response = RetrofitClient.instance.uploadPhotos(
                "Bearer $token", householdId, sourceId, folderPath, scanAfterUpload,
                listOf(photoPart), arrayOf(relativePath)
            )
            FileLogger.d("SyncWorker", "Upload of ${file.name}: ${response.code()}")

            if (response.isSuccessful) {
                file.delete()
                photoRepository.delete(photo)
                return UploadOutcome.Uploaded(response.body()?.uploaded ?: emptyList())
            }

            val errorBody = response.errorBody()?.string() ?: "Unknown error"
            FileLogger.e("SyncWorker", "Upload of ${file.name} failed: ${response.code()} $errorBody")
            val refusal = classifyUploadRefusal(response.code(), errorBody)
            if (refusal == UploadRefusal.ALLOWANCE_EXHAUSTED) {
                blockUntilAllowanceResumes(errorBody)
            }
            photoRepository.updateStatus(photo.id, refusal.queueStatus)
            return when (refusal) {
                UploadRefusal.ALLOWANCE_EXHAUSTED -> UploadOutcome.StopAll(AllowanceExhaustedException())
                UploadRefusal.LIMIT_EXCEEDED -> UploadOutcome.StopAll(LimitExceededException())
                UploadRefusal.PHOTO -> UploadOutcome.PhotoRejected("Upload refused: $errorBody")
                UploadRefusal.SERVER -> UploadOutcome.ServerFailed("Upload failed: $errorBody")
            }
        } catch (e: java.io.IOException) {
            FileLogger.e("SyncWorker", "Connection failed while uploading ${file.name}", e)
            photoRepository.updateStatus(photo.id, "PENDING")
            return UploadOutcome.NetworkFailed(e)
        }
    }

    private fun blockUntilAllowanceResumes(errorBody: String) {
        val status = UploadAllowance.parse(errorBody)
        if (status.uploadsEnabled != true) {
            UploadAllowance.saveResumeAt(applicationContext, status.uploadResumeAt)
            notifyUserVisibleFailure(
                title = "Upload allowance exhausted",
                message = UploadAllowance.blockedMessage(status.uploadResumeAt)
            )
        }
    }

    class AllowanceExhaustedException : Exception("Upload allowance exhausted")
    class LimitExceededException : Exception("Limit exceeded")

    private suspend fun triggerCuratedAnalysis(
        token: String, 
        householdId: String, 
        sourceId: String, 
        albumPath: String, 
        uploadedFiles: List<com.eyediatech.eyedeeaphotos.data.UploadedFile>
    ) {
        val isoFormat = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", java.util.Locale.US)
        isoFormat.timeZone = java.util.TimeZone.getTimeZone("UTC")
        val generatedAt = isoFormat.format(java.util.Date())
        val idempotencyKey = "curated-${System.currentTimeMillis()}-android"

        val curatedFiles = uploadedFiles.mapIndexed { index, file ->
            val mimeType = if (file.name.lowercase().endsWith(".png")) "image/png" else "image/jpeg"
            com.eyediatech.eyedeeaphotos.data.CuratedUploadFile(
                id = "file_${index + 1}",
                relative_path = file.name,
                name = file.name,
                size_bytes = file.size,
                mime_type = mimeType,
                last_modified_ms = null,
                sha256_hash = null,
                source = "new_upload",
                status = "accepted",
                skip_reason = null
            )
        }

        val summary = com.eyediatech.eyedeeaphotos.data.CuratedUploadSummary(
            total_files = curatedFiles.size,
            uploaded_count = curatedFiles.size,
            skipped_count = 0,
            by_skip_reason = emptyMap()
        )

        val uploadId = "upload_1"
        val curatedUpload = com.eyediatech.eyedeeaphotos.data.CuratedUpload(
            id = uploadId,
            destination_path = albumPath,
            summary = summary,
            files = curatedFiles
        )

        val topLevel = com.eyediatech.eyedeeaphotos.data.CuratedRequestTopLevel(
            schema_version = "curated-request-v1",
            idempotency_key = idempotencyKey,
            generated_at = generatedAt,
            household_id = householdId.toLong(),
            source_id = sourceId.toLong(),
            dir_type = "curated",
            process_count = 4,
            insert_into_db = true,
            current_folder_path = albumPath
        )

        val curatedRequest = com.eyediatech.eyedeeaphotos.data.CuratedRequest(
            top_level = topLevel,
            uploads = listOf(curatedUpload),
            operations = emptyList()
        )

        val request = com.eyediatech.eyedeeaphotos.data.BulkOperationsRequest(
            schema_version = "curated-request-v1",
            job_code = "analyze_photos_curated",
            idempotency_key = idempotencyKey,
            generated_at = generatedAt,
            household_id = householdId.toLong(),
            source_id = sourceId.toLong(),
            dir_type = "curated",
            process_count = 4,
            insert_into_db = true,
            curated_request = curatedRequest
        )

        val response = RetrofitClient.instance.bulkOperations(
            "Bearer $token", householdId, sourceId, request
        )

        FileLogger.d("SyncWorker", "Trigger curated analysis response code: ${response.code()}")
        if (!response.isSuccessful) {
            FileLogger.e("SyncWorker", "Trigger curated analysis failed: ${response.errorBody()?.string()}")
        }
    }
}
