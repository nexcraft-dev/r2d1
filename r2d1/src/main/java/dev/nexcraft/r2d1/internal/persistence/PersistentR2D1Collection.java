package dev.nexcraft.r2d1.internal.persistence;

import dev.nexcraft.r2d1.DocumentCodec;
import dev.nexcraft.r2d1.Page;
import dev.nexcraft.r2d1.PersistenceException;
import dev.nexcraft.r2d1.Query;
import dev.nexcraft.r2d1.Query.Request;
import dev.nexcraft.r2d1.R2D1Collection;
import dev.nexcraft.r2d1.ReindexResult;
import dev.nexcraft.r2d1.Versioned;
import dev.nexcraft.r2d1.WriteResult;
import dev.nexcraft.r2d1.spi.ConditionFailedException;
import dev.nexcraft.r2d1.spi.ConditionalDocumentStore;
import dev.nexcraft.r2d1.spi.DocumentCursor;
import dev.nexcraft.r2d1.spi.DocumentKey;
import dev.nexcraft.r2d1.spi.DocumentNotFoundException;
import dev.nexcraft.r2d1.spi.DocumentPage;
import dev.nexcraft.r2d1.spi.DocumentStore;
import dev.nexcraft.r2d1.spi.DocumentVersion;
import dev.nexcraft.r2d1.spi.IndexEntry;
import dev.nexcraft.r2d1.spi.IndexQuery;
import dev.nexcraft.r2d1.spi.IndexStore;
import dev.nexcraft.r2d1.spi.StoredDocument;
import dev.nexcraft.r2d1.spi.VersionedDocument;
import dev.nexcraft.r2d1.spi.WriteCondition;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.UnaryOperator;
import org.jspecify.annotations.Nullable;

/** Synchronous collection facade over one fully composed asynchronous persistence pipeline. */
final class PersistentR2D1Collection<T> implements R2D1Collection<T> {

  private static final int REBUILD_PAGE_SIZE = 100;
  private static final int REINDEX_ATTEMPTS = 5;

  private final DocumentMetadata<T> metadata;
  private final DocumentStore documentStore;
  private final IndexStore indexStore;
  private final DocumentCodec documentCodec;
  private final LongSupplier clock;

  PersistentR2D1Collection(
      DocumentMetadata<T> metadata,
      DocumentStore documentStore,
      IndexStore indexStore,
      DocumentCodec documentCodec) {
    this(metadata, documentStore, indexStore, documentCodec, System::currentTimeMillis);
  }

  PersistentR2D1Collection(
      DocumentMetadata<T> metadata,
      DocumentStore documentStore,
      IndexStore indexStore,
      DocumentCodec documentCodec,
      LongSupplier clock) {
    this.clock = Objects.requireNonNull(clock, "clock");
    this.metadata = Objects.requireNonNull(metadata, "metadata");
    this.documentStore = Objects.requireNonNull(documentStore, "documentStore");
    this.indexStore = Objects.requireNonNull(indexStore, "indexStore");
    this.documentCodec = Objects.requireNonNull(documentCodec, "documentCodec");
  }

  @Override
  public void put(T document) {
    Objects.requireNonNull(document, "document");
    IndexEntry entry = metadata.indexEntry(document);
    DocumentKey key = entry.documentKey();
    StoredDocument storedDocument =
        Objects.requireNonNull(documentCodec.serialize(document), "documentCodec returned null");

    if (revisionsActive()) {
      OptionalLong revision = OptionalLong.of(clock.getAsLong());
      CompletionStage<@Nullable Void> revisioned =
          StageSupport.invoke(
                  () ->
                      conditionalStore()
                          .write(key, storedDocument, WriteCondition.none(), revision))
              .thenCompose(ignored -> upsertIndex(key, entry, revision));
      StageSupport.await(revisioned);
      return;
    }
    CompletionStage<@Nullable Void> pipeline =
        StageSupport.invoke(() -> documentStore.put(key, storedDocument))
            .thenCompose(ignored -> upsertIndex(key, entry, OptionalLong.empty()));
    StageSupport.await(pipeline);
  }

  @Override
  public Optional<Versioned<T>> getVersioned(String id) {
    DocumentKey key = metadata.key(id);
    ConditionalDocumentStore store = conditionalStore();
    Optional<VersionedDocument> stored =
        StageSupport.await(StageSupport.invoke(() -> store.getVersioned(key)));
    return Objects.requireNonNull(stored, "documentStore returned null")
        .map(value -> new Versioned<>(deserialize(value.document()), value.version()));
  }

