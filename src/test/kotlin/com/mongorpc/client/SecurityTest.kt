package com.mongorpc.client

import com.mongorpc.v1.listCollectionsRequest
import io.grpc.Grpc
import io.grpc.InsecureChannelCredentials
import io.grpc.Server
import io.grpc.Status
import io.grpc.StatusException
import io.grpc.TlsChannelCredentials
import io.grpc.TlsServerCredentials
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

// src/test/resources/tls holds a test-only CA and a server certificate for
// localhost, 127.0.0.1 and mongorpc.test, valid until 2126.
private fun resource(name: String): ByteArray =
    checkNotNull(SecurityTest::class.java.getResourceAsStream("/tls/$name")) { name }.use { it.readBytes() }

class SecurityTest {
    @Test
    fun loopbackTargets() {
        for (t in listOf(
            "localhost:50051", "LOCALHOST:1", "api.localhost:443", "127.0.0.1:50051", "127.9.9.9:1",
            "[::1]:50051", "::1", "dns:///localhost:50051", "dns://8.8.8.8/localhost:1",
        )) assertTrue(isLoopbackTarget(t), t)
        for (t in listOf(
            "api.example.com:443", "localhost.example.com:1", "10.0.0.1:50051", "0.0.0.0:1",
            "[::]:1", "dns:///api.example.com:443", "127.0.0.1.nip.io:1",
        )) assertFalse(isLoopbackTarget(t), t)
    }

    @Test
    fun transportSelection() {
        assertIs<TlsChannelCredentials>(channelCredentials("api.example.com:443", null, null, null))
        assertIs<InsecureChannelCredentials>(channelCredentials("localhost:50051", null, null, null))
        assertIs<InsecureChannelCredentials>(channelCredentials("api.example.com:443", true, null, null))
        assertIs<TlsChannelCredentials>(channelCredentials("localhost:50051", false, null, null))
        assertIs<TlsChannelCredentials>(channelCredentials("localhost:50051", null, resource("ca.pem"), null))
        assertIs<TlsChannelCredentials>(channelCredentials("127.0.0.1:1", null, null, "mongorpc.test"))
        assertFailsWith<IllegalArgumentException> { channelCredentials("h:1", true, resource("ca.pem"), null) }
    }
}

/** A TLS gRPC server with no services: a call that completes the handshake gets UNIMPLEMENTED. */
class TlsHandshakeTest {
    private lateinit var server: Server
    private val port get() = server.port

    @BeforeTest
    fun start() {
        val creds = TlsServerCredentials.create(resource("server.pem").inputStream(), resource("server.key").inputStream())
        server = Grpc.newServerBuilderForPort(0, creds).build().start()
    }

    @AfterTest
    fun stop() {
        server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS)
    }

    private fun code(client: MongoRPC): Status.Code = client.use {
        runBlocking {
            try {
                it.stub.withDeadlineAfter(5, TimeUnit.SECONDS).listCollections(listCollectionsRequest { })
                Status.Code.OK
            } catch (e: StatusException) {
                e.status.code
            }
        }
    }

    @Test
    fun trustsCustomCA() {
        assertEquals(Status.Code.UNIMPLEMENTED, code(MongoRPC("localhost:$port", token = "t", caCertificate = resource("ca.pem"))))
    }

    @Test
    fun serverNameOverride() {
        assertEquals(
            Status.Code.UNIMPLEMENTED,
            code(MongoRPC("127.0.0.1:$port", caCertificate = resource("ca.pem"), serverName = "mongorpc.test")),
        )
    }

    @Test
    fun rejectsUntrustedServer() {
        assertEquals(Status.Code.UNAVAILABLE, code(MongoRPC("localhost:$port", plaintext = false)))
    }
}
