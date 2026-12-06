package dev.nexcraft.r2d1;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.nexcraft.r2d1.annotation.Document;
import dev.nexcraft.r2d1.annotation.Id;
import dev.nexcraft.r2d1.annotation.Index;
import dev.nexcraft.r2d1.spi.ConditionFailedException;
import dev.nexcraft.r2d1.spi.ConditionalDocumentStore;
import dev.nexcraft.r2d1.spi.DocumentCursor;
import dev.nexcraft.r2d1.spi.DocumentKey;
import dev.nexcraft.r2d1.spi.DocumentNotFoundException;
import dev.nexcraft.r2d1.spi.DocumentPage;
import dev.nexcraft.r2d1.spi.DocumentVersion;
import dev.nexcraft.r2d1.spi.IndexEntry;
import dev.nexcraft.r2d1.spi.IndexPage;
import dev.nexcraft.r2d1.spi.IndexQuery;
import dev.nexcraft.r2d1.spi.IndexStore;
import dev.nexcraft.r2d1.spi.IndexValue;
import dev.nexcraft.r2d1.spi.StorageException;
import dev.nexcraft.r2d1.spi.StoredDocument;
import dev.nexcraft.r2d1.spi.VersionedDocument;
import dev.nexcraft.r2d1.spi.WriteCondition;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

@NullMarked
class ConditionalWriteTest {

  @Test
  void fiftyConcurrentWritesWithTheSameVersionHaveExactlyOneWinner() throws Exception {
    Fixture fixture = new Fixture(true);
    R2D1Collection<Counter> counters = fixture.collection();
    counters.put(new Counter("c", 0L));
    String version = counters.getVersioned("c").orElseThrow().version();

    List<Object> outcomes =
        runConcurrently(
            50, index -> () -> counters.put(new Counter("c", (long) index + 1), version));

    assertThat(outcomes).filteredOn(WriteResult.class::isInstance).hasSize(1);
    assertThat(outcomes).filteredOn(PersistenceException.Conflict.class::isInstance).hasSize(49);
  }

  @Test
  void fiftyConcurrentUpdatesCountToFifty() throws Exception {
    Fixture fixture = new Fixture(true);
    R2D1Collection<Counter> counters = fixture.collection();
    counters.put(new Counter("c", 0L));

    runConcurrently(
        50, index -> () -> counters.update("c", c -> new Counter("c", c.count() + 1), 100));

    assertThat(counters.get("c").orElseThrow().count()).isEqualTo(50L);
    assertThat(fixture.indexes.rows.get("c").entry().values().get("count"))
        .isEqualTo(new IndexValue.LongValue(50L));
  }

  @Test
  void twentyConcurrentCreatesHaveExactlyOneWinner() throws Exception {
    Fixture fixture = new Fixture(true);
    R2D1Collection<Counter> counters = fixture.collection();

    List<Object> outcomes =
        runConcurrently(20, index -> () -> counters.create(new Counter("same", (long) index)));

    assertThat(outcomes).filteredOn(WriteResult.class::isInstance).hasSize(1);
    assertThat(outcomes)
        .filteredOn(PersistenceException.AlreadyExists.class::isInstance)
        .hasSize(19);
  }

  @Test
  void lostConditionalWriteDoesNotTouchTheIndex() {
    Fixture fixture = new Fixture(true);
    R2D1Collection<Counter> counters = fixture.collection();
    counters.put(new Counter("c", 1L));
    String stale = counters.getVersioned("c").orElseThrow().version();
    counters.put(new Counter("c", 2L));
    int upsertsBefore = fixture.indexes.upsertCalls;

    assertThatThrownBy(() -> counters.put(new Counter("c", 99L), stale))
        .isInstanceOf(PersistenceException.Conflict.class);

    assertThat(fixture.indexes.upsertCalls).isEqualTo(upsertsBefore);
    assertThat(fixture.indexes.rows.get("c").entry().values().get("count"))
        .isEqualTo(new IndexValue.LongValue(2L));
  }

