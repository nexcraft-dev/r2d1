package dev.nexcraft.r2d1.d1;

import dev.nexcraft.r2d1.d1.internal.metadata.D1CollectionMetadata;
import dev.nexcraft.r2d1.d1.internal.metadata.D1Metadata;
import dev.nexcraft.r2d1.d1.internal.schema.D1SchemaManager;
import dev.nexcraft.r2d1.d1.internal.sql.D1Result;
import dev.nexcraft.r2d1.d1.internal.sql.D1SqlCompiler;
import dev.nexcraft.r2d1.d1.internal.sql.D1Statement;
import dev.nexcraft.r2d1.d1.internal.transport.D1Transport;
import dev.nexcraft.r2d1.spi.DocumentKey;
import dev.nexcraft.r2d1.spi.IndexEntry;
import dev.nexcraft.r2d1.spi.IndexPage;
import dev.nexcraft.r2d1.spi.IndexQuery;
import dev.nexcraft.r2d1.spi.IndexStore;
import dev.nexcraft.r2d1.spi.StorageException;
import java.net.http.HttpClient;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jspecify.annotations.Nullable;

/**
 * Asynchronous {@link IndexStore} backed by Cloudflare D1 as a rebuildable materialized index.
 *
 * <p>The public constructor owns one Java HTTP client, reuses it for every request, and closes it
 * in {@link #close()}. This adapter creates no executor, scheduler, or virtual thread and composes
 * all I/O through {@link CompletionStage}.
 *
 * <p>{@link #initialize(Class)} must complete before a collection is used. Concurrent first
 * initialization calls for the same collection share one schema stage, and a failed initialization
 * is not retried automatically.
 *
 * <p>Clearing a collection removes only derived rows. Managed tables, columns, and SQLite indexes
 * remain intact for replacement from authoritative documents.
 */
public final class D1IndexStore implements IndexStore, AutoCloseable {

  private final D1Transport transport;
  private final D1SchemaManager schemaManager;
  private final boolean revisions;
  private final D1SqlCompiler sqlCompiler = new D1SqlCompiler();
  private final ConcurrentMap<String, Registration> registrations = new ConcurrentHashMap<>();
  private final boolean ownsTransport;
  private final AtomicBoolean closed = new AtomicBoolean();

  /**
   * Creates a D1 index store that owns its REST transport and reusable HTTP client.
   *
   * @param config Cloudflare D1 REST API connection settings
   * @throws NullPointerException if {@code config} is {@code null}
   */
  public D1IndexStore(D1Config config) {
    this(D1Transport.rest(Objects.requireNonNull(config, "config")), true);
  }

  /**
   * Creates a D1 index store over a caller-owned Java HTTP client.
   *
   * <p>The store owns its D1 transport wrapper but never closes the supplied client.
   *
   * @param config Cloudflare D1 REST API connection settings
   * @param client caller-owned Java HTTP client
   * @throws NullPointerException if either argument is {@code null}
   */
  public D1IndexStore(D1Config config, HttpClient client) {
    this(
        D1Transport.rest(
            Objects.requireNonNull(config, "config"), Objects.requireNonNull(client, "client")),
        true);
  }

  D1IndexStore(D1Transport transport) {
    this(transport, false, false);
  }

  static D1IndexStore withRevisions(D1Transport transport, boolean revisions) {
    return new D1IndexStore(transport, false, revisions);
  }

  private D1IndexStore(D1Transport transport, boolean ownsTransport) {
    this(transport, ownsTransport, false);
  }

  private D1IndexStore(D1Transport transport, boolean ownsTransport, boolean revisions) {
    this.transport = Objects.requireNonNull(transport, "transport");
    this.revisions = revisions;
    this.schemaManager = new D1SchemaManager(transport, revisions);
    this.ownsTransport = ownsTransport;
  }

  /**
   * Creates a store that keeps a {@code _rev} revision per index row.
   *
   * <p>The store adds the column {@code _rev INTEGER NOT NULL DEFAULT 0} when a collection opens.
   * Existing rows get revision 0. With revisions, an upsert keeps a row that has a newer revision.
   * The name {@code _rev} is reserved for indexed fields.
   *
   * @param config D1 account, database, and token
   * @param client HTTP client for the D1 REST API
   * @param revisions {@code true} to enable revisions
   */
  public D1IndexStore(D1Config config, HttpClient client, boolean revisions) {
    this(
        D1Transport.rest(
            Objects.requireNonNull(config, "config"), Objects.requireNonNull(client, "client")),
        true,
        revisions);
  }

  /**
   * Creates a store with its own HTTP client that optionally keeps revisions.
   *
   * @see #D1IndexStore(D1Config, HttpClient, boolean)
   */
  public D1IndexStore(D1Config config, boolean revisions) {
    this(D1Transport.rest(Objects.requireNonNull(config, "config")), true, revisions);
  }