  @Override
  public WriteResult put(T document, String ifVersion) {
    Objects.requireNonNull(document, "document");
    Objects.requireNonNull(ifVersion, "ifVersion");
    OptionalLong revision = OptionalLong.empty();
    if (revisionsActive()) {
      // The revision only orders index writes, so this head read need not be atomic.
      DocumentKey key = metadata.key(document);
      Optional<DocumentVersion> head =
          StageSupport.await(StageSupport.invoke(() -> conditionalStore().head(key)));
      DocumentVersion current =
          Objects.requireNonNull(head, "documentStore returned null")
              .orElseThrow(
                  () ->
                      new PersistenceException.NotFound(
                          "Document does not exist: " + key.collection() + "/" + key.id(),
                          key,
                          null));
      if (!current.version().equals(ifVersion)) {
        throw new PersistenceException.Conflict(
            "Document changed: " + key.collection() + "/" + key.id(), key, null);
      }
      revision = OptionalLong.of(Math.max(current.revision().orElse(0L) + 1L, clock.getAsLong()));
    }
    return conditionalWrite(document, WriteCondition.ifVersion(ifVersion), revision);
  }

  @Override
  public WriteResult create(T document) {
    Objects.requireNonNull(document, "document");
    return conditionalWrite(document, WriteCondition.ifAbsent(), OptionalLong.empty());
  }

  @Override
  public Versioned<T> update(String id, UnaryOperator<T> mutator, int maxAttempts) {
    Objects.requireNonNull(mutator, "mutator");
    if (maxAttempts < 1) {
      throw new IllegalArgumentException("maxAttempts must be at least 1");
    }
    DocumentKey key = metadata.key(id);
    ConditionalDocumentStore store = conditionalStore();
    PersistenceException.Conflict lastConflict = null;
    for (int attempt = 1; attempt <= maxAttempts; attempt++) {
      Optional<VersionedDocument> current =
          StageSupport.await(StageSupport.invoke(() -> store.getVersioned(key)));
      VersionedDocument read =
          Objects.requireNonNull(current, "documentStore returned null")
              .orElseThrow(
                  () ->
                      new PersistenceException.NotFound(
                          "Document does not exist: " + key.collection() + "/" + key.id(),
                          key,
                          null));
      T next =
          Objects.requireNonNull(
              mutator.apply(deserialize(read.document())), "mutator returned null");
      if (!metadata.key(next).equals(key)) {
        throw new IllegalArgumentException("mutator must not change the document id");
      }
      OptionalLong revision =
          revisionsActive()
              ? OptionalLong.of(Math.max(read.revision().orElse(0L) + 1L, clock.getAsLong()))
              : OptionalLong.empty();
      try {
        WriteResult written =
            conditionalWrite(next, WriteCondition.ifVersion(read.version()), revision);
        return new Versioned<>(next, written.version());
      } catch (PersistenceException.Conflict conflict) {
        lastConflict = conflict;
      }
    }
    throw new PersistenceException.Conflict(
        "Update lost " + maxAttempts + " attempts: " + key.collection() + "/" + key.id(),
        key,
        lastConflict);
  }

  @Override
  public ReindexResult reindex(String id) {
    DocumentKey key = metadata.key(id);
    ConditionalDocumentStore store = conditionalStore();
    for (int attempt = 1; attempt <= REINDEX_ATTEMPTS; attempt++) {
      Optional<VersionedDocument> state =
          Objects.requireNonNull(
              StageSupport.await(StageSupport.invoke(() -> store.getVersioned(key))),
              "documentStore returned null");
      ReindexResult result =
          state.isPresent() ? reindexExisting(key, state.get()) : reindexAbsent(key);
      Optional<DocumentVersion> after =
          Objects.requireNonNull(
              StageSupport.await(StageSupport.invoke(() -> store.head(key))),
              "documentStore returned null");
      if (sameState(state, after)) {
        return result;
      }
    }
    throw new PersistenceException.Conflict(
        "Document kept changing during reindex: " + key.collection() + "/" + key.id(), key, null);
  }

