package com.mongorpc.client

import com.mongorpc.v1.MongoRPCGrpcKt
import io.grpc.CallOptions
import io.grpc.Channel
import io.grpc.ClientCall
import io.grpc.ClientInterceptor
import io.grpc.ClientInterceptors
import io.grpc.ForwardingClientCall
import io.grpc.ManagedChannel
import io.grpc.Metadata
import io.grpc.MethodDescriptor
import java.io.Closeable
import java.util.concurrent.TimeUnit

/**
 * A MongoRPC client.
 *
 * ```kotlin
 * val client = MongoRPC("localhost:50051", token = jwt)
 * val todos = client.database("app").collection("todos")
 * val id = todos.insertOne(mapOf("title" to "Ship v2", "done" to false))
 * ```
 *
 * @param target `host:port` of the server.
 * @param token a JWT, sent as `authorization: Bearer <token>`.
 * @param apiKey an API key, sent as `x-api-key`.
 * @param plaintext `true` sends traffic, including the token, without TLS to
 *   any host; `false` forces TLS. Left null (the default), TLS with the system
 *   trust store is used for every host except loopback (`localhost`,
 *   `127.0.0.1`, `::1`), so credentials never cross the network in plaintext.
 * @param caCertificate PEM bytes of a private or self-signed CA to trust
 *   instead of the system store. Implies TLS.
 * @param serverName name to check the server certificate against, when it
 *   differs from the dialled host (e.g. when connecting by IP). Implies TLS.
 */
class MongoRPC private constructor(
    private val channel: ManagedChannel,
    private val ownsChannel: Boolean,
    token: String?,
    apiKey: String?,
) : Closeable {

    constructor(
        target: String,
        token: String? = null,
        apiKey: String? = null,
        plaintext: Boolean? = null,
        caCertificate: ByteArray? = null,
        serverName: String? = null,
    ) : this(buildChannel(target, plaintext, caCertificate, serverName), true, token, apiKey)

    /** Use an existing channel; [close] leaves it open. */
    constructor(channel: ManagedChannel, token: String? = null, apiKey: String? = null) :
        this(channel, false, token, apiKey)

    internal val stub: MongoRPCGrpcKt.MongoRPCCoroutineStub =
        MongoRPCGrpcKt.MongoRPCCoroutineStub(ClientInterceptors.intercept(channel, AuthInterceptor(token, apiKey)))

    /** A database handle. */
    fun database(name: String): Database = Database(this, name)

    /** Closes the connection. */
    override fun close() {
        if (!ownsChannel) return
        channel.shutdown()
        if (!channel.awaitTermination(5, TimeUnit.SECONDS)) channel.shutdownNow()
    }
}

/** A database on the server. */
class Database internal constructor(internal val client: MongoRPC, val name: String) {
    /** A collection handle. */
    fun collection(name: String): Collection = Collection(this, name)
}

private class AuthInterceptor(private val token: String?, private val apiKey: String?) : ClientInterceptor {
    override fun <Req, Resp> interceptCall(
        method: MethodDescriptor<Req, Resp>,
        callOptions: CallOptions,
        next: Channel,
    ): ClientCall<Req, Resp> = object : ForwardingClientCall.SimpleForwardingClientCall<Req, Resp>(next.newCall(method, callOptions)) {
        override fun start(listener: Listener<Resp>, headers: Metadata) {
            token?.let { headers.put(AUTHORIZATION, "Bearer $it") }
            apiKey?.let { headers.put(API_KEY, it) }
            super.start(listener, headers)
        }
    }

    companion object {
        val AUTHORIZATION: Metadata.Key<String> = Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER)
        val API_KEY: Metadata.Key<String> = Metadata.Key.of("x-api-key", Metadata.ASCII_STRING_MARSHALLER)
    }
}