  @Test
  void conditionalWriteOnAMissingDocumentIsNotFound() {
    Fixture fixture = new Fixture(true);

    assertThatThrownBy(() -> fixture.collection().put(new Counter("none", 1L), "v"))
        .isInstanceOf(PersistenceException.NotFound.class);
    assertThat(fixture.indexes.rows).isEmpty();
  }

  @Test
  void createRejectsAnExistingDocumentAndKeepsIndexAndContent() {
    Fixture fixture = new Fixture(true);
    R2D1Collection<Counter> counters = fixture.collection();
    counters.create(new Counter("c", 1L));

    assertThatThrownBy(() -> counters.create(new Counter("c", 2L)))
        .isInstanceOf(PersistenceException.AlreadyExists.class);

    assertThat(counters.get("c").orElseThrow().count()).isEqualTo(1L);
    assertThat(fixture.indexes.rows.get("c").entry().values().get("count"))
        .isEqualTo(new IndexValue.LongValue(1L));
  }

  @Test
  void indexFailureAfterACommittedWriteIsAPartialFailureWithRepairData() {
    Fixture fixture = new Fixture(true);
    R2D1Collection<Counter> counters = fixture.collection();
    counters.create(new Counter("c", 1L));
    String version = counters.getVersioned("c").orElseThrow().version();
    fixture.indexes.failUpserts = true;

    Throwable failure =
        org.assertj.core.api.Assertions.catchThrowable(
            () -> counters.put(new Counter("c", 2L), version));

    assertThat(failure).isInstanceOf(PersistenceException.PartialFailure.class);
    PersistenceException.PartialFailure partial = (PersistenceException.PartialFailure) failure;
    assertThat(partial.collection()).isEqualTo("counters");
    assertThat(partial.id()).isEqualTo("c");
    assertThat(partial.documentKey()).isEqualTo(new DocumentKey("counters", "c"));
    assertThat(partial.step()).contains(PersistenceException.PartialFailure.Step.INDEX_UPSERT);
    assertThat(partial.step().orElseThrow().label()).isEqualTo("index-upsert");
    assertThat(partial.revision()).isPresent();
    assertThat(counters.get("c").orElseThrow().count()).isEqualTo(2L);

    fixture.indexes.failUpserts = false;
    assertThat(counters.reindex("c")).isEqualTo(ReindexResult.REINDEXED);
    assertThat(counters.reindex("c")).isEqualTo(ReindexResult.REINDEXED);
    assertThat(fixture.indexes.rows.get("c").entry().values().get("count"))
        .isEqualTo(new IndexValue.LongValue(2L));
  }

  @Test
  void updateDoesNotRepeatACommittedWriteWhenOnlyTheIndexFails() {
    Fixture fixture = new Fixture(true);
    R2D1Collection<Counter> counters = fixture.collection();
    counters.create(new Counter("c", 0L));
    fixture.indexes.failUpserts = true;
    int[] mutations = {0};

    assertThatThrownBy(
            () ->
                counters.update(
                    "c",
                    c -> {
                      mutations[0]++;
                      return new Counter("c", c.count() + 1);
                    }))
        .isInstanceOf(PersistenceException.PartialFailure.class);

    assertThat(mutations[0]).isEqualTo(1);
    assertThat(counters.get("c").orElseThrow().count()).isEqualTo(1L);
  }

  @Test
  void updateStopsWithoutRetryWhenTheMutatorThrows() {
    Fixture fixture = new Fixture(true);
    R2D1Collection<Counter> counters = fixture.collection();
    counters.create(new Counter("c", 0L));
    int[] calls = {0};

    assertThatThrownBy(
            () ->
                counters.update(
                    "c",
                    c -> {
                      calls[0]++;
                      throw new IllegalStateException("rejected");
                    }))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("rejected");

    assertThat(calls[0]).isEqualTo(1);
  }

  @Test
  void updateOnAMissingDocumentIsNotFound() {
    Fixture fixture = new Fixture(true);

    assertThatThrownBy(() -> fixture.collection().update("none", c -> c))
        .isInstanceOf(PersistenceException.NotFound.class);
  }