  private ReindexResult reindexExisting(DocumentKey key, VersionedDocument stored) {
    IndexEntry entry = metadata.indexEntry(deserialize(stored.document()));
    if (!entry.documentKey().equals(key)) {
      throw new PersistenceException.InconsistentState(
          "Authoritative document key does not match its content: "
              + key.collection()
              + "/"
              + key.id(),
          key,
          new IllegalStateException(
              "Document content identifies "
                  + entry.documentKey().collection()
                  + "/"
                  + entry.documentKey().id()));
    }
    OptionalLong revision =
        revisionsActive() ? OptionalLong.of(stored.revision().orElse(0L)) : OptionalLong.empty();
    boolean applied =
        StageSupport.await(
            StageSupport.mapFailure(
                StageSupport.invoke(
                    () ->
                        revision.isPresent()
                            ? indexStore.upsert(entry, revision.getAsLong())
                            : indexStore.upsert(entry).thenApply(ignored -> true)),
                failure ->
                    partialFailure(
                        key,
                        PersistenceException.PartialFailure.Step.INDEX_UPSERT,
                        revision,
                        failure)));
    return applied ? ReindexResult.REINDEXED : ReindexResult.NOOP;
  }

  private ReindexResult reindexAbsent(DocumentKey key) {
    boolean removed =
        StageSupport.await(
            StageSupport.mapFailure(
                StageSupport.invoke(() -> indexStore.deleteRow(key)),
                failure ->
                    partialFailure(
                        key,
                        PersistenceException.PartialFailure.Step.INDEX_DELETE,
                        OptionalLong.empty(),
                        failure)));
    return removed ? ReindexResult.REMOVED : ReindexResult.NOOP;
  }

  private static boolean sameState(
      Optional<VersionedDocument> before, Optional<DocumentVersion> after) {
    if (before.isEmpty() || after.isEmpty()) {
      return before.isEmpty() && after.isEmpty();
    }
    return before.get().version().equals(after.get().version());
  }

  private WriteResult conditionalWrite(
      T document, WriteCondition condition, OptionalLong explicitRevision) {
    ConditionalDocumentStore store = conditionalStore();
    IndexEntry entry = metadata.indexEntry(document);
    DocumentKey key = entry.documentKey();
    StoredDocument storedDocument =
        Objects.requireNonNull(documentCodec.serialize(document), "documentCodec returned null");
    OptionalLong revision =
        explicitRevision.isPresent()
            ? explicitRevision
            : revisionsActive() ? OptionalLong.of(clock.getAsLong()) : OptionalLong.empty();

    CompletionStage<WriteResult> pipeline =
        StageSupport.mapFailure(
                StageSupport.invoke(() -> store.write(key, storedDocument, condition, revision)),
                failure -> mapConditionFailure(key, condition, failure))
            .thenCompose(
                version ->
                    upsertIndex(key, entry, revision)
                        .thenApply(ignored -> new WriteResult(version)));
    return StageSupport.await(pipeline);
  }

  private static Throwable mapConditionFailure(
      DocumentKey key, WriteCondition condition, Throwable failure) {
    String name = key.collection() + "/" + key.id();
    if (failure instanceof ConditionFailedException) {
      return condition instanceof WriteCondition.IfAbsent
          ? new PersistenceException.AlreadyExists("Document already exists: " + name, key, failure)
          : new PersistenceException.Conflict("Document changed: " + name, key, failure);
    }
    if (failure instanceof DocumentNotFoundException) {
      return new PersistenceException.NotFound("Document does not exist: " + name, key, failure);
    }
    return failure;
  }

  private boolean revisionsActive() {
    return indexStore.supportsRevisions() && documentStore instanceof ConditionalDocumentStore;
  }

  private ConditionalDocumentStore conditionalStore() {
    if (documentStore instanceof ConditionalDocumentStore conditional) {
      return conditional;
    }
    throw new UnsupportedOperationException(
        "DocumentStore does not support conditional writes: " + documentStore.getClass().getName());
  }

  @Override
  public Optional<T> get(String id) {
    DocumentKey key = metadata.key(id);
    CompletionStage<Optional<StoredDocument>> storedDocument = recoverNotFound(key);
    CompletionStage<Optional<T>> pipeline =
        storedDocument.thenApply(value -> value.map(this::deserialize));
    return StageSupport.await(pipeline);
  }

  @Override
  public void delete(String id) {
    DocumentKey key = metadata.key(id);
    CompletionStage<@Nullable Void> pipeline =
        StageSupport.invoke(() -> documentStore.delete(key))
            .thenCompose(ignored -> deleteIndex(key));
    StageSupport.await(pipeline);
  }

  @Override
  public void rebuildIndex() {
    CompletionStage<@Nullable Void> pipeline =
        prepareRebuildPage(null)
            .thenCompose(
                firstPage ->
                    StageSupport.invoke(() -> indexStore.clear(metadata.collection()))
                        .thenCompose(ignored -> rebuildFrom(firstPage)));
    StageSupport.await(pipeline);
  }

