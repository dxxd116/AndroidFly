package dev.androidfly.engine.realtime

import com.google.gson.JsonObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/** HTTPS exchange. A personal API key is loaded on the IO thread only for a validated OpenAI call. */
class HttpsSignaling internal constructor(
    private val connectionFactory: (URL) -> HttpURLConnection,
    private val openAiKey: () -> OpenAiApiKey?,
) : Signaling {
    internal constructor(connectionFactory: (URL) -> HttpURLConnection) : this(connectionFactory, { null })
    constructor() : this({ it.openConnection() as HttpURLConnection })

    override suspend fun exchange(profile: RealtimeProfile, offer: String): SignalResult {
        val settings = when (val checked = validate(profile)) {
            is Validation.Invalid -> return SignalResult.Failure(checked.message)
            is Validation.Valid -> checked
            is Validation.Usb -> return checked.connection.exchange(profile, offer)
        }
        if (offer.length > MAX_SDP_BYTES || offer.isBlank()) {
            return SignalResult.Failure("The WebRTC offer is empty or too large.")
        }
        val offerBytes = offer.toByteArray(Charsets.UTF_8)
        if (offerBytes.size > MAX_SDP_BYTES) {
            return SignalResult.Failure("The WebRTC offer is empty or too large.")
        }

        return withTimeoutOrNull(TOTAL_TIMEOUT_MS) {
            suspendCancellableCoroutine { continuation ->
                val active = AtomicReference<HttpURLConnection?>()
                continuation.invokeOnCancellation { active.getAndSet(null)?.disconnect() }
                Dispatchers.IO.dispatch(continuation.context, Runnable {
                    if (!continuation.isActive) return@Runnable
                    val result = try {
                        exchangeBlocking(settings, offerBytes, active, continuation)
                    } catch (_: Exception) {
                        // Neither exception messages nor server bodies are safe to show or log.
                        SignalResult.Failure("The secure signaling request could not be completed.")
                    }
                    continuation.resume(result)
                })
            }
        } ?: SignalResult.Failure("The secure signaling request timed out.")
    }

    private fun exchangeBlocking(
        settings: Validation.Valid,
        offer: ByteArray,
        active: AtomicReference<HttpURLConnection?>,
        continuation: CancellableContinuation<SignalResult>,
    ): SignalResult {
        val profile = settings.profile
        val token = if (profile.useApiKey) {
            openAiKey()?.value ?: return SignalResult.Failure(
                "Couldn’t read the OpenAI API key. Unlock the phone or save the key again in Provider settings.",
            )
        } else profile.token

        val contentType: String
        val body: ByteArray
        if (profile.useApiKey || profile.format == OfferFormat.MULTIPART) {
            val boundary = "AndroidFly-${UUID.randomUUID()}"
            val session = JsonObject().apply {
                addProperty("type", "realtime")
                addProperty("model", profile.model)
            }
            val prefix = "--$boundary\r\n" +
                "Content-Disposition: form-data; name=\"sdp\"\r\n" +
                "Content-Type: application/sdp\r\n\r\n"
            val suffix = "\r\n--$boundary\r\n" +
                "Content-Disposition: form-data; name=\"session\"\r\n" +
                "Content-Type: application/json\r\n\r\n" +
                "$session\r\n--$boundary--\r\n"
            body = prefix.toByteArray(Charsets.UTF_8) + offer + suffix.toByteArray(Charsets.UTF_8)
            contentType = "multipart/form-data; boundary=$boundary"
        } else {
            body = offer
            contentType = "application/sdp"
        }
        val response = postOffer(settings.endpoint, contentType, body, token, active, continuation)
        val answer = response.body ?: return response.failure(profile)
        val lines = answer.lineSequence().iterator()
        if (!lines.hasNext() || lines.next() != "v=0" ||
            !lines.asSequence().any { it.startsWith("m=") } || '\u0000' in answer
        ) {
            return SignalResult.Failure("The signaling server returned an invalid SDP answer.")
        }
        return SignalResult.Answer(answer)
    }

    // Only the status is used in errors. A remote error body can contain private request data.
    private data class Reply(val status: Int, val body: String? = null) {
        fun failure(profile: RealtimeProfile): SignalResult.Failure {
            val service = if (profile.provider == Provider.OPENAI) "OpenAI" else "WebRTC endpoint"
            return SignalResult.Failure(when (status) {
                401, 403 -> if (profile.useApiKey) "OpenAI denied access. Check the API key, project permissions and model."
                    else "WebRTC endpoint denied access. Check its bearer token."
                404 -> "$service could not find this URL. Check the endpoint path."
                429 -> "$service is rate limited. Wait before trying again."
                in 200..299 -> "$service returned too much data."
                in 300..399 -> "$service redirected the request. Enter its final HTTPS URL."
                in 400..499 -> "$service rejected the request (HTTP $status). Check the model and request format."
                else -> "$service is unavailable (HTTP $status). Please try again."
            })
        }
    }

    private fun postOffer(
        url: URL,
        contentType: String,
        body: ByteArray,
        token: String,
        active: AtomicReference<HttpURLConnection?>,
        continuation: CancellableContinuation<SignalResult>,
    ): Reply {
        if (!continuation.isActive) throw IOException("Canceled")
        val connection = connectionFactory(url)
        active.set(connection)
        try {
            if (!continuation.isActive) throw IOException("Canceled")
            connection.instanceFollowRedirects = false
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.useCaches = false
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", contentType)
            connection.setRequestProperty("Accept", "application/sdp")
            connection.setRequestProperty("Cache-Control", "no-store")
            if (token.isNotEmpty()) connection.setRequestProperty("Authorization", "Bearer $token")
            connection.setFixedLengthStreamingMode(body.size)
            connection.outputStream.use { it.write(body) }
            val status = connection.responseCode
            if (status !in 200..299 || connection.contentLengthLong > MAX_SDP_BYTES) {
                return Reply(status)
            }
            val output = ByteArrayOutputStream()
            connection.inputStream.use { input ->
                val buffer = ByteArray(8192)
                while (true) {
                    val count = input.read(buffer)
                    if (count == -1) break
                    if (output.size() + count > MAX_SDP_BYTES) return Reply(status)
                    output.write(buffer, 0, count)
                }
            }
            return Reply(status, Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(output.toByteArray())).toString())
        } finally {
            active.compareAndSet(connection, null)
            connection.disconnect()
        }
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 25_000
        private const val TOTAL_TIMEOUT_MS = 45_000L
        private const val MAX_SDP_BYTES = 256 * 1024
        private const val MAX_TOKEN_LENGTH = 8 * 1024
        private const val MAX_URL_LENGTH = 8 * 1024
        private const val MODEL_PLACEHOLDER = "{model}"

        fun withOpenAiKey(load: () -> OpenAiApiKey?) =
            HttpsSignaling({ it.openConnection() as HttpURLConnection }, load)

        /** Returns a safe, user-facing reason if a provider profile cannot be used. */
        fun validationError(profile: RealtimeProfile): String? = when (val checked = validate(profile)) {
            is Validation.Valid, is Validation.Usb -> null
            is Validation.Invalid -> checked.message
        }

        private fun validate(profile: RealtimeProfile): Validation {
            if (profile.dataChannel.isBlank() || profile.dataChannel.length > 128 || profile.dataChannel.any { it.isISOControl() }) {
                return Validation.Invalid("Enter a data channel label of up to 128 characters.")
            }
            if (profile.provider == Provider.OPENAI && profile.dataChannel != OPENAI_CHANNEL) {
                return Validation.Invalid("OpenAI requires its default data channel.")
            }
            if (profile.model.isBlank() || profile.model.length > 256 || profile.model.any { it.isISOControl() }) {
                return Validation.Invalid("Enter a valid realtime model.")
            }
            if (profile.model.startsWith("sk-") || profile.model.startsWith("ek_")) {
                return Validation.Invalid("Enter a model name in the Model field. Keep credentials in their own field.")
            }
            if (profile.token.length > MAX_TOKEN_LENGTH || profile.token.any { it !in '!'..'~' }) {
                return Validation.Invalid("The credential contains invalid characters or is too long.")
            }
            if (profile.endpoint.length > MAX_URL_LENGTH) {
                return Validation.Invalid("The endpoint URL is too long.")
            }
            if (profile.provider == Provider.OPENAI && profile.endpoint != OPENAI_CALLS) {
                return Validation.Invalid("OpenAI requires its default realtime calls endpoint.")
            }
            if (profile.useApiKey) {
                if (profile.provider != Provider.OPENAI || profile.useUsb || profile.token.isNotEmpty()) {
                    return Validation.Invalid("An API key can only connect directly to OpenAI.")
                }
                // Never derive the credential destination from a user-supplied URL.
                return Validation.Valid(profile, URI(OPENAI_CALLS).toURL())
            }
            if (profile.useUsb) {
                if (profile.provider != Provider.OPENAI || profile.format != OfferFormat.SDP) {
                    return Validation.Invalid("USB Mac requires the OpenAI profile and a raw SDP offer.")
                }
                if (!profile.model.matches(Regex("""[A-Za-z0-9._:-]{1,128}"""))) {
                    return Validation.Invalid("Use the model selected on your Mac.")
                }
                val link = UsbSignaling.fromCode(profile.token)
                    ?: return Validation.Invalid("Pair with the AndroidFly helper on your Mac first.")
                return Validation.Usb(link)
            }
            if (profile.provider == Provider.OPENAI) {
                return Validation.Invalid("Save an OpenAI API key or pair a Mac.")
            }
            if (profile.token.startsWith("af1_")) {
                return Validation.Invalid("Use USB Mac to connect with an AndroidFly pairing code.")
            }
            val authorityStart = profile.endpoint.indexOf("://") + 3
            if (authorityStart < 3) {
                return Validation.Invalid("Enter a valid HTTPS endpoint without credentials or a fragment.")
            }
            val authorityEnd = profile.endpoint.indexOfAny(charArrayOf('/', '?', '#'), authorityStart)
                .let { if (it == -1) profile.endpoint.length else it }
            if (profile.endpoint.indexOf(MODEL_PLACEHOLDER) in 0 until authorityEnd) {
                return Validation.Invalid("The model placeholder is allowed only in the endpoint path or query.")
            }
            val endpoint = profile.endpoint.replace(
                MODEL_PLACEHOLDER,
                URLEncoder.encode(profile.model, "UTF-8").replace("+", "%20"),
            )
            if (endpoint.length > MAX_URL_LENGTH) {
                return Validation.Invalid("The endpoint URL is too long after inserting the model.")
            }
            val endpointUrl = safeHttpsUrl(endpoint)
                ?: return Validation.Invalid("Enter a valid HTTPS endpoint without credentials or a fragment.")
            if (endpointUrl.host.trimEnd('.').equals("api.openai.com", ignoreCase = true) &&
                (profile.token.startsWith("sk-") || profile.token.startsWith("ek_"))
            ) {
                return Validation.Invalid("Choose OpenAI Realtime to use an API key or a paired Mac.")
            }
            return Validation.Valid(profile, endpointUrl)
        }

        private fun safeHttpsUrl(value: String): URL? = try {
            val uri = URI(value)
            if (!uri.scheme.equals("https", ignoreCase = true) || uri.host.isNullOrEmpty() ||
                uri.rawUserInfo != null || uri.rawFragment != null || uri.rawAuthority.endsWith(':') ||
                (uri.port != -1 && uri.port !in 1..65535)
            ) null else uri.toURL()
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: java.net.URISyntaxException) {
            null
        } catch (_: java.net.MalformedURLException) {
            null
        }
    }

    private sealed interface Validation {
        data class Usb(val connection: UsbSignaling) : Validation
        data class Valid(val profile: RealtimeProfile, val endpoint: URL) : Validation
        data class Invalid(val message: String) : Validation
    }
}
