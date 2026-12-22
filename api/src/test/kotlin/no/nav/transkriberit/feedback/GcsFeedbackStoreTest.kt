package no.nav.transkriberit.feedback

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.net.InetSocketAddress
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class GcsFeedbackStoreTest {
    private val requests = mutableListOf<Triple<String, String, String>>()
    private var uploadStatus = 200
    private var existingFingerprint = "abc"
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            val body = exchange.requestBody.readAllBytes().toString(Charsets.UTF_8)
            requests += Triple("${exchange.requestMethod} ${exchange.requestURI}", exchange.requestHeaders.getFirst("Authorization"), body)
            val (status, answer) = if (exchange.requestMethod == "POST") uploadStatus to "{}"
            else 200 to """{"metadata": {"fingerprint": "$existingFingerprint", "schema_version": "1"}}"""
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, answer.length.toLong())
            exchange.responseBody.use { it.write(answer.toByteArray()) }
        }
        start()
    }
    private val store = GcsFeedbackStore("feedback-bucket", "http://127.0.0.1:${server.address.port}") { "token" }

    @AfterEach
    fun stop() = server.stop(0)

    @Test
    fun `creates the object only if it does not exist, with the fingerprint as metadata`() {
        store.save("case", """{"rating":4}""", "abc")
        val (request, auth, body) = requests.single()
        assertEquals("POST /upload/storage/v1/b/feedback-bucket/o?uploadType=multipart&ifGenerationMatch=0", request)
        assertEquals("Bearer token", auth)
        assertTrue("""{"name":"cases/case.json","contentType":"application/json","metadata":{"fingerprint":"abc","schema_version":"1"}}""" in body)
        assertTrue("\r\n\r\n{\"rating\":4}\r\n--" in body)
    }

    @Test
    fun `an existing object is a retry when the fingerprint matches and a conflict otherwise`() {
        uploadStatus = 412
        store.save("case", "{}", "abc")
        assertEquals("GET /storage/v1/b/feedback-bucket/o/cases%2Fcase.json", requests.last().first)
        existingFingerprint = "other"
        assertThrows<FeedbackConflictException> { store.save("case", "{}", "abc") }
    }

    @Test
    fun `other storage errors propagate`() {
        uploadStatus = 403
        assertThrows<Exception> { store.save("case", "{}", "abc") }
        assertEquals(1, requests.size)
    }
}
