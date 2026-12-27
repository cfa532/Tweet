package us.fireshare.tweet.service

import java.io.File
import java.io.InputStream
import java.net.ServerSocket
import java.net.SocketTimeoutException
import kotlin.concurrent.thread
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import us.fireshare.tweet.video.asStreamingRequestBody
import us.fireshare.tweet.video.await

class UploadDeadlineTest {
    private fun clock() = System.nanoTime() / 1_000_000
    private fun deadline(budgetMs: Int) = UploadDeadline(budgetMs, ::clock)
    private suspend fun stage() = currentCoroutineContext()[UploadDeadline]!!

    @Test
    fun slowProgressingUploadOutlastsItsBudget() = runBlocking {
        val start = clock()
        val sent = deadline(400).run {
            for (chunk in 1L..6L) {
                delay(200)
                stage().progressed("upload_ipfs", chunk)
            }
            6
        }
        assertEquals(6, sent)
        assertTrue(clock() - start >= 1_200)
    }

    @Test
    fun runningConversionOutlastsTheBudget() = runBlocking {
        val cid = deadline(400).run {
            repeat(4) {
                delay(200)
                stage().progressed()
            }
            "cid"
        }
        assertEquals("cid", cid)
    }

    @Test
    fun stalledUploadExpires() {
        val start = clock()
        assertThrows(SocketTimeoutException::class.java) {
            runBlocking {
                deadline(400).run {
                    stage().progressed("upload_ipfs", 1)
                    delay(10_000)
                }
            }
        }
        assertTrue(clock() - start < 3_000)
    }

    @Test
    fun resentBytesAreNotProgress() {
        assertThrows(SocketTimeoutException::class.java) {
            runBlocking {
                deadline(400).run {
                    stage().progressed("upload_ipfs", 6)
                    for (resent in 1L..6L) {
                        delay(150)
                        stage().progressed("upload_ipfs", resent)
                    }
                }
            }
        }
    }

    @Test
    fun expiredStageStaysExpired() {
        var time = 0L
        val stage = UploadDeadline(100) { time }
        time = 100
        stage.progressed()
        stage.progressed("upload_ipfs", 1)
        assertThrows(SocketTimeoutException::class.java) { stage.remainingMillis() }
    }

    @Test
    fun failureAndNullResultPassThrough() {
        assertThrows(IllegalStateException::class.java) {
            runBlocking { deadline(400).run { error("rejected") } }
        }
        assertEquals(null, runBlocking { deadline(400).run<String?> { null } })
    }

    @Test
    fun slowZipTransferOutlastsItsBudget() {
        val start = clock()
        assertEquals("stored", sendZip(budgetMs = 700) { input, length ->
            val buffer = ByteArray(1024 * 1024)
            var left = length
            while (left > 0) {
                left -= input.readNBytes(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                Thread.sleep(100)
            }
        })
        assertTrue(clock() - start > 1_400)
    }

    @Test
    fun stalledZipTransferIsCancelled() {
        val start = clock()
        assertThrows(SocketTimeoutException::class.java) {
            sendZip(budgetMs = 700) { input, _ ->
                input.readNBytes(1024 * 1024)
                Thread.sleep(6_000)
            }
        }
        assertTrue(clock() - start < 4_000)
    }

    /** Sends a 24 MiB file to a local server whose [receive] sets the pace. */
    private fun sendZip(budgetMs: Int, receive: (InputStream, Long) -> Unit): String {
        val file = File.createTempFile("upload", ".zip")
        try {
            file.outputStream().use { out -> repeat(24) { out.write(ByteArray(1024 * 1024)) } }
            ServerSocket(0).use { server ->
                thread(isDaemon = true) {
                    runCatching {
                        server.accept().use { socket ->
                            val input = socket.getInputStream()
                            val header = StringBuilder()
                            while (!header.endsWith("\r\n\r\n")) header.append(input.read().toChar())
                            receive(input, file.length())
                            socket.getOutputStream().write(
                                "HTTP/1.1 200 OK\r\nContent-Length: 6\r\n\r\nstored".toByteArray())
                        }
                    }
                }
                return runBlocking {
                    deadline(budgetMs).run {
                        val stage = stage()
                        val request = Request.Builder().url("http://127.0.0.1:${server.localPort}/")
                            .post(file.asStreamingRequestBody { stage.progressed("process-zip", it) }).build()
                        OkHttpClient().newCall(request).await { it.body.string() }
                    }
                }
            }
        } finally {
            file.delete()
        }
    }
}
