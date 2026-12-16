package dev.androidfly.engine.realtime

import com.google.gson.JsonParser
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Fake keys and HTTP connections exercise the saved-key transport without contacting a provider. */
class OpenAiApiKeyTest {
    private val firstKey = "sk-proj-test_1234567890abcdef"
    private val secondKey = "sk-proj-test_0987654321abcdef"
    private val offer = "v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\nm=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\n"
    private val answer = "v=0\r\no=- 2 2 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\nm=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\n"
    private val profile = RealtimeProfile(model = "fixture-realtime-model", useApiKey = true)

    @Test
    fun `project keys are validated and redacted`() {
        for (value in listOf(firstKey, "sk-" + "a".repeat(16), "sk-" + "a".repeat(509))) {
            val parsed = OpenAiApiKey.parse(value)
            assertNotNull(parsed)
            assertEquals(value, parsed!!.bytes().toString(Charsets.UTF_8))
            assertFalse(parsed.toString().contains(value))
        }
        for (value in listOf(
            "", "ek_temporary_client_secret", "sk-", "sk-" + "a".repeat(15),
            "sk-" + "a".repeat(510), "sk-admin-" + "a".repeat(32),
            " $firstKey", "$firstKey ", "$firstKey\n", "${firstKey}中", "${firstKey}.",
        )) {
            assertNull("Unexpected accepted credential length=${value.length}", OpenAiApiKey.parse(value))
        }
    }

    @Test
    fun `saved key sends one multipart request only to OpenAI`() = runBlocking {
        val factory = FakeFactory(Response(200, answer))
        val reads = AtomicInteger()
        val signaling = HttpsSignaling(factory::open, {
            reads.incrementAndGet()
            OpenAiApiKey.parse(firstKey)
        })

        assertNull(HttpsSignaling.validationError(profile))
        assertEquals(SignalResult.Answer(answer), signaling.exchange(profile, offer))
        assertEquals(1, reads.get())
        assertEquals(1, factory.openAttempts.get())
        val call = factory.requests.single()
        assertEquals(OPENAI_CALLS, call.url.toString())
        assertEquals("POST", call.requestMethod)
        assertEquals("Bearer $firstKey", call.headers["Authorization"])
        assertEquals("application/sdp", call.headers["Accept"])
        val contentType = call.headers.getValue("Content-Type")
        assertTrue(contentType.startsWith("multipart/form-data; boundary="))
        val boundary = contentType.substringAfter("boundary=")
        val body = call.body.toString("UTF-8")
        assertTrue(body.startsWith("--$boundary\r\n"))
        assertTrue(body.contains("name=\"sdp\"\r\nContent-Type: application/sdp\r\n\r\n$offer\r\n"))
        val sessionText = body.substringAfter("name=\"session\"\r\nContent-Type: application/json\r\n\r\n")
            .substringBefore("\r\n--$boundary--")
        val session = JsonParser.parseString(sessionText).asJsonObject
        assertEquals("realtime", session["type"].asString)
        assertEquals(profile.model, session["model"].asString)
        assertFalse(body.contains(firstKey))
        assertFalse(profile.toString().contains(firstKey))
        assertTrue(call.headers.filterKeys { it != "Authorization" }.values.none { it.contains(firstKey) })
        assertFalse(call.instanceFollowRedirects)
        assertFalse(call.useCaches)
        assertTrue(call.disconnected)
    }

    @Test
    fun `unsafe profiles are rejected before key access or network activity`() = runBlocking {
        val pairedCode = "af1_12345_${"a".repeat(64)}_${"b".repeat(64)}"
        val invalid = listOf(
            RealtimeProfile(),
            RealtimeProfile(token = "ek_other-credential"),
            RealtimeProfile(token = firstKey),
            profile.copy(provider = Provider.CUSTOM, endpoint = "https://service.invalid/calls"),
            profile.copy(provider = Provider.CUSTOM, endpoint = OPENAI_CALLS),
            profile.copy(endpoint = "https://service.invalid/calls"),
            profile.copy(endpoint = "$OPENAI_CALLS?token=private"),
            profile.copy(endpoint = OPENAI_CALLS.replace("https://", "http://")),
            profile.copy(token = "ek_other-credential"),
            profile.copy(token = firstKey),
            profile.copy(useUsb = true),
            profile.copy(useUsb = true, token = pairedCode),
            profile.copy(dataChannel = "other"),
            profile.copy(model = ""),
            profile.copy(model = "model\nnext"),
            profile.copy(model = firstKey),
            profile.copy(model = "ek_ephemeral"),
        )
        val reads = AtomicInteger()
        val factory = FakeFactory()
        val signaling = HttpsSignaling(factory::open, {
            reads.incrementAndGet()
            OpenAiApiKey.parse(firstKey)
        })
        for ((index, bad) in invalid.withIndex()) {
            val error = HttpsSignaling.validationError(bad)
            assertNotNull("Unexpected valid profile $index: $bad", error)
            val result = signaling.exchange(bad, offer)
            assertTrue(result is SignalResult.Failure)
            assertFalse((result as SignalResult.Failure).message.contains(firstKey))
            assertFalse(result.message.contains(pairedCode))
        }
        assertEquals(0, reads.get())
        assertEquals(0, factory.openAttempts.get())
    }

