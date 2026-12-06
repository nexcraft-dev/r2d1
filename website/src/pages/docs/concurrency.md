---
layout: ../../layouts/DocsLayout.astro
title: Concurrency
description: Optimistic concurrency, create-once, update retry, per-document reindex, and revision ordering with R2 and D1.
---

R2D1 can protect a document from lost updates. The checks use the version (etag) of the R2 object.
They work with the R2 document store. They do not make R2 and D1 one distributed transaction.

The same features exist in the TypeScript edition from version 1.1.0. Both editions read and write
the same objects and tables.

## API

All methods are on `R2D1Collection`. A document store that cannot write conditionally (for example
the filesystem store) throws `UnsupportedOperationException`.

```java
// Read the document and its version.
Versioned<Order> read = orders.getVersioned("order-1").orElseThrow();

// Replace only if the object still has this version.
try {
  orders.put(new Order("order-1", "PAID"), read.version());
} catch (PersistenceException.Conflict conflict) {
  // Someone else wrote first. Read again.
} catch (PersistenceException.NotFound missing) {
  // The object was deleted.
}

// Create once. A second create for the same id fails.
orders.create(new Order("order-2", "NEW"));      // PersistenceException.AlreadyExists on a repeat

// Read, change, write with the version, and retry on conflict (5 attempts by default).
orders.update("order-1", order -> new Order(order.id(), "SHIPPED"));

// Repair the index row of one document.
ReindexResult result = orders.reindex("order-1"); // REINDEXED, REMOVED or NOOP
```

| Method | Result | Failure |
| --- | --- | --- |
| `getVersioned(id)` | `Optional<Versioned<T>>` with an opaque `version` | none for a missing document |
| `put(document, ifVersion)` | `WriteResult` with the new version | `Conflict`, `NotFound` |
| `create(document)` | `WriteResult` | `AlreadyExists` |
| `update(id, mutator[, maxAttempts])` | `Versioned<T>` | `NotFound`, `Conflict` after the last attempt |
| `reindex(id)` | `ReindexResult` | `PartialFailure` |

The version is the R2 etag without quotes. Treat it as an opaque string.

### How the checks work

- `put(document, ifVersion)` is one S3 request with `If-Match`. The condition and the write are
  atomic in R2. If R2 answers 412, R2D1 sends a HEAD request to tell "changed" (`Conflict`) from
  "deleted" (`NotFound`).
- `create` is one S3 request with `If-None-Match: *`. It is not a check followed by a write.
- A write that loses never changes the index.
- `update` reads, calls your function, and writes with the version it read. On `Conflict` it reads
  again and calls your function again. Keep the function free of side effects. If your function
  throws, `update` stops and does not retry. A write that was committed is never repeated. If only
  the index write fails, `update` throws `PartialFailure`.
- `reindex(id)` repeats up to 5 times: read the R2 state, write or delete the index row, then HEAD
  the object again. If the object changed in the meantime, it starts again. It is safe to run while
  normal writes continue, and safe to run twice. It returns `REINDEXED` when it wrote the row,
  `REMOVED` when the object is gone and it deleted a row, and `NOOP` when nothing changed.

### PartialFailure

`PersistenceException.PartialFailure` keeps `documentKey()`. It also has `collection()`, `id()`,
`revision()` (when revisions are on), and `step()` (`INDEX_UPSERT` or `INDEX_DELETE`, wire names
`index-upsert` and `index-delete`). Use these to queue `reindex(id)`.

## Revisions (opt-in)

An index write can arrive late. For example, writer A commits first and writer B commits second, but
B updates the index before A. Revisions stop the older write from replacing the newer row.

Enable revisions on the D1 index store:

```java
D1IndexStore index = new D1IndexStore(d1Config, true);
```

With revisions on:

- The R2 object has the custom metadata key `r2d1-rev`. It holds a base-10 unsigned integer. A
  missing key means 0.
- A new revision is `max(readRevision + 1, currentTimeMillis)`. The etag is an MD5 of the body, so a
  change from A to B and back to A gives the same etag. Without the clock term, an old writer could
  get a revision that is lower than the index.
- The D1 table gets the column `"_rev" INTEGER NOT NULL DEFAULT 0` when the collection opens. The
  change is additive and safe for tables that already have rows. Old rows have revision 0.
- The index write is guarded:
  `ON CONFLICT("document_id") DO UPDATE SET ..., "_rev" = excluded."_rev" WHERE excluded."_rev" >= "<table>"."_rev" RETURNING "document_id"`.
  If the statement returns no row, a newer revision is already in the index and the write is
  skipped.
- `_rev` is a reserved indexed-field name. A collection still has at most 5 indexed fields.

With revisions off (the default), the SQL and the table definition are the same as in earlier
versions. Conditional writes still work, but R2D1 writes no revision.

The JDBC index store does not support revisions yet. Conditional writes and `reindex(id)` still
work with it, but without the order guard. `reindex(id)` on JDBC reports `REMOVED` for a missing
document even if no row existed.

## Mixing with the TypeScript edition

Both editions can use one bucket and one D1 database when both enable revisions.

- A Java write without revisions does not write `r2d1-rev` and does not change `_rev`. A row that
  was written by TypeScript keeps its old revision until a revision-aware write changes it.
- Plain `put(document)` with revisions on writes revision `currentTimeMillis`. `put(document, ifVersion)` and `update` write `max(readRevision + 1, currentTimeMillis)`.
- `rebuildIndex()` keeps the revision of each document when revisions are on.

## Known limits

- The checks use the R2 etag. They are not a distributed transaction. R2 and D1 can still disagree
  until you run `reindex(id)`.
- A network error during a conditional write leaves the result unknown. The write may be committed.
- Do not mix unconditional `put` with `put(document, ifVersion)` or `update` for the same
  documents. `delete` is not conditional.
- A large clock difference between writers can give a revision that is too low.
- A late upsert can create a row for a deleted document again. `reindex(id)` removes it.
- Conditional `PutObject` (`If-Match`, `If-None-Match: *`) must be supported by your R2 bucket. The
  opt-in integration test checks this. The unit tests only check the requests that R2D1 sends.
