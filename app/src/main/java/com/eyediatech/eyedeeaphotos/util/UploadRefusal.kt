package com.eyediatech.eyedeeaphotos.util

/** Why the server refused an upload, and the queue status the photo gets. */
enum class UploadRefusal(val queueStatus: String) {
    ALLOWANCE_EXHAUSTED("PENDING"),
    LIMIT_EXCEEDED("PENDING"),

    /** Only this photo is affected: empty, too large, or not a supported image. */
    PHOTO("FAILED"),

    /** Anything else. It may affect every photo. */
    SERVER("FAILED")
}

private val errorCodePattern = Regex(""""code"\s*:\s*"([A-Z_]+)"""")

fun classifyUploadRefusal(httpStatus: Int, body: String?): UploadRefusal {
    val codes = errorCodePattern.findAll(body.orEmpty()).map { it.groupValues[1] }.toSet()
    return when {
        httpStatus == 409 && "UPLOAD_ALLOWANCE_EXHAUSTED" in codes -> UploadRefusal.ALLOWANCE_EXHAUSTED
        (httpStatus == 503 || httpStatus == 429) && "LIMIT_EXCEEDED" in codes -> UploadRefusal.LIMIT_EXCEEDED
        httpStatus == 400 || httpStatus == 413 || httpStatus == 415 -> UploadRefusal.PHOTO
        else -> UploadRefusal.SERVER
    }
}
