package com.eyediatech.eyedeeaphotos.util

import org.junit.Assert.assertEquals
import org.junit.Test

class UploadRefusalTest {
    @Test
    fun classifiesServerReplies() {
        assertEquals(
            UploadRefusal.ALLOWANCE_EXHAUSTED,
            classifyUploadRefusal(409, """{"error":"x","code":"UPLOAD_ALLOWANCE_EXHAUSTED"}""")
        )
        assertEquals(UploadRefusal.LIMIT_EXCEEDED, classifyUploadRefusal(503, """{"code": "LIMIT_EXCEEDED"}"""))
        assertEquals(UploadRefusal.LIMIT_EXCEEDED, classifyUploadRefusal(429, """{"code":"LIMIT_EXCEEDED"}"""))
        assertEquals(UploadRefusal.SERVER, classifyUploadRefusal(409, """{"code":"STORAGE_QUOTA_EXCEEDED"}"""))
        assertEquals(UploadRefusal.PHOTO, classifyUploadRefusal(413, "<html>too large</html>"))
        assertEquals(UploadRefusal.PHOTO, classifyUploadRefusal(400, """{"code":"EMPTY_FILE"}"""))
        assertEquals(UploadRefusal.SERVER, classifyUploadRefusal(502, null))
    }

    @Test
    fun photosHeldByALimitStayInTheQueue() {
        assertEquals("PENDING", UploadRefusal.ALLOWANCE_EXHAUSTED.queueStatus)
        assertEquals("PENDING", UploadRefusal.LIMIT_EXCEEDED.queueStatus)
    }
}
