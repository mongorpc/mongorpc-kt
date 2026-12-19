# mongorpc-kt

Kotlin client for [MongoRPC](https://github.com/mongorpc/mongorpc), the open-source API layer for the MongoDB you already run. Coroutines and `Flow` throughout; runs on the JVM and Android (gRPC over OkHttp).

## Install

Releases go to Maven Central as `io.github.mongorpc:mongorpc-kt`, with versions that follow the server releases. Until the first one is out, build from source (below) or use `./gradlew publishToMavenLocal`.

```kotlin
dependencies {
    implementation("io.github.mongorpc:mongorpc-kt:2.0.0")
}
```

## Use

```kotlin
val client = MongoRPC("localhost:50051", token = jwt)   // remote hosts use TLS automatically
val todos = client.database("app").collection("todos")

val id = todos.insertOne(mapOf("title" to "Ship v2", "done" to false))
todos.updateById(id, mapOf("\$set" to mapOf("done" to true)))
val open = todos.find(mapOf("done" to false))
val one = todos.findById(id)          // null if missing
todos.deleteById(id)
client.close()
```

Documents are `Map<String, Any?>`. `_id` is a 24-character hex string; it is sent as an ObjectId. Values map to `Boolean`, `Int`, `Long`, `Double`, `String`, `ByteArray`, `Instant`, `List` and `Map`. Updates support `$set`, `$unset` and `$inc`.

### Retry-safe writes

Every write takes an optional `idempotencyKey`. The server applies a write with a given key at most once and returns the first result to retries, so `$inc` is safe to retry:

```kotlin
val key = UUID.randomUUID().toString()
todos.updateById(id, mapOf("\$inc" to mapOf("views" to 1)), idempotencyKey = key)  // resend the same key on retry
```

### Real-time changes

`watch()` is a `Flow` that survives disconnects: it keeps the latest resume token, reconnects with jittered backoff, and emits an event with `operationType == "resync"` when the server can no longer resume, so you know to re-read. Cancelling the collecting coroutine closes the stream.

```kotlin
todos.watch(options = WatchOptions(onResumeToken = { save(it) })).collect { change ->
    when (change.operationType) {
        "resync" -> reloadEverything()
        "delete" -> remove(change.documentId)
        else -> upsert(change.fullDocument)
    }
}
```

Pass `WatchOptions(resumeAfter = saved)` to continue after a restart. A token is reported only once the collector has handled the change before it, so a saved token never skips a change.

`onSnapshot(id)` emits the document (or `null`) now and after every change; `onQuerySnapshot(filter)` emits the matching documents. Both re-read after a resync.

## Connecting securely

The client uses TLS with the system trust store for every host except loopback (`localhost`, `127.0.0.1`, `[::1]`), so tokens and API keys are never sent in plaintext over the network. A local dev server needs no setup.

```kotlin
// Remote server: TLS by default.
val client = MongoRPC("api.example.com:443", token = jwt)

// Server with a private or self-signed CA.
val client = MongoRPC(
    "mongorpc.internal:50051",
    token = jwt,
    caCertificate = File("/etc/mongorpc/ca.pem").readBytes(),
)

// Plaintext to a non-loopback host, e.g. a dev server on your LAN.
// Credentials travel unencrypted.
val client = MongoRPC("192.168.1.20:50051", plaintext = true)
```

`plaintext = false` forces TLS on loopback too, and `serverName` checks the certificate against a different name than the one you dial. For anything else (client certificates, proxies), build a `ManagedChannel` yourself and pass it to `MongoRPC(channel, token = jwt)`.

## Build

```sh
git submodule update --init
./gradlew build
```

Code for the API is generated at build time from [mongorpc/proto](https://github.com/mongorpc/proto) (the `proto` submodule). To run the live tests against a server, set `MONGORPC_TEST_TARGET=host:port` and `MONGORPC_TEST_TOKEN=<jwt>`.

## License

Apache 2.0