  @Override
  public Query<T> query() {
    return Query.create(this::fetch);
  }

  private Page<T> fetch(Request request) {
    IndexQuery query = metadata.indexQuery(request);
    CompletionStage<Page<T>> pipeline =
        StageSupport.invoke(() -> indexStore.query(query))
            .thenCompose(
                page ->
                    fetchDocuments(page.documentKeys(), this::fetchQueryDocument)
                        .thenApply(
                            documents ->
                                new Page<>(
                                    documents,
                                    page.nextCursor().map(CursorCodec::encode).orElse(null))));
    return StageSupport.await(pipeline);
  }

  private CompletionStage<@Nullable Void> upsertIndex(
      DocumentKey key, IndexEntry entry, OptionalLong revision) {
    CompletionStage<@Nullable Void> upsert =
        revision.isPresent()
            ? StageSupport.invoke(() -> indexStore.upsert(entry, revision.getAsLong()))
                .thenApply(ignored -> null)
            : StageSupport.invoke(() -> indexStore.upsert(entry));
    return StageSupport.mapFailure(
        upsert,
        failure ->
            partialFailure(
                key, PersistenceException.PartialFailure.Step.INDEX_UPSERT, revision, failure));
  }

  private static PersistenceException.PartialFailure partialFailure(
      DocumentKey key,
      PersistenceException.PartialFailure.Step step,
      OptionalLong revision,
      Throwable failure) {
    String detail =
        step == PersistenceException.PartialFailure.Step.INDEX_UPSERT
            ? "Document write succeeded but index upsert failed: "
            : "Authoritative document delete succeeded but index cleanup failed: ";
    return new PersistenceException.PartialFailure(
        detail + key.collection() + "/" + key.id(), key, failure, step, revision);
  }

  private CompletionStage<@Nullable Void> deleteIndex(DocumentKey key) {
    return StageSupport.mapFailure(
        StageSupport.invoke(() -> indexStore.delete(key)),
        failure ->
            partialFailure(
                key,
                PersistenceException.PartialFailure.Step.INDEX_DELETE,
                OptionalLong.empty(),
                failure));
  }

  private CompletionStage<Optional<StoredDocument>> recoverNotFound(DocumentKey key) {
    CompletableFuture<Optional<StoredDocument>> result = new CompletableFuture<>();
    StageSupport.invoke(() -> documentStore.get(key))
        .whenComplete(
            (document, failure) -> {
              if (failure == null) {
                if (document == null) {
                  result.completeExceptionally(
                      new NullPointerException("documentStore returned null document"));
                } else {
                  result.complete(Optional.of(document));
                }
                return;
              }
              Throwable cause = StageSupport.unwrap(failure);
              if (cause instanceof DocumentNotFoundException) {
                result.complete(Optional.empty());
              } else {
                result.completeExceptionally(cause);
              }
            });
    return result;
  }

  private CompletionStage<RebuildPage> prepareRebuildPage(@Nullable DocumentCursor cursor) {
    return StageSupport.invoke(
            () -> documentStore.list(metadata.collection(), cursor, REBUILD_PAGE_SIZE))
        .thenCompose(
            page -> {
              DocumentPage listedPage =
                  Objects.requireNonNull(page, "documentStore returned null page");
              validateListedKeys(listedPage.documentKeys());
              Map<DocumentKey, Long> revisions = new ConcurrentHashMap<>();
              Function<DocumentKey, CompletionStage<T>> fetcher =
                  revisionsActive()
                      ? key -> fetchRebuildRevisioned(key, revisions)
                      : this::fetchRebuildDocument;
              return fetchDocuments(listedPage.documentKeys(), fetcher)
                  .thenApply(
                      documents ->
                          new RebuildPage(
                              rebuildEntries(listedPage.documentKeys(), documents),
                              Map.copyOf(revisions),
                              listedPage.nextCursor()));
            });
  }

  private CompletionStage<@Nullable Void> rebuildFrom(RebuildPage page) {
    return upsertEntries(page.entries(), page.revisions())
        .thenCompose(
            ignored -> {
              if (page.nextCursor().isEmpty()) {
                return CompletableFuture.<@Nullable Void>completedFuture(null);
              }
              return prepareRebuildPage(page.nextCursor().orElseThrow())
                  .thenCompose(this::rebuildFrom);
            });
  }

