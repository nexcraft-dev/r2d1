# Design: optimistic concurrency, create-if-absent, and per-document reindex

Status: implemented in the Java library for the R2 document store and the D1 index store. The
TypeScript package (`r2d1-ts`, 1.1.0) is the reference implementation. This note records the Java
design and the wire contract that both editions share.

## Why

An order system that uses R2D1 as its only database needs three things:

- State changes must not overwrite each other (compare-and-swap, CAS).
- Unique keys must be created only once (create-if-absent).
- A failed index write must be repairable for one document, without a full `rebuildIndex()`.

## Java state before this change

- `DocumentStore` had `list`, `put`, `get`, and `delete`. `StoredDocument` held only bytes.
- `R2DocumentStore.put` sent a plain `PutObjectRequest` without conditions.
- The only repair was `rebuildIndex()`. It is not atomic.
- `document_id` was the only reserved index field name.

## Design

### SPI (additive)

- `ConditionalDocumentStore extends DocumentStore` adds `getVersioned`, `head`, and
  `write(key, document, WriteCondition, OptionalLong revision)`. `WriteCondition` is `None`,
  `IfVersion(version)`, or `IfAbsent`. A failed condition completes with
  `ConditionFailedException`. A missing object on `IfVersion` completes with
  `DocumentNotFoundException`.
- `IndexStore` gets default methods: `supportsRevisions()` (false), `upsert(entry, revision)`
  (returns whether the row was applied), and `deleteRow(key)` (returns whether a row existed).
  Existing implementations are unchanged.
- The filesystem store does not implement `ConditionalDocumentStore`. The new collection methods
  throw `UnsupportedOperationException` for it.

### R2 (wire contract)

| Item | Value |
|------|-------|
| Revision storage | R2 custom metadata key `r2d1-rev` (S3 header `x-amz-meta-r2d1-rev`) |
| Revision format | Base-10 unsigned integer string. A missing or unparsable value is read as absent (0). |
| Version token | The etag without quotes. Opaque. |
| Conditional replace | One `PutObject` with `If-Match: "<etag>"` |
| Create-if-absent | One `PutObject` with `If-None-Match: *` |
| 412 on replace | A `HEAD` request tells "changed" (`Conflict`) from "gone" (`NotFound`). A 404 on the put is `NotFound`. |
| New revision | `max(readRevision + 1, currentTimeMillis)` for `update` and `put(ifVersion)` (which reads the revision with a `HEAD`). `currentTimeMillis` for `create` and plain `put`. |

Revisions are written only when the index store reports `supportsRevisions()`.

### D1

| Item | Value |
|------|-------|
| Option | `new D1IndexStore(config, true)` (default false) |
| Column | `"_rev" INTEGER NOT NULL DEFAULT 0`. Created with the table, or added with `ALTER TABLE ... ADD COLUMN` when the collection opens. Old rows have 0. |
| Reserved name | `_rev` is always reserved for indexed fields. |
| Upsert | `INSERT ... ON CONFLICT("document_id") DO UPDATE SET ..., "_rev" = excluded."_rev" WHERE excluded."_rev" >= "<table>"."_rev" RETURNING "document_id"`. A returned row means "applied". |
| Revisions off | SQL and DDL are the same as before. |

The guard uses `>=`. A plain write that keeps the same revision can still update the row.

### Collection API

`getVersioned`, `put(document, ifVersion)`, `create`, `update(id, mutator[, maxAttempts])`, and
`reindex(id)` on `R2D1Collection` (default methods that throw `UnsupportedOperationException`).

- Errors: `PersistenceException.Conflict`, `NotFound`, `AlreadyExists`. `PartialFailure` gets
  `collection()`, `id()`, `revision()`, and `step()`.
- A lost write never touches the index. A committed write is never repeated by `update`.
- `reindex(id)`: up to 5 rounds of "read state, write or delete the row, `HEAD` again". It returns
  `REINDEXED`, `REMOVED`, or `NOOP`.

## Differences from the task statement

- The JDBC index store has no revisions yet (D1 only). Conditional writes and `reindex(id)` work with
  it, without the order guard.
- The option name is a constructor argument of `D1IndexStore`, not a schema option object.
- Spring Boot, Micronaut, and Quarkus have no property for revisions yet.
- Exception names follow the existing nested style (`PersistenceException.Conflict`) and not
  `ConflictError`.
- A malformed `r2d1-rev` value is read as 0 in Java. The TypeScript package throws.
- `rebuildIndex()` keeps the revision of each document when revisions are on (as in TypeScript).
- Cross-edition tests against the TypeScript package were not run (see the PR description). The
  contract was compared by reading `r2d1-ts` v1.1.0 (`docs/design/cas-and-reindex.md`,
  `src/storage/revision.ts`, `src/storage/d1.ts`, `src/core/collection.ts`).

## Open points

- Verify `If-Match` and `If-None-Match: *` on `PutObject` against real R2 with the opt-in
  `ConcurrencyIntegrationTest`.
- JDBC revisions need a dialect-specific guard (`ON CONFLICT ... WHERE` for SQLite,
  `MERGE ... WHEN MATCHED AND` for H2 and HSQLDB).
