package dev.androidfly.engine.realtime

import com.google.gson.JsonParser
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HttpsSignalingTest {
    private val apiKey = "sk-proj-fixture_1234567890abcdef"
    private val offer = "v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\nm=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\n"
    private val answer = "v=0\r\no=- 2 2 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\nm=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\n"

    @Test
    fun `OpenAI pairing credentials cannot be routed into another mode`() {
        val code = "af1_12345_${"a".repeat(64)}_${"b".repeat(64)}"
        val paired = RealtimeProfile(token = code, useUsb = true)
        assertNull(HttpsSignaling.validationError(paired))
        for (invalid in listOf(
            paired.copy(token = "sk-fake-key"),
            paired.copy(token = "ek_temporary"),
            paired.copy(token = ""),
            paired.copy(model = "bad/name"),
            paired.copy(format = OfferFormat.MULTIPART),
            paired.copy(useUsb = false),
            paired.copy(useApiKey = true),
            paired.copy(provider = Provider.CUSTOM, endpoint = "https://client.invalid/call"),
            paired.copy(provider = Provider.CUSTOM, useUsb = false, endpoint = "https://client.invalid/call"),
        )) {
            val error = HttpsSignaling.validationError(invalid)
            assertNotNull(error)
            assertFalse(error!!.contains(code))
        }
    }

    @Test
    fun `unconfigured OpenAI and legacy credentials fail before key lookup and network`() = runBlocking {
        val secret = "ek_legacy-client-secret"
        val invalid = listOf(
            RealtimeProfile(),
            RealtimeProfile(token = secret),
            RealtimeProfile(token = secret, format = OfferFormat.MULTIPART),
            RealtimeProfile(token = "ek_"),
            RealtimeProfile(token = apiKey),
            RealtimeProfile(token = "opaque-token"),
            RealtimeProfile(token = secret, useApiKey = true),
            RealtimeProfile(token = apiKey, useApiKey = true),
            RealtimeProfile(provider = Provider.CUSTOM, endpoint = OPENAI_CALLS, token = secret),
            RealtimeProfile(provider = Provider.CUSTOM, endpoint = OPENAI_CALLS, token = apiKey),
            RealtimeProfile(provider = Provider.CUSTOM, endpoint = "$OPENAI_CALLS?model={model}", token = secret),
            RealtimeProfile(provider = Provider.CUSTOM, endpoint = "https://API.OPENAI.COM./v1/realtime/calls",
                token = secret),
            RealtimeProfile(provider = Provider.CUSTOM, endpoint = "https://API.OPENAI.COM./v1/realtime/calls",
                token = apiKey),
        )
        val factory = FakeFactory()
        val keyReads = AtomicInteger()
        val signaling = HttpsSignaling(factory::open, {
            keyReads.incrementAndGet()
            OpenAiApiKey.parse(apiKey)
        })
        assertEquals("Save an OpenAI API key or pair a Mac.", HttpsSignaling.validationError(RealtimeProfile()))
        assertEquals("Save an OpenAI API key or pair a Mac.",
            HttpsSignaling.validationError(RealtimeProfile(token = secret)))
        assertEquals("Choose OpenAI Realtime to use an API key or a paired Mac.",
            HttpsSignaling.validationError(RealtimeProfile(provider = Provider.CUSTOM, endpoint = OPENAI_CALLS, token = secret)))
        assertEquals("Choose OpenAI Realtime to use an API key or a paired Mac.",
            HttpsSignaling.validationError(RealtimeProfile(provider = Provider.CUSTOM, endpoint = OPENAI_CALLS, token = apiKey)))
        for ((index, profile) in invalid.withIndex()) {
            assertNotNull("Expected unconfigured or conflicting profile $index to be rejected", HttpsSignaling.validationError(profile))
            val result = signaling.exchange(profile, offer)
            assertTrue(result is SignalResult.Failure)
            val message = (result as SignalResult.Failure).message
            assertFalse(message.contains(secret))
            assertFalse(message.contains(apiKey))
        }
        assertEquals(0, keyReads.get())
        assertEquals(0, factory.openAttempts.get())
        assertTrue(factory.requests.isEmpty())
    }

    @Test
    fun `direct API key uses one OpenAI call with no credential preflight`() = runBlocking {
        val factory = FakeFactory(Response(answer))
        val signaling = HttpsSignaling(factory::open, { OpenAiApiKey.parse(apiKey) })

        assertEquals(SignalResult.Answer(answer), signaling.exchange(RealtimeProfile(useApiKey = true), offer))
        assertEquals(1, factory.openAttempts.get())
        val call = factory.requests.single()
        assertEquals(OPENAI_CALLS, call.url.toString())
        assertEquals("POST", call.requestMethod)
        assertEquals("Bearer $apiKey", call.headers["Authorization"])
        assertEquals("application/sdp", call.headers["Accept"])
        assertTrue(call.headers.getValue("Content-Type").startsWith("multipart/form-data; boundary="))
        assertTrue(call.body.toString("UTF-8").contains(offer))
        assertFalse(call.body.toString("UTF-8").contains(apiKey))
        assertFalse(call.instanceFollowRedirects)
        assertFalse(call.useCaches)
        assertTrue(call.connectTimeout in 1..30_000)
        assertTrue(call.readTimeout in 1..30_000)
        assertTrue(call.disconnected.get())
    }

    @Test
    fun `custom raw endpoint preserves path and query and encodes model placeholder`() = runBlocking {
        val factory = FakeFactory(Response(answer))
        val profile = RealtimeProfile(
            provider = Provider.CUSTOM,
            endpoint = "https://service.example/api/{model}/call?model={model}&other=yes",
            model = "model a/b?中文", token = "custom-token",
        )
        assertEquals(SignalResult.Answer(answer), HttpsSignaling(factory::open).exchange(profile, offer))
        val call = factory.requests.single()
        assertEquals(
            "https://service.example/api/model%20a%2Fb%3F%E4%B8%AD%E6%96%87/call?model=model%20a%2Fb%3F%E4%B8%AD%E6%96%87&other=yes",
            call.url.toString(),
        )
        assertEquals("Bearer custom-token", call.headers["Authorization"])
        assertEquals(offer, call.body.toString("UTF-8"))
        val noTemplate = FakeFactory(Response(answer))
        val untemplated = profile.copy(endpoint = "https://service.example/a/b?existing=1%2F2", token = "")
        assertEquals(SignalResult.Answer(answer), HttpsSignaling(noTemplate::open).exchange(untemplated, offer))
        assertEquals(untemplated.endpoint, noTemplate.requests.single().url.toString())
        assertNull(noTemplate.requests.single().headers["Authorization"])
    }

    @Test
    fun `multipart includes original SDP and escaped typed session model`() = runBlocking {
        val factory = FakeFactory(Response(answer))
        val profile = RealtimeProfile(
            provider = Provider.CUSTOM, endpoint = "https://service.example/offer?tenant=1",
            model = "model-\"test\"", token = "custom-token", format = OfferFormat.MULTIPART,
        )
        assertEquals(SignalResult.Answer(answer), HttpsSignaling(factory::open).exchange(profile, offer))
        val call = factory.requests.single()
        val boundary = call.headers.getValue("Content-Type").substringAfter("multipart/form-data; boundary=")
        val body = call.body.toString("UTF-8")
        assertTrue(body.startsWith("--$boundary\r\n"))
        assertTrue(body.contains("name=\"sdp\"\r\nContent-Type: application/sdp\r\n\r\n$offer\r\n"))
        val sessionText = body.substringAfter("name=\"session\"\r\nContent-Type: application/json\r\n\r\n")
            .substringBefore("\r\n--$boundary--")
        val session = JsonParser.parseString(sessionText).asJsonObject
        assertEquals("realtime", session["type"].asString)
        assertEquals(profile.model, session["model"].asString)
        assertEquals("Bearer custom-token", call.headers["Authorization"])
    }

    @Test
    fun `third party custom endpoints can use their own token formats`() = runBlocking {
        for (token in listOf("custom-token", "ek_service-token", "sk-service-specific-token")) {
            val factory = FakeFactory(Response(answer))
            val profile = RealtimeProfile(
                Provider.CUSTOM, "https://service.example/api", "custom-model", token = token,
            )
            assertNull(HttpsSignaling.validationError(profile))
            assertEquals(SignalResult.Answer(answer), HttpsSignaling(factory::open).exchange(profile, offer))
            assertEquals("Bearer $token", factory.requests.single().headers["Authorization"])
        }
    }

    @Test
    fun `validation rejects unsafe destinations and credentials before opening a connection`() = runBlocking {
        val openAi = RealtimeProfile(useApiKey = true)
        val custom = RealtimeProfile(provider = Provider.CUSTOM, endpoint = "https://service.example/api")
        assertNull(HttpsSignaling.validationError(openAi))
        assertNull(HttpsSignaling.validationError(custom))
        val invalid = listOf(
            openAi.copy(dataChannel = "alternate"), custom.copy(dataChannel = ""),
            custom.copy(dataChannel = "channel\nname"), custom.copy(dataChannel = "a".repeat(129)),
            openAi.copy(model = "  "), openAi.copy(model = "bad\nmodel"),
            openAi.copy(endpoint = "https://api.openai.com/v1/realtime/calls?other=1"),
            openAi.copy(endpoint = "https://other.example/v1/realtime/calls"),
            openAi.copy(token = "sk-standard-api-key"), openAi.copy(useApiKey = false),
            openAi.copy(token = "ek_"), openAi.copy(token = "ek_invalid secret"),
            openAi.copy(token = "ek_" + "a".repeat(8190)), openAi.copy(token = "opaque-token"),
            openAi.copy(useApiKey = true, token = "ek_client"),
            custom.copy(useApiKey = true),
            custom.copy(endpoint = "http://service.example/api"),
            custom.copy(endpoint = "https://api.openai.com/v1/realtime/calls", token = "sk-standard-api-key"),
            custom.copy(endpoint = "https://api.openai.com/v1/realtime/calls", token = "ek_client"),
            custom.copy(endpoint = "https://service.example:/api"),
            custom.copy(endpoint = "https://service.example:99999/api"),
            custom.copy(endpoint = "https://name:pass@service.example/api"),
            custom.copy(endpoint = "https://service.example/api#fragment"),
            custom.copy(endpoint = "https://{model}.service.example/api"),
            custom.copy(endpoint = "https://service.example/" + "{model}".repeat(1200), model = "model".repeat(50)),
            custom.copy(endpoint = "https://service.example/api", token = "header\r\ninjection"),
        )
        val factory = FakeFactory()
        for ((index, profile) in invalid.withIndex()) {
            assertNotNull("Expected invalid profile $index: $profile", HttpsSignaling.validationError(profile))
            assertTrue(HttpsSignaling(factory::open).exchange(profile, offer) is SignalResult.Failure)
        }
        assertTrue(factory.requests.isEmpty())
        assertEquals(0, factory.openAttempts.get())
    }

    @Test
    fun `access errors direct users to the credential for the selected connection`() = runBlocking {
        val factory = FakeFactory(Response(status = 401), Response(status = 403))
        val signaling = HttpsSignaling(factory::open, { OpenAiApiKey.parse(apiKey) })
        val direct = signaling.exchange(RealtimeProfile(useApiKey = true), offer) as SignalResult.Failure
        assertEquals("OpenAI denied access. Check the API key, project permissions and model.", direct.message)
        val custom = RealtimeProfile(Provider.CUSTOM, "https://service.example/calls", token = "custom-token")
        val denied = signaling.exchange(custom, offer) as SignalResult.Failure
        assertEquals("WebRTC endpoint denied access. Check its bearer token.", denied.message)
        assertEquals(listOf(OPENAI_CALLS, custom.endpoint), factory.requests.map { it.url.toString() })
    }

    @Test
    fun `failed malformed and oversized signaling responses are rejected without server text`() = runBlocking {
        val responses = listOf(
            Response("private-server-error", status = 401), Response("private-server-error", status = 403),
            Response("private-server-error", status = 500), Response("location", status = 307),
            Response("{\"error\":\"private-server-error\"}"), Response("v=0\r\nno-media\r\n"),
            Response("v=0\r\nm=application\u0000\r\n"), Response("v=0\r\nm=" + "a".repeat(256 * 1024)),
            Response(bytes = byteArrayOf(0xc3.toByte(), 0x28)),
        )
        for (response in responses) {
            val factory = FakeFactory(response)
            val result = HttpsSignaling(factory::open, { OpenAiApiKey.parse(apiKey) })
                .exchange(RealtimeProfile(useApiKey = true), offer)
            assertTrue(result is SignalResult.Failure)
            assertFalse((result as SignalResult.Failure).message.contains("private-server-error"))
            assertFalse(result.message.contains(apiKey))
            assertFalse(factory.requests.single().instanceFollowRedirects)
            assertTrue(factory.requests.single().disconnected.get())
        }
    }

    @Test
    fun `empty and oversized offers fail without making a request`() = runBlocking {
        val factory = FakeFactory()
        val signaling = HttpsSignaling(factory::open, { OpenAiApiKey.parse(apiKey) })
        val profile = RealtimeProfile(useApiKey = true)
        assertTrue(signaling.exchange(profile, "  ") is SignalResult.Failure)
        assertTrue(signaling.exchange(profile, "a".repeat(256 * 1024 + 1)) is SignalResult.Failure)
        assertTrue(signaling.exchange(profile, "中".repeat(100 * 1024)) is SignalResult.Failure)
        assertTrue(factory.requests.isEmpty())
        assertEquals(0, factory.openAttempts.get())
    }

    @Test
    fun `cancellation disconnects an in-flight OpenAI call`() = runBlocking {
        val entered = CountDownLatch(1)
        val released = CountDownLatch(1)
        val response = Response("", input = {
            object : InputStream() {
                override fun read(): Int {
                    entered.countDown()
                    if (!released.await(5, TimeUnit.SECONDS)) throw IOException("test timed out")
                    throw IOException("disconnected")
                }
            }
        }, onDisconnect = { released.countDown() })
        val factory = FakeFactory(response)
        val job = async {
            HttpsSignaling(factory::open, { OpenAiApiKey.parse(apiKey) })
                .exchange(RealtimeProfile(useApiKey = true), offer)
        }
        assertTrue(withContext(Dispatchers.IO) { entered.await(5, TimeUnit.SECONDS) })
        assertEquals(1, factory.requests.size)
        assertEquals(OPENAI_CALLS, factory.requests.single().url.toString())
        assertEquals("Bearer $apiKey", factory.requests.single().headers["Authorization"])
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        assertTrue(factory.requests.single().disconnected.get())
        assertEquals(1, factory.requests.size)
    }

    private data class Response(
        val text: String = "", val status: Int = 200, val bytes: ByteArray = text.toByteArray(Charsets.UTF_8),
        val input: (() -> InputStream)? = null, val onDisconnect: () -> Unit = {},
    )

    private class FakeFactory(vararg responses: Response) {
        private val responses = ArrayDeque(responses.toList())
        val openAttempts = AtomicInteger()
        val requests = mutableListOf<FakeConnection>()
        fun open(url: URL): HttpURLConnection {
            openAttempts.incrementAndGet()
            return FakeConnection(url, responses.removeFirst()).also { requests.add(it) }
        }
    }

    private class FakeConnection(url: URL, private val response: Response) : HttpURLConnection(url) {
        val headers = mutableMapOf<String, String>()
        val body = ByteArrayOutputStream()
        val disconnected = AtomicBoolean()
        override fun setRequestProperty(key: String, value: String) { headers[key] = value }
        override fun getOutputStream(): OutputStream = body
        override fun getResponseCode(): Int = response.status
        override fun getContentLengthLong(): Long = -1
        override fun getInputStream(): InputStream = response.input?.invoke() ?: ByteArrayInputStream(response.bytes)
        override fun connect() = Unit
        override fun usingProxy(): Boolean = false
        override fun disconnect() { disconnected.set(true); response.onDisconnect() }
    }
}