    @Test
    fun `empty and oversized offers fail before the saved key is read`() = runBlocking {
        val reads = AtomicInteger()
        val factory = FakeFactory()
        val signaling = HttpsSignaling(factory::open, {
            reads.incrementAndGet()
            OpenAiApiKey.parse(firstKey)
        })
        for (invalidOffer in listOf("", "  ", "a".repeat(256 * 1024 + 1), "中".repeat(100 * 1024))) {
            assertTrue(signaling.exchange(profile, invalidOffer) is SignalResult.Failure)
        }
        assertEquals(0, reads.get())
        assertEquals(0, factory.openAttempts.get())
    }

    @Test
    fun `missing or unreadable key fails closed without leaking exception text`() = runBlocking {
        val factory = FakeFactory()
        val missing = HttpsSignaling(factory::open, { null }).exchange(profile, offer)
        assertTrue(missing is SignalResult.Failure)
        assertFalse((missing as SignalResult.Failure).message.contains(firstKey))

        val unreadable = HttpsSignaling(factory::open, {
            throw IllegalStateException("private key $firstKey")
        }).exchange(profile, offer)
        assertTrue(unreadable is SignalResult.Failure)
        assertFalse((unreadable as SignalResult.Failure).message.contains(firstKey))
        assertEquals(0, factory.openAttempts.get())
    }

    @Test
    fun `rejected key replacement and deletion take effect on subsequent calls`() = runBlocking {
        val factory = FakeFactory(Response(401, "rejected"), Response(200, answer))
        val reads = AtomicInteger()
        var current: String? = firstKey
        val signaling = HttpsSignaling(factory::open, {
            reads.incrementAndGet()
            current?.let(OpenAiApiKey::parse)
        })
        assertTrue(signaling.exchange(profile, offer) is SignalResult.Failure)
        current = secondKey
        assertEquals(SignalResult.Answer(answer), signaling.exchange(profile, offer))
        current = null
        assertTrue(signaling.exchange(profile, offer) is SignalResult.Failure)
        assertEquals(3, reads.get())
        assertEquals(2, factory.openAttempts.get())
        assertEquals("Bearer $firstKey", factory.requests[0].headers["Authorization"])
        assertEquals("Bearer $secondKey", factory.requests[1].headers["Authorization"])
        assertTrue(factory.requests.all { it.disconnected })
    }

    @Test
    fun `server denials and redirects do not expose the saved key or follow the redirect`() = runBlocking {
        for (status in listOf(401, 403, 307, 429, 500)) {
            val factory = FakeFactory(Response(status, "private provider text $firstKey"))
            val signaling = HttpsSignaling(factory::open, { OpenAiApiKey.parse(firstKey) })
            val result = signaling.exchange(profile, offer)
            assertTrue(result is SignalResult.Failure)
            val message = (result as SignalResult.Failure).message
            assertFalse(message.contains(firstKey))
            assertFalse(message.contains("private provider text"))
            if (status == 401 || status == 403) {
                assertFalse(message.contains("client secret", ignoreCase = true))
            }
            assertEquals(1, factory.openAttempts.get())
            assertEquals(OPENAI_CALLS, factory.requests.single().url.toString())
            assertFalse(factory.requests.single().instanceFollowRedirects)
            assertTrue(factory.requests.single().disconnected)
        }
    }

    @Test
    fun `custom mode never reads the saved key`() = runBlocking {
        val reads = AtomicInteger()
        val factory = FakeFactory(
            Response(200, answer),
            Response(200, answer),
        )
        val signaling = HttpsSignaling(factory::open, {
            reads.incrementAndGet()
            OpenAiApiKey.parse(firstKey)
        })
        val custom = RealtimeProfile(
            provider = Provider.CUSTOM, endpoint = "https://service.invalid/calls",
            model = "custom-model", token = "custom-only",
        )
        assertEquals(SignalResult.Answer(answer), signaling.exchange(custom, offer))
        val otherProvider = custom.copy(token = "ek_third-party-credential")
        assertEquals(SignalResult.Answer(answer), signaling.exchange(otherProvider, offer))
        assertEquals(0, reads.get())
        assertEquals(2, factory.openAttempts.get())
        assertEquals("Bearer custom-only", factory.requests[0].headers["Authorization"])
        assertEquals("Bearer ek_third-party-credential", factory.requests[1].headers["Authorization"])
        assertTrue(factory.requests.all {
            it.headers.values.none { value -> value.contains(firstKey) } &&
                !it.body.toString("UTF-8").contains(firstKey)
        })
    }

    private data class Response(val status: Int, val text: String)

    private class FakeFactory(vararg responses: Response) {
        private val pending = ArrayDeque(responses.toList())
        val openAttempts = AtomicInteger()
        val requests = mutableListOf<FakeConnection>()

        fun open(url: URL): HttpURLConnection {
            openAttempts.incrementAndGet()
            val connection = FakeConnection(url, pending.removeFirst())
            requests.add(connection)
            return connection
        }
    }

    private class FakeConnection(url: URL, private val response: Response) : HttpURLConnection(url) {
        val headers = mutableMapOf<String, String>()
        val body = ByteArrayOutputStream()
        var disconnected = false
            private set

        override fun setRequestProperty(key: String, value: String) { headers[key] = value }
        override fun getOutputStream(): OutputStream = body
        override fun getResponseCode(): Int = response.status
        override fun getContentLengthLong(): Long = -1
        override fun getInputStream(): InputStream = ByteArrayInputStream(response.text.toByteArray(Charsets.UTF_8))
        override fun connect() = Unit
        override fun usingProxy(): Boolean = false
        override fun disconnect() { disconnected = true }
    }
}
