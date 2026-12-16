package dev.androidfly.engine.realtime

import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.security.KeyFactory
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class UsbSignalingTest {
    @Test
    fun `only canonical complete pairing codes are accepted`() {
        val fingerprint = "a".repeat(64)
        val bearer = "b".repeat(64)
        for (port in listOf(1024, 12345, 65535)) {
            assertNotNull(UsbSignaling.fromCode("af1_${port}_${fingerprint}_$bearer"))
        }
        val valid = "af1_12345_${fingerprint}_$bearer"
        val invalid = listOf(
            "", " $valid", "$valid\n", valid.replace("af1_", "AF1_"),
            valid.replace("12345", "1023"), valid.replace("12345", "65536"),
            valid.replace("12345", "01234"), valid.replace("12345", "999999"),
            valid.replace(fingerprint, "A".repeat(64)), valid.replace(bearer, "g".repeat(64)),
            valid.replace(fingerprint, "a".repeat(63)), valid.replace(bearer, "b".repeat(65)),
            valid.replace("_", "-"), "$valid-extra",
        )
        for (code in invalid) assertNull(UsbSignaling.fromCode(code))
    }

    @Test
    fun `paired loopback receives only helper bearer raw SDP and encoded model without a proxy`() = runBlocking {
        TlsFixture(IP_CERT).use { fixture ->
            val originalProxy = ProxySelector.getDefault()
            val originalFactory = HttpsURLConnection.getDefaultSSLSocketFactory()
            val originalVerifier = HttpsURLConnection.getDefaultHostnameVerifier()
            ProxySelector.setDefault(object : ProxySelector() {
                override fun select(uri: URI?): List<Proxy> =
                    listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 9)))

                override fun connectFailed(uri: URI?, address: SocketAddress?, error: IOException?) = Unit
            })
            try {
                val profile = fixture.profile.copy(model = "model /+?&=@", format = OfferFormat.MULTIPART)
                val result = UsbSignaling.fromCode(fixture.code)!!.exchange(profile, OFFER)
                assertEquals(SignalResult.Answer(ANSWER), result)
                val request = fixture.requests.single()
                assertEquals("POST", request.method)
                assertEquals("/call", request.path)
                assertEquals("model=model%20%2F%2B%3F%26%3D%40", request.query)
                assertEquals("Bearer $BEARER", request.authorization)
                assertEquals("application/sdp", request.contentType)
                assertEquals(OFFER, request.body)
                assertFalse(request.authorization!!.contains(fixture.code))
                assertSame(originalFactory, HttpsURLConnection.getDefaultSSLSocketFactory())
                assertSame(originalVerifier, HttpsURLConnection.getDefaultHostnameVerifier())
            } finally {
                ProxySelector.setDefault(originalProxy)
            }
        }
    }

    @Test
    fun `only the paired OpenAI USB profile can contact the helper`() = runBlocking {
        TlsFixture(IP_CERT).use { fixture ->
            val signaling = UsbSignaling.fromCode(fixture.code)!!
            val profile = fixture.profile
            val otherCode = fixture.code.dropLast(1) + if (fixture.code.endsWith("a")) "b" else "a"
            val invalid = listOf(
                profile.copy(provider = Provider.CUSTOM), profile.copy(useUsb = false),
                profile.copy(endpoint = "https://other.example/call"),
                profile.copy(endpoint = "$OPENAI_CALLS?other=1"),
                profile.copy(useApiKey = true),
                profile.copy(token = otherCode), profile.copy(token = "ek_client-secret"),
                profile.copy(token = "sk_permanent-key"), profile.copy(dataChannel = "other"),
                profile.copy(model = ""), profile.copy(model = "bad\nmodel"),
            )
            for (wrongProfile in invalid) {
                val result = signaling.exchange(wrongProfile, OFFER)
                assertTrue(result is SignalResult.Failure)
                val message = (result as SignalResult.Failure).message
                assertFalse(message.contains(fixture.code))
                assertFalse(message.contains(BEARER))
                assertFalse(message.contains("ek_client-secret"))
                assertFalse(message.contains("other.example"))
            }
            assertTrue(fixture.requests.isEmpty())
        }
    }

    @Test
    fun `wrong certificate pin is rejected before sending a request`() = runBlocking {
        TlsFixture(IP_CERT).use { fixture ->
            val wrongCode = fixture.code.replace(fixture.fingerprint, "0".repeat(64))
            val result = UsbSignaling.fromCode(wrongCode)!!.exchange(fixture.profile.copy(token = wrongCode), OFFER)
            assertTrue(result is SignalResult.Failure)
            assertFalse((result as SignalResult.Failure).message.contains(wrongCode))
            assertTrue(fixture.requests.isEmpty())
        }
    }

    @Test
    fun `a pinned certificate still requires the loopback hostname and current validity`() = runBlocking {
        for (certificate in listOf(DNS_CERT, EXPIRED_CERT)) {
            TlsFixture(certificate).use { fixture ->
                val result = UsbSignaling.fromCode(fixture.code)!!.exchange(fixture.profile, OFFER)
                assertTrue(result is SignalResult.Failure)
                assertTrue(fixture.requests.isEmpty())
            }
        }
    }

    @Test
    fun `helper failures do not expose server content or credentials`() = runBlocking {
        val privateBody = "private-error https://private.example/path"
        TlsFixture(IP_CERT, status = 500, response = privateBody).use { fixture ->
            val result = UsbSignaling.fromCode(fixture.code)!!.exchange(fixture.profile, OFFER)
            assertTrue(result is SignalResult.Failure)
            val message = (result as SignalResult.Failure).message
            assertFalse(message.contains(privateBody))
            assertFalse(message.contains("private.example"))
            assertFalse(message.contains(fixture.code))
            assertFalse(message.contains(BEARER))
            assertFalse(message.contains(OFFER))
            assertEquals(1, fixture.requests.size)
        }
    }

    private data class Request(
        val method: String,
        val path: String,
        val query: String?,
        val authorization: String?,
        val contentType: String?,
        val body: String,
    )

    private class TlsFixture(
        certificateData: String,
        private val status: Int = 200,
        private val response: String = ANSWER,
    ) : AutoCloseable {
        private val certificate = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(Base64.getDecoder().decode(certificateData))) as X509Certificate
        val fingerprint = MessageDigest.getInstance("SHA-256").digest(certificate.encoded)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val requests = CopyOnWriteArrayList<Request>()
        private val server: HttpsServer
        val code: String
        val profile: RealtimeProfile

        init {
            val privateKey = KeyFactory.getInstance("EC").generatePrivate(
                PKCS8EncodedKeySpec(Base64.getDecoder().decode(PRIVATE_KEY)),
            )
            val keys = KeyStore.getInstance("PKCS12").apply {
                load(null, null)
                setKeyEntry("fixture", privateKey, "test".toCharArray(), arrayOf(certificate))
            }
            val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
                init(keys, "test".toCharArray())
            }
            val ssl = SSLContext.getInstance("TLS").apply { init(managers.keyManagers, null, null) }
            server = HttpsServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0).apply {
                httpsConfigurator = HttpsConfigurator(ssl)
                createContext("/") { exchange ->
                    requests.add(Request(
                        exchange.requestMethod,
                        exchange.requestURI.rawPath,
                        exchange.requestURI.rawQuery,
                        exchange.requestHeaders.getFirst("Authorization"),
                        exchange.requestHeaders.getFirst("Content-Type"),
                        exchange.requestBody.use { it.readBytes().toString(Charsets.UTF_8) },
                    ))
                    val answer = response.toByteArray(Charsets.UTF_8)
                    exchange.sendResponseHeaders(status, answer.size.toLong())
                    exchange.responseBody.use { it.write(answer) }
                }
                start()
            }
            code = "af1_${server.address.port}_${fingerprint}_$BEARER"
            profile = RealtimeProfile(token = code, useUsb = true)
        }

        override fun close() = server.stop(0)
    }

    companion object {
        private const val OFFER = "v=0\r\nm=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\n"
        private const val ANSWER = "v=0\r\nm=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\n"
        private val BEARER = "b".repeat(64)

        // Fixed test-only EC key and self-signed certificates; these have no production use.
        private const val PRIVATE_KEY = "MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQgnhLOzpmCZoXoxc5xG9kcsJYdh6D5WK90QfYGRxoXtyChRANCAAQy6nBTvjLQHyz1jVwbXoBAcQvYv1xEqgppYlzoEAGL9wtTbvxxkbVwURKwPE6QiZAe23OZjvgLkcJ/J7zOLSsk"
        private const val IP_CERT = "MIIBVTCB+6ADAgECAgECMAoGCCqGSM49BAMCMBkxFzAVBgNVBAMMDlVTQiBJUCBmaXh0dXJlMCAXDTIwMDEwMTAwMDAwMFoYDzIxMjAwMTAxMDAwMDAwWjAZMRcwFQYDVQQDDA5VU0IgSVAgZml4dHVyZTBZMBMGByqGSM49AgEGCCqGSM49AwEHA0IABDLqcFO+MtAfLPWNXBtegEBxC9i/XESqCmliXOgQAYv3C1Nu/HGRtXBRErA8TpCJkB7bc5mO+AuRwn8nvM4tKySjMjAwMA8GA1UdEQQIMAaHBH8AAAEwHQYDVR0OBBYEFNWlZGj38copHlJwHQcTE7lHLBJsMAoGCCqGSM49BAMCA0kAMEYCIQDQXneRnkWKXnzRwY9YVAJi9ZE/HApPRGRATxyrJgDq6wIhANAcvoNTkK3KhbFpFNMx+P8KIpl3fl6UvjTxrhh9DsQW"
        private const val DNS_CERT = "MIIBXTCCAQKgAwIBAgIBAzAKBggqhkjOPQQDAjAaMRgwFgYDVQQDDA9VU0IgRE5TIGZpeHR1cmUwIBcNMjAwMTAxMDAwMDAwWhgPMjEyMDAxMDEwMDAwMDBaMBoxGDAWBgNVBAMMD1VTQiBETlMgZml4dHVyZTBZMBMGByqGSM49AgEGCCqGSM49AwEHA0IABDLqcFO+MtAfLPWNXBtegEBxC9i/XESqCmliXOgQAYv3C1Nu/HGRtXBRErA8TpCJkB7bc5mO+AuRwn8nvM4tKySjNzA1MBQGA1UdEQQNMAuCCWxvY2FsaG9zdDAdBgNVHQ4EFgQU1aVkaPfxyikeUnAdBxMTuUcsEmwwCgYIKoZIzj0EAwIDSQAwRgIhAMlXyvvzn9WuwIL+77jyrnBwBiNmG51wye5hPME9aHKVAiEArzfQVYDRVNxEhTE+l8yhT203GJk6is3IRKwamS0TGgo="
        private const val EXPIRED_CERT = "MIIBXDCCAQOgAwIBAgIBATAKBggqhkjOPQQDAjAeMRwwGgYDVQQDDBNVU0IgZXhwaXJlZCBmaXh0dXJlMB4XDTIwMDEwMTAwMDAwMFoXDTIxMDEwMTAwMDAwMFowHjEcMBoGA1UEAwwTVVNCIGV4cGlyZWQgZml4dHVyZTBZMBMGByqGSM49AgEGCCqGSM49AwEHA0IABDLqcFO+MtAfLPWNXBtegEBxC9i/XESqCmliXOgQAYv3C1Nu/HGRtXBRErA8TpCJkB7bc5mO+AuRwn8nvM4tKySjMjAwMA8GA1UdEQQIMAaHBH8AAAEwHQYDVR0OBBYEFNWlZGj38copHlJwHQcTE7lHLBJsMAoGCCqGSM49BAMCA0cAMEQCIHEQ4ZJTCdktlm5uBu+I5Tp5PvHbBgy96WpjzI7sDM5VAiBBgCz3jp68Pilq/DpR8Xro6CiHcbzUd0Booa1F9ENTjg=="
    }
}