  /**
   * Validates document annotations and asynchronously prepares the collection's D1 schema.
   *
   * <p>Only safe additive changes are applied to an existing schema. Adding a required indexed
   * field to a populated table fails with an error that requires a rebuild.
   *
   * @param documentType document class annotated with {@code @Document}
   * @return non-null stage that completes when the schema is ready
   * @throws NullPointerException if {@code documentType} is {@code null}
   * @throws IllegalArgumentException if annotation metadata violates D1 v1 constraints
   */
  public CompletionStage<@Nullable Void> initialize(Class<?> documentType) {
    D1CollectionMetadata metadata = D1Metadata.inspect(documentType);
    Registration candidate = new Registration(metadata, new CompletableFuture<>());
    Registration registration = registrations.putIfAbsent(metadata.collection(), candidate);
    if (registration != null) {
      if (!registration.metadata().hasSameSchema(metadata)) {
        throw new IllegalArgumentException(
            "collection is already initialized with different metadata: " + metadata.collection());
      }
      return registration.initialization();
    }

    try {
      CompletionStage<@Nullable Void> initialization =
          Objects.requireNonNull(
              schemaManager.initialize(metadata), "schema manager returned a null stage");
      initialization.whenComplete(
          (ignored, failure) -> {
            if (failure == null) {
              candidate.initialization().complete(null);
            } else {
              candidate.initialization().completeExceptionally(failure);
            }
          });
    } catch (RuntimeException failure) {
      candidate
          .initialization()
          .completeExceptionally(
              failure instanceof StorageException
                  ? failure
                  : new StorageException.Operation("D1 schema initialization failed", failure));
    }
    return candidate.initialization();
  }

  @Override
  public CompletionStage<@Nullable Void> clear(String collection) {
    String validatedCollection = requireCollection(collection);
    Registration registration = registrations.get(validatedCollection);
    if (registration == null) {
      return notInitialized(validatedCollection);
    }
    D1Statement statement = sqlCompiler.clear(registration.metadata());
    return registration
        .initialization()
        .thenCompose(ignored -> execute(statement))
        .thenAccept(ignored -> {});
  }

  @Override
  public CompletionStage<@Nullable Void> upsert(IndexEntry entry) {
    Objects.requireNonNull(entry, "entry");
    Registration registration = registrations.get(entry.documentKey().collection());
    if (registration == null) {
      return notInitialized(entry.documentKey().collection());
    }
    D1Statement statement = sqlCompiler.upsert(registration.metadata(), entry);
    return registration
        .initialization()
        .thenCompose(ignored -> execute(statement))
        .thenAccept(ignored -> {});
  }

  @Override
  public boolean supportsRevisions() {
    return revisions;
  }

  @Override
  public CompletionStage<Boolean> upsert(IndexEntry entry, long revision) {
    if (!revisions) {
      return upsert(entry).thenApply(ignored -> true);
    }
    Objects.requireNonNull(entry, "entry");
    Registration registration = registrations.get(entry.documentKey().collection());
    if (registration == null) {
      return notInitialized(entry.documentKey().collection());
    }
    D1Statement statement = sqlCompiler.upsertGuarded(registration.metadata(), entry, revision);
    return registration
        .initialization()
        .thenCompose(ignored -> execute(statement))
        .thenApply(result -> !result.rows().isEmpty());
  }

  @Override
  public CompletionStage<Boolean> deleteRow(DocumentKey key) {
    Objects.requireNonNull(key, "key");
    Registration registration = registrations.get(key.collection());
    if (registration == null) {
      return notInitialized(key.collection());
    }
    D1Statement statement = sqlCompiler.delete(registration.metadata(), key);
    return registration
        .initialization()
        .thenCompose(ignored -> execute(statement))
        .thenApply(result -> result.changes() > 0);
  }

  @Override
  public CompletionStage<IndexPage> query(IndexQuery query) {
    Objects.requireNonNull(query, "query");
    Registration registration = registrations.get(query.collection());
    if (registration == null) {
      return notInitialized(query.collection());
    }
    D1SqlCompiler.CompiledQuery compiled = sqlCompiler.query(registration.metadata(), query);
    return registration
        .initialization()
        .thenCompose(ignored -> execute(compiled.statement()))
        .thenApply(result -> sqlCompiler.page(registration.metadata(), compiled, result));
  }

  @Override
  public CompletionStage<@Nullable Void> delete(DocumentKey key) {
    Objects.requireNonNull(key, "key");
    Registration registration = registrations.get(key.collection());
    if (registration == null) {
      return notInitialized(key.collection());
    }
    D1Statement statement = sqlCompiler.delete(registration.metadata(), key);
    return registration
        .initialization()
        .thenCompose(ignored -> execute(statement))
        .thenAccept(ignored -> {});
  }

  @Override
  public void close() {
    if (ownsTransport && closed.compareAndSet(false, true)) {
      transport.close();
    }
  }

  private CompletionStage<D1Result> execute(D1Statement statement) {
    try {
      return Objects.requireNonNull(
          transport.execute(statement), "D1 transport returned a null stage");
    } catch (RuntimeException failure) {
      return CompletableFuture.failedFuture(
          failure instanceof StorageException
              ? failure
              : new StorageException.Operation("D1 operation failed", failure));
    }
  }

  private static <T extends @Nullable Object> CompletionStage<T> notInitialized(String collection) {
    return CompletableFuture.failedFuture(
        new StorageException.Operation("D1 collection is not initialized: " + collection));
  }

  private static String requireCollection(String collection) {
    Objects.requireNonNull(collection, "collection");
    if (collection.isBlank()) {
      throw new IllegalArgumentException("collection must not be blank");
    }
    return collection;
  }

  private record Registration(
      D1CollectionMetadata metadata, CompletableFuture<@Nullable Void> initialization) {}
}