  private CompletionStage<@Nullable Void> upsertEntries(
      List<IndexEntry> entries, Map<DocumentKey, Long> revisions) {
    CompletionStage<@Nullable Void> pipeline =
        CompletableFuture.<@Nullable Void>completedFuture(null);
    for (IndexEntry entry : entries) {
      Long revision = revisions.get(entry.documentKey());
      pipeline =
          pipeline.thenCompose(
              ignored ->
                  revision == null
                      ? StageSupport.invoke(() -> indexStore.upsert(entry))
                      : StageSupport.invoke(() -> indexStore.upsert(entry, revision))
                          .thenApply(applied -> null));
    }
    return pipeline;
  }

  private List<IndexEntry> rebuildEntries(List<DocumentKey> keys, List<T> documents) {
    List<IndexEntry> entries = new ArrayList<>(documents.size());
    for (int index = 0; index < documents.size(); index++) {
      DocumentKey listedKey = keys.get(index);
      IndexEntry entry = metadata.indexEntry(documents.get(index));
      if (!entry.documentKey().equals(listedKey)) {
        IllegalStateException mismatch =
            new IllegalStateException(
                "Document content identifies "
                    + entry.documentKey().collection()
                    + "/"
                    + entry.documentKey().id());
        throw new PersistenceException.InconsistentState(
            "Authoritative document key does not match its content: "
                + listedKey.collection()
                + "/"
                + listedKey.id(),
            listedKey,
            mismatch);
      }
      entries.add(entry);
    }
    return List.copyOf(entries);
  }

  private void validateListedKeys(List<DocumentKey> keys) {
    for (DocumentKey key : keys) {
      if (!metadata.collection().equals(key.collection())) {
        throw new PersistenceException(
            "Document listing returned a key outside collection "
                + metadata.collection()
                + ": "
                + key.collection()
                + "/"
                + key.id());
      }
    }
  }

  private CompletionStage<List<T>> fetchDocuments(
      List<DocumentKey> keys, Function<DocumentKey, CompletionStage<T>> fetcher) {
    List<CompletionStage<T>> fetches = new ArrayList<>(keys.size());
    for (DocumentKey key : keys) {
      fetches.add(fetcher.apply(key));
    }

    CompletionStage<List<T>> accumulated =
        CompletableFuture.completedFuture(new ArrayList<>(fetches.size()));
    for (CompletionStage<T> fetch : fetches) {
      accumulated =
          accumulated.thenCombine(
              fetch,
              (documents, document) -> {
                documents.add(document);
                return documents;
              });
    }
    return accumulated.thenApply(List::copyOf);
  }

  private CompletionStage<T> fetchQueryDocument(DocumentKey key) {
    return fetchDocument(
        key,
        "Index references a missing authoritative document: " + key.collection() + "/" + key.id());
  }

  private CompletionStage<T> fetchRebuildDocument(DocumentKey key) {
    return fetchDocument(
        key,
        "Authoritative listing references a missing document: "
            + key.collection()
            + "/"
            + key.id());
  }

  /** Reads the document and remembers its revision, so a rebuild keeps each row's revision. */
  private CompletionStage<T> fetchRebuildRevisioned(
      DocumentKey key, Map<DocumentKey, Long> revisions) {
    String missing =
        "Authoritative listing references a missing document: " + key.collection() + "/" + key.id();
    return StageSupport.invoke(() -> conditionalStore().getVersioned(key))
        .thenApply(
            found -> {
              VersionedDocument versioned =
                  Objects.requireNonNull(found, "documentStore returned null")
                      .orElseThrow(
                          () ->
                              new PersistenceException.InconsistentState(
                                  missing, key, new DocumentNotFoundException(key)));
              revisions.put(key, versioned.revision().orElse(0L));
              return deserialize(versioned.document());
            });
  }

  private CompletionStage<T> fetchDocument(DocumentKey key, String missingMessage) {
    CompletionStage<StoredDocument> consistentDocument =
        StageSupport.mapFailure(
            StageSupport.invoke(() -> documentStore.get(key)),
            failure -> {
              if (failure instanceof DocumentNotFoundException) {
                return new PersistenceException.InconsistentState(missingMessage, key, failure);
              }
              return failure;
            });
    return consistentDocument.thenApply(
        document ->
            deserialize(Objects.requireNonNull(document, "documentStore returned null document")));
  }

  private T deserialize(StoredDocument document) {
    return Objects.requireNonNull(
        documentCodec.deserialize(document, metadata.documentType()),
        "documentCodec returned null");
  }

  private record RebuildPage(
      List<IndexEntry> entries,
      Map<DocumentKey, Long> revisions,
      Optional<DocumentCursor> nextCursor) {}
}
