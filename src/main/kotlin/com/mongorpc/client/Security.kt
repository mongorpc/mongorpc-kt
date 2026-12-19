package com.mongorpc.client

import io.grpc.ChannelCredentials
import io.grpc.Grpc
import io.grpc.InsecureChannelCredentials
import io.grpc.ManagedChannel
import io.grpc.TlsChannelCredentials
import java.io.ByteArrayInputStream

/**
 * Whether a gRPC [target] (`host:port`, `dns:///host:port`, `[::1]:port`)
 * names this machine: `localhost`, `*.localhost`, `127.0.0.0/8` or `::1`.
 */
internal fun isLoopbackTarget(target: String): Boolean {
    var t = target
    val scheme = t.indexOf(":///")
    if (scheme >= 0) {
        t = t.substring(scheme + 4)
    } else if (t.startsWith("dns://")) {
        val rest = t.removePrefix("dns://")
        val slash = rest.indexOf('/')
        if (slash >= 0) t = rest.substring(slash + 1)
    }
    val host = when {
        t.startsWith("[") -> t.substring(1, t.indexOf(']').takeIf { it > 0 } ?: t.length)
        t.count { it == ':' } == 1 -> t.substringBefore(':')
        else -> t
    }
    return isLoopbackHost(host)
}

internal fun isLoopbackHost(host: String): Boolean {
    val h = host.lowercase().removeSurrounding("[", "]").removeSuffix(".")
    if (h == "localhost" || h.endsWith(".localhost")) return true
    if (h == "::1" || h == "0:0:0:0:0:0:0:1") return true
    val parts = h.split('.')
    return parts.size == 4 && parts[0] == "127" &&
        parts.all { p -> p.length in 1..3 && p.all(Char::isDigit) && p.toInt() <= 255 }
}

/**
 * Picks plaintext or TLS for [target]. [plaintext] `true` forces plaintext and
 * `false` forces TLS; when null, TLS is used unless the target is loopback and
 * no TLS setting ([caCertificate], [serverName]) was given.
 */
internal fun channelCredentials(
    target: String,
    plaintext: Boolean?,
    caCertificate: ByteArray?,
    serverName: String?,
): ChannelCredentials {
    val wantsTls = caCertificate != null || serverName != null
    if (plaintext == true) {
        require(!wantsTls) { "plaintext = true cannot be combined with caCertificate or serverName" }
        return InsecureChannelCredentials.create()
    }
    if (plaintext == null && !wantsTls && isLoopbackTarget(target)) {
        return InsecureChannelCredentials.create()
    }
    val tls = TlsChannelCredentials.newBuilder()
    if (caCertificate != null) tls.trustManager(ByteArrayInputStream(caCertificate))
    return tls.build()
}

internal fun buildChannel(
    target: String,
    plaintext: Boolean?,
    caCertificate: ByteArray?,
    serverName: String?,
): ManagedChannel {
    val builder = Grpc.newChannelBuilder(target, channelCredentials(target, plaintext, caCertificate, serverName))
    if (serverName != null) builder.overrideAuthority(serverName)
    return builder.build()
}