  @Test
  void updateReportsConflictAfterTheAttemptLimit() {
    Fixture fixture = new Fixture(true);
    R2D1Collection<Counter> counters = fixture.collection();
    counters.create(new Counter("c", 0L));
    int[] calls = {0};

    assertThatThrownBy(
            () ->
                counters.update(
                    "c",
                    c -> {
                      calls[0]++;
                      fixture.documents.writeBehind("c"); // another writer wins every time
                      return new Counter("c", c.count() + 1);
                    },
                    3))
        .isInstanceOf(PersistenceException.Conflict.class);

    assertThat(calls[0]).isEqualTo(3);
  }

  @Test
  void updateRejectsAMutatorThatChangesTheId() {
    Fixture fixture = new Fixture(true);
    R2D1Collection<Counter> counters = fixture.collection();
    counters.create(new Counter("c", 0L));

    assertThatThrownBy(() -> counters.update("c", c -> new Counter("other", 1L)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void updateRevisionIsAtLeastOneAboveTheRevisionThatWasRead() {
    Fixture fixture = new Fixture(true);
    R2D1Collection<Counter> counters = fixture.collection();
    long future = System.currentTimeMillis() + 1_000_000L;
    fixture.documents.seed("c", new Counter("c", 0L), OptionalLong.of(future));

    counters.update("c", c -> new Counter("c", 1L));

    assertThat(fixture.documents.revisionOf("c")).hasValue(future + 1L);
  }

  @Test
  void objectsWithoutARevisionStillWorkAndGetOne() {
    Fixture fixture = new Fixture(true);
    R2D1Collection<Counter> counters = fixture.collection();
    fixture.documents.seed("legacy", new Counter("legacy", 5L), OptionalLong.empty());

    Versioned<Counter> updated = counters.update("legacy", c -> new Counter("legacy", 6L));

    assertThat(updated.document().count()).isEqualTo(6L);
    assertThat(fixture.documents.revisionOf("legacy")).isPresent();
    assertThat(fixture.indexes.rows.get("legacy").revision()).isPositive();
  }

  @Test
  void aLateUpsertWithAnOlderRevisionLeavesTheNewerRow() {
    Fixture fixture = new Fixture(true);
    DocumentKey key = new DocumentKey("counters", "c");
    IndexEntry newer = new IndexEntry(key, Map.of("count", new IndexValue.LongValue(10L)));
    IndexEntry older = new IndexEntry(key, Map.of("count", new IndexValue.LongValue(5L)));

    assertThat(fixture.indexes.upsert(newer, 200L).toCompletableFuture().join()).isTrue();
    assertThat(fixture.indexes.upsert(older, 100L).toCompletableFuture().join()).isFalse();

    assertThat(fixture.indexes.rows.get("c").entry()).isEqualTo(newer);
  }

  @Test
  void reindexReportsNoopWhenTheIndexAlreadyHoldsANewerRevision() {
    Fixture fixture = new Fixture(true);
    R2D1Collection<Counter> counters = fixture.collection();
    fixture.documents.seed("c", new Counter("c", 1L), OptionalLong.of(10L));
    fixture.indexes.rows.put(
        "c",
        new Row(
            new IndexEntry(
                new DocumentKey("counters", "c"), Map.of("count", new IndexValue.LongValue(9L))),
            500L));

    assertThat(counters.reindex("c")).isEqualTo(ReindexResult.NOOP);
    assertThat(fixture.indexes.rows.get("c").revision()).isEqualTo(500L);
  }

  @Test
  void reindexOfADeletedDocumentRemovesTheRowOnce() {
    Fixture fixture = new Fixture(true);
    R2D1Collection<Counter> counters = fixture.collection();
    counters.create(new Counter("c", 1L));
    fixture.documents.stored.remove("c"); // simulate a delete whose index cleanup was lost

    assertThat(counters.reindex("c")).isEqualTo(ReindexResult.REMOVED);
    assertThat(fixture.indexes.rows).doesNotContainKey("c");
    assertThat(counters.reindex("c")).isEqualTo(ReindexResult.NOOP);
  }

  @Test
  void reindexRepeatsWhenTheDocumentChangesDuringTheRun() {
    Fixture fixture = new Fixture(true);
    R2D1Collection<Counter> counters = fixture.collection();
    counters.create(new Counter("c", 1L));
    int[] runs = {0};
    fixture.documents.afterGetVersioned =
        () -> {
          if (runs[0]++ == 0) {
            fixture.documents.writeBehind("c");
          }
        };

    assertThat(counters.reindex("c")).isEqualTo(ReindexResult.REINDEXED);
    assertThat(runs[0]).isEqualTo(2);
  }

  @Test
  void withoutRevisionsNoRevisionIsWrittenAndConditionalWritesStillWork() {
    Fixture fixture = new Fixture(false);
    R2D1Collection<Counter> counters = fixture.collection();

    counters.create(new Counter("c", 1L));
    counters.update("c", c -> new Counter("c", 2L));
    counters.put(new Counter("c", 3L));

    assertThat(fixture.documents.revisionOf("c")).isEmpty();
    assertThat(fixture.indexes.guardedUpserts).isZero();
    assertThat(counters.get("c").orElseThrow().count()).isEqualTo(3L);
  }

  @Test
  void plainPutKeepsAnIncreasingRevisionWhenRevisionsAreEnabled() {
    Fixture fixture = new Fixture(true);
    R2D1Collection<Counter> counters = fixture.collection();

    counters.put(new Counter("c", 1L));

    assertThat(fixture.documents.revisionOf("c")).isPresent();
    assertThat(fixture.indexes.rows.get("c").revision())
        .isEqualTo(fixture.documents.revisionOf("c").orElseThrow());
  }

  @Test
  void conditionalPutWithRevisionsUsesTheRevisionThatWasRead() {
    Fixture fixture = new Fixture(true);
    R2D1Collection<Counter> counters = fixture.collection();
    long future = System.currentTimeMillis() + 1_000_000L;
    fixture.documents.seed("c", new Counter("c", 0L), OptionalLong.of(future));
    String version = counters.getVersioned("c").orElseThrow().version();

    counters.put(new Counter("c", 1L), version);

    assertThat(fixture.documents.revisionOf("c")).hasValue(future + 1L);
    assertThat(fixture.indexes.rows.get("c").revision()).isEqualTo(future + 1L);
  }

  @Test
  void rebuildKeepsTheRevisionOfEachDocument() {
    Fixture fixture = new Fixture(true);
    R2D1Collection<Counter> counters = fixture.collection();
    fixture.documents.seed("a", new Counter("a", 1L), OptionalLong.of(77L));
    fixture.documents.seed("b", new Counter("b", 2L), OptionalLong.empty());

    counters.rebuildIndex();

    assertThat(fixture.indexes.rows.get("a").revision()).isEqualTo(77L);
    assertThat(fixture.indexes.rows.get("b").revision()).isZero();
  }

  @Test
  void storesWithoutConditionalSupportFailClearly() {
    PlainStore plain = new PlainStore();
    R2D1Collection<Counter> counters =
        new PersistenceCollectionFactory(
                plain, new Fixture(false).indexes, new CounterCodec(), type -> done())
            .create(Counter.class);

    assertThatThrownBy(() -> counters.create(new Counter("c", 1L)))
        .isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(() -> counters.reindex("c"))
        .isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(() -> counters.getVersioned("c"))
        .isInstanceOf(UnsupportedOperationException.class);
  }

  // --- helpers -------------------------------------------------------------------------------

  private static List<Object> runConcurrently(
      int threads, java.util.function.IntFunction<Callable<Object>> task) throws Exception {
    ExecutorService executor = Executors.newFixedThreadPool(threads);
    try {
      CountDownLatch start = new CountDownLatch(1);
      List<Future<Object>> futures = new ArrayList<>();
      for (int index = 0; index < threads; index++) {
        Callable<Object> body = task.apply(index);
        futures.add(
            executor.submit(
                () -> {
                  start.await();
                  try {
                    return body.call();
                  } catch (PersistenceException failure) {
                    return failure;
                  }
                }));
      }
      start.countDown();
      List<Object> outcomes = new ArrayList<>();
      for (Future<Object> future : futures) {
        outcomes.add(future.get(30, TimeUnit.SECONDS));
      }
      return outcomes;
    } finally {
      executor.shutdownNow();
    }
  }

  private static CompletionStage<@Nullable Void> done() {
    return CompletableFuture.completedFuture(null);
  }

  private record Row(IndexEntry entry, long revision) {}

  private static final class Fixture {

    private final FakeConditionalStore documents = new FakeConditionalStore();
    private final FakeIndexStore indexes;
    private final PersistenceCollectionFactory factory;

    private Fixture(boolean revisions) {
      indexes = new FakeIndexStore(revisions);
      factory =
          new PersistenceCollectionFactory(documents, indexes, new CounterCodec(), type -> done());
    }

    private R2D1Collection<Counter> collection() {
      return factory.create(Counter.class);
    }
  }

  private record Stored(StoredDocument document, long counter, OptionalLong revision) {}

  /** Atomic in-memory store. Versions are a counter, so each write has a new version. */
  private static final class FakeConditionalStore implements ConditionalDocumentStore {

    private final Map<String, Stored> stored = new HashMap<>();
    private long counter;
    private @Nullable Runnable afterGetVersioned;

    synchronized void seed(String id, Counter counterValue, OptionalLong revision) {
      stored.put(id, new Stored(new CounterCodec().serialize(counterValue), ++counter, revision));
    }

    synchronized OptionalLong revisionOf(String id) {
      return stored.get(id).revision();
    }

    /** Changes the object as if another writer committed. */
    synchronized void writeBehind(String id) {
      Stored current = stored.get(id);
      stored.put(id, new Stored(current.document(), ++counter, current.revision()));
    }

    @Override
    public CompletionStage<Optional<VersionedDocument>> getVersioned(DocumentKey key) {
      Optional<VersionedDocument> result;
      synchronized (this) {
        Stored current = stored.get(key.id());
        result =
            current == null
                ? Optional.empty()
                : Optional.of(
                    new VersionedDocument(
                        current.document(), Long.toString(current.counter()), current.revision()));
      }
      Runnable hook = afterGetVersioned;
      if (hook != null) {
        hook.run();
      }
      return CompletableFuture.completedFuture(result);
    }

    @Override
    public synchronized CompletionStage<Optional<DocumentVersion>> head(DocumentKey key) {
      Stored current = stored.get(key.id());
      return CompletableFuture.completedFuture(
          current == null
              ? Optional.empty()
              : Optional.of(
                  new DocumentVersion(Long.toString(current.counter()), current.revision())));
    }

    @Override
    public synchronized CompletionStage<String> write(
        DocumentKey key, StoredDocument document, WriteCondition condition, OptionalLong revision) {
      Stored current = stored.get(key.id());
      if (condition instanceof WriteCondition.IfAbsent && current != null) {
        return CompletableFuture.failedFuture(new ConditionFailedException(key));
      }
      if (condition instanceof WriteCondition.IfVersion ifVersion) {
        if (current == null) {
          return CompletableFuture.failedFuture(new DocumentNotFoundException(key));
        }
        if (!Long.toString(current.counter()).equals(ifVersion.version())) {
          return CompletableFuture.failedFuture(new ConditionFailedException(key));
        }
      }
      stored.put(key.id(), new Stored(document, ++counter, revision));
      return CompletableFuture.completedFuture(Long.toString(counter));
    }

    @Override
    public synchronized CompletionStage<DocumentPage> list(
        String collection, @Nullable DocumentCursor cursor, int limit) {
      List<DocumentKey> keys = new ArrayList<>();
      stored.keySet().stream().sorted().forEach(id -> keys.add(new DocumentKey(collection, id)));
      return CompletableFuture.completedFuture(new DocumentPage(keys, Optional.empty()));
    }

    @Override
    public synchronized CompletionStage<@Nullable Void> put(
        DocumentKey key, StoredDocument document) {
      stored.put(key.id(), new Stored(document, ++counter, OptionalLong.empty()));
      return done();
    }

    @Override
    public synchronized CompletionStage<StoredDocument> get(DocumentKey key) {
      Stored current = stored.get(key.id());
      return current == null
          ? CompletableFuture.failedFuture(new DocumentNotFoundException(key))
          : CompletableFuture.completedFuture(current.document());
    }

    @Override
    public synchronized CompletionStage<@Nullable Void> delete(DocumentKey key) {
      stored.remove(key.id());
      return done();
    }
  }

  private static final class FakeIndexStore implements IndexStore {

    private final boolean revisions;
    private final Map<String, Row> rows = Collections.synchronizedMap(new HashMap<>());
    private volatile boolean failUpserts;
    private volatile int upsertCalls;
    private volatile int guardedUpserts;

    private FakeIndexStore(boolean revisions) {
      this.revisions = revisions;
    }

    @Override
    public boolean supportsRevisions() {
      return revisions;
    }

    @Override
    public CompletionStage<@Nullable Void> clear(String collection) {
      rows.clear();
      return done();
    }

    @Override
    public synchronized CompletionStage<@Nullable Void> upsert(IndexEntry entry) {
      upsertCalls++;
      if (failUpserts) {
        return CompletableFuture.failedFuture(new StorageException.Operation("index down"));
      }
      rows.put(entry.documentKey().id(), new Row(entry, 0L));
      return done();
    }

    @Override
    public synchronized CompletionStage<Boolean> upsert(IndexEntry entry, long revision) {
      upsertCalls++;
      guardedUpserts++;
      if (failUpserts) {
        return CompletableFuture.failedFuture(new StorageException.Operation("index down"));
      }
      Row current = rows.get(entry.documentKey().id());
      if (current != null && revision < current.revision()) {
        return CompletableFuture.completedFuture(false);
      }
      rows.put(entry.documentKey().id(), new Row(entry, revision));
      return CompletableFuture.completedFuture(true);
    }

    @Override
    public CompletionStage<IndexPage> query(IndexQuery query) {
      return CompletableFuture.completedFuture(new IndexPage(List.of(), Optional.empty()));
    }

    @Override
    public CompletionStage<@Nullable Void> delete(DocumentKey key) {
      rows.remove(key.id());
      return done();
    }

    @Override
    public synchronized CompletionStage<Boolean> deleteRow(DocumentKey key) {
      return CompletableFuture.completedFuture(rows.remove(key.id()) != null);
    }
  }

  private static final class PlainStore implements dev.nexcraft.r2d1.spi.DocumentStore {

    @Override
    public CompletionStage<DocumentPage> list(
        String collection, @Nullable DocumentCursor cursor, int limit) {
      return CompletableFuture.completedFuture(new DocumentPage(List.of(), Optional.empty()));
    }

    @Override
    public CompletionStage<@Nullable Void> put(DocumentKey key, StoredDocument document) {
      return done();
    }

    @Override
    public CompletionStage<StoredDocument> get(DocumentKey key) {
      return CompletableFuture.failedFuture(new DocumentNotFoundException(key));
    }

    @Override
    public CompletionStage<@Nullable Void> delete(DocumentKey key) {
      return done();
    }
  }

  private static final class CounterCodec implements DocumentCodec {

    @Override
    public StoredDocument serialize(Object document) {
      Counter counter = (Counter) document;
      return new StoredDocument(
          (counter.id() + "\n" + counter.count()).getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public <T> T deserialize(StoredDocument document, Class<T> documentType) {
      String[] values = new String(document.content(), StandardCharsets.UTF_8).split("\n", -1);
      return documentType.cast(new Counter(values[0], Long.parseLong(values[1])));
    }
  }

  @Document("counters")
  private record Counter(@Id String id, @Index Long count) {}
}
