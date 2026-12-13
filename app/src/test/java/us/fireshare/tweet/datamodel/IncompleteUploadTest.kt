package us.fireshare.tweet.datamodel

import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Test
import us.fireshare.tweet.HproseInstance.IncompleteUpload

/** Drafts are stored with Gson; the uploaded attachments must survive the round trip. */
class IncompleteUploadTest {
    private val gson = Gson()

    @Test
    fun uploadedAttachmentsSurviveSaveAndLoad() {
        val image = MimeiFileType("cid-1", MediaType.Image, 2048L, "a.jpg", 1L, 1.5f)
        val draft = IncompleteUpload(
            workId = "w1",
            tweetContent = "hi",
            attachmentUris = listOf("content://a", "content://b"),
            isPrivate = false,
            timestamp = 1L,
            uploadedAttachments = mapOf("content://a" to image)
        )

        val loaded = gson.fromJson(gson.toJson(draft), IncompleteUpload::class.java)

        assertEquals(mapOf("content://a" to image), loaded.uploadedAttachments)
        assertEquals(MediaType.Image, loaded.uploadedAttachments["content://a"]?.type)
    }
}
