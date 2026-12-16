package dev.androidfly.rtc

import java.net.InetAddress
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.Protocol
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.json.JSONObject

/** A test-only HTTPS endpoint with a fresh certificate trusted only during this test process.
 * No system certificate, app network policy or hostname verification is changed. */
internal class LocalRealtimeServer(plan: ((JSONObject) -> String)? = null) : AutoCloseable {
    private val original = HttpsURLConnection.getDefaultSSLSocketFactory()
    private val server = MockWebServer()
    val peers = CopyOnWriteArrayList<Loopback>()
    val requests = CopyOnWriteArrayList<RecordedRequest>()
    val pin: String
    val port: Int get() = server.port
    val endpoint: String get() = "https://127.0.0.1:${server.port}/rtc?model={model}"

    init {
        val cert = HeldCertificate.Builder().commonName("AndroidFly test peer")
            .addSubjectAlternativeName("127.0.0.1").build()
        pin = MessageDigest.getInstance("SHA-256").digest(cert.certificate.encoded)
            .joinToString("") { "%02x".format(it) }
        val identity = HandshakeCertificates.Builder().heldCertificate(cert).build()
        val trust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
        server.protocols = listOf(Protocol.HTTP_1_1)
        server.useHttps(identity.sslSocketFactory(), false)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                val offer = request.body.clone().readUtf8()
                if (request.method != "POST" || !offer.startsWith("v=0")) return MockResponse().setResponseCode(400)
                val answer = runBlocking(Dispatchers.Main) {
                    val peer = Loopback(realtime = true, plan = plan)
                    peers += peer
                    peer.answer(offer)
                }
                return MockResponse().setHeader("Content-Type", "application/sdp").setBody(answer)
            }
        }
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        HttpsURLConnection.setDefaultSSLSocketFactory(trust.sslSocketFactory())
    }

    override fun close() {
        HttpsURLConnection.setDefaultSSLSocketFactory(original)
        server.shutdown()
        runBlocking(Dispatchers.Main) { peers.forEach(Loopback::close) }
    }
}
