# Changelog

## 2.0.0 - 2026-12-19

### Added
- First Kotlin SDK: `MongoRPC` client (JWT or API key, plaintext or TLS, OkHttp transport for JVM and Android), `database()` / `collection()`, `findById`, `find` (reads every page), `findOne`, `countDocuments`, `insertOne`, `insertMany`, `updateById`, `updateMany`, `deleteById`, `deleteMany`.
- Optional `idempotencyKey` on every write.
- Resumable `watch()` as a `Flow`: reconnects with jittered backoff (0.5 s doubling to 30 s), resumes from the last token including heartbeats, emits `resync` once a fresh stream answers after `OUT_OF_RANGE` or a reconnect with no resume point, stops on auth and other fatal errors, and reports tokens only after the collector handled the change.
- `onSnapshot(id)` and `onQuerySnapshot(filter)` flows that re-read on resync and once the stream opens.
- Maven Central publishing as `io.github.mongorpc:mongorpc-kt`: a `v*` tag (or a manual run) publishes, once the Central Portal token and GPG signing key are set as repository secrets.
- CI: build and unit tests, plus live tests against a server built from mongorpc/mongorpc main on a MongoDB replica set.
