# Changelog

All notable changes to this project are recorded here. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/).

## [Unreleased]

### Added

- Optimistic concurrency on `R2D1Collection`: `getVersioned(id)`, `put(document, ifVersion)`,
  `create(document)`, and `update(id, mutator[, maxAttempts])`. The R2 store sends one `If-Match` or
  `If-None-Match: *` request, so the check and the write are atomic. A lost write does not change
  the index.
- `reindex(id)` repairs the index row of one document and returns `REINDEXED`, `REMOVED`, or
  `NOOP`.
- `PersistenceException.Conflict`, `NotFound`, and `AlreadyExists`. `PartialFailure` now has
  `collection()`, `id()`, `revision()`, and `step()`. `documentKey()` is unchanged.
- Opt-in revisions for the D1 index store (`new D1IndexStore(config, true)`): custom metadata key
  `r2d1-rev` on the R2 object, a `_rev` column in the D1 table, and a guarded upsert that keeps the
  row with the newer revision. The name `_rev` is reserved for indexed fields.
- SPI: `ConditionalDocumentStore`, `WriteCondition`, `VersionedDocument`, `DocumentVersion`,
  `ConditionFailedException`, and default methods `supportsRevisions()`, `upsert(entry, revision)`,
  and `deleteRow(key)` on `IndexStore`. Existing `DocumentStore` and `IndexStore` implementations
  compile and behave as before.
- Opt-in Cloudflare integration test for conditional writes (`ConcurrencyIntegrationTest`).
- Concurrency documentation page and design note.

### Limits

- The JDBC index store and the filesystem document store do not support revisions or conditional
  writes. The filesystem store throws `UnsupportedOperationException` for the new methods.
- Spring Boot, Micronaut, and Quarkus integrations have no configuration property for revisions yet.
