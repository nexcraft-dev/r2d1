package dev.nexcraft.r2d1.r2;

import dev.nexcraft.r2d1.spi.ConditionFailedException;
import dev.nexcraft.r2d1.spi.ConditionalDocumentStore;
import dev.nexcraft.r2d1.spi.DocumentCursor;
import dev.nexcraft.r2d1.spi.DocumentKey;
import dev.nexcraft.r2d1.spi.DocumentNotFoundException;
import dev.nexcraft.r2d1.spi.DocumentPage;
import dev.nexcraft.r2d1.spi.DocumentStore;
import dev.nexcraft.r2d1.spi.DocumentVersion;
import dev.nexcraft.r2d1.spi.StorageException;
import dev.nexcraft.r2d1.spi.StoredDocument;
import dev.nexcraft.r2d1.spi.VersionedDocument;
import dev.nexcraft.r2d1.spi.WriteCondition;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import software.amazon.awssdk.core.async.AsyncRequestBody;
import software.amazon.awssdk.core.async.AsyncResponseTransformer;
import software.amazon.awssdk.services.s3.S3AsyncClient;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;

/**
 * Asynchronous {@link DocumentStore} implementation using Cloudflare R2 as authoritative document
 * storage.
 *
 * <p>Each instance reuses a standard AWS SDK v2 {@link S3AsyncClient} with the asynchronous Netty
 * transport. This adapter owns a client created by its public constructor and closes that client in
 * {@link #close()}. It does not create or own an executor, scheduler, or virtual thread, and it
 * does not guarantee which thread invokes callbacks.
 *
 * <p>All I/O results complete through non-blocking {@link CompletionStage} instances. A strict
 * lookup for a missing document fails with {@link DocumentNotFoundException}; other AWS SDK
 * failures are translated to {@link StorageException}. The adapter defines no additional
 * cancellation or timeout guarantees.
 *
 * <p>Collection listings use bounded S3-compatible pagination and the same encoded key mapping as
 * individual operations. Listing cursors remain opaque outside this adapter.
 *
 * <p>Credentials are used only to create the client and are never included in adapter-generated
 * strings, logs, or error messages.
 */
public final class R2DocumentStore implements ConditionalDocumentStore, AutoCloseable {

  /** R2 custom metadata key that holds the document revision. */
  public static final String REVISION_METADATA_KEY = "r2d1-rev";

  private static final int PRECONDITION_FAILED = 412;

  private final S3AsyncClient client;
  private final String bucketName;
  private final boolean ownsClient;
  private final AtomicBoolean clientClosed = new AtomicBoolean();

  /**
   * Creates an R2 document store that creates and owns its configured asynchronous S3 client.
   *
   * @param config R2 endpoint, credentials, bucket, and region configuration
   * @throws NullPointerException if {@code config} is {@code null}
   */
  public R2DocumentStore(R2Config config) {
    this(
        R2ClientFactory.create(Objects.requireNonNull(config, "config")),
        config.bucketName(),
        true);
  }

  /**
   * Creates an R2 document store that borrows an existing asynchronous S3 client.
   *
   * <p>Closing this store does not close the supplied client.
   *
   * @param client caller-owned S3-compatible asynchronous client
   * @param bucketName R2 bucket that stores documents
   * @throws NullPointerException if either argument is {@code null}
   * @throws IllegalArgumentException if {@code bucketName} is blank
   */
  public R2DocumentStore(S3AsyncClient client, String bucketName) {
    this(client, bucketName, false);
  }

  R2DocumentStore(S3AsyncClient client, String bucketName, boolean ownsClient) {
    this.client = Objects.requireNonNull(client, "client");
    this.bucketName = requireBucketName(bucketName);
    this.ownsClient = ownsClient;
  }

  @Override
  public CompletionStage<DocumentPage> list(
      String collection, @Nullable DocumentCursor cursor, int limit) {
    String validatedCollection = requireText(collection, "collection");
    if (limit <= 0) {
      throw new IllegalArgumentException("limit must be greater than zero");
    }
    return executeValue(
        () -> {
          ListObjectsV2Request.Builder request =
              ListObjectsV2Request.builder()
                  .bucket(bucketName)
                  .prefix(R2ObjectKey.collectionPrefix(validatedCollection))
                  .maxKeys(limit);
          if (cursor != null) {
            request.continuationToken(cursor.value());
          }
          return client
              .listObjectsV2(request.build())
              .thenApply(response -> documentPage(validatedCollection, response));
        },
        failure -> collectionFailure(validatedCollection, Operation.LIST, failure));
  }

  @Override
  public CompletionStage<@Nullable Void> put(DocumentKey key, StoredDocument document) {
    Objects.requireNonNull(key, "key");
    Objects.requireNonNull(document, "document");
    return executeVoid(
        key,
        Operation.PUT,
        () -> {
          PutObjectRequest request =
              PutObjectRequest.builder().bucket(bucketName).key(R2ObjectKey.from(key)).build();
          return client.putObject(request, AsyncRequestBody.fromBytes(document.content()));
        });
  }

  @Override
  public CompletionStage<StoredDocument> get(DocumentKey key) {
    Objects.requireNonNull(key, "key");
    return executeValue(
        key,
        Operation.GET,
        () -> {
          GetObjectRequest request =
              GetObjectRequest.builder().bucket(bucketName).key(R2ObjectKey.from(key)).build();
          return client
              .getObject(request, AsyncResponseTransformer.toBytes())
              .thenApply(response -> new StoredDocument(response.asByteArrayUnsafe()));
        });
  }

  @Override
  public CompletionStage<@Nullable Void> delete(DocumentKey key) {
    Objects.requireNonNull(key, "key");
    return executeVoid(
        key,
        Operation.DELETE,
        () -> {
          DeleteObjectRequest request =
              DeleteObjectRequest.builder().bucket(bucketName).key(R2ObjectKey.from(key)).build();
          return client.deleteObject(request);
        });
  }

  @Override
  public CompletionStage<Optional<VersionedDocument>> getVersioned(DocumentKey key) {
    Objects.requireNonNull(key, "key");
    CompletableFuture<Optional<VersionedDocument>> result = new CompletableFuture<>();
    executeValue(
            key,
            Operation.GET,
            () -> {
              GetObjectRequest request =
                  GetObjectRequest.builder().bucket(bucketName).key(R2ObjectKey.from(key)).build();
              return client
                  .getObject(request, AsyncResponseTransformer.toBytes())
                  .thenApply(
                      response ->
                          Optional.of(
                              new VersionedDocument(
                                  new StoredDocument(response.asByteArrayUnsafe()),
                                  unquote(response.response().eTag()),
                                  parseRevision(response.response().metadata()))));
            })
        .whenComplete(
            (value, failure) -> {
              if (failure == null) {
                result.complete(value);
              } else if (unwrap(failure) instanceof DocumentNotFoundException) {
                result.complete(Optional.empty());
              } else {
                result.completeExceptionally(unwrap(failure));
              }
            });
    return result;
  }

  @Override
  public CompletionStage<Optional<DocumentVersion>> head(DocumentKey key) {
    Objects.requireNonNull(key, "key");
    CompletableFuture<Optional<DocumentVersion>> result = new CompletableFuture<>();
    executeValue(
            key,
            Operation.HEAD,
            () -> {
              HeadObjectRequest request =
                  HeadObjectRequest.builder().bucket(bucketName).key(R2ObjectKey.from(key)).build();
              return client
                  .headObject(request)
                  .thenApply(
                      response ->
                          Optional.of(
                              new DocumentVersion(
                                  unquote(response.eTag()), parseRevision(response.metadata()))));
            })
        .whenComplete(
            (value, failure) -> {
              if (failure == null) {
                result.complete(value);
              } else if (unwrap(failure) instanceof DocumentNotFoundException) {
                result.complete(Optional.empty());
              } else {
                result.completeExceptionally(unwrap(failure));
              }
            });
    return result;
  }

  @Override
  public CompletionStage<String> write(
      DocumentKey key, StoredDocument document, WriteCondition condition, OptionalLong revision) {
    Objects.requireNonNull(key, "key");
    Objects.requireNonNull(document, "document");
    Objects.requireNonNull(condition, "condition");
    Objects.requireNonNull(revision, "revision");
    CompletableFuture<String> result = new CompletableFuture<>();
    CompletionStage<PutObjectResponse> put;
    try {
      PutObjectRequest.Builder request =
          PutObjectRequest.builder().bucket(bucketName).key(R2ObjectKey.from(key));
      if (revision.isPresent()) {
        request.metadata(
            Map.of(REVISION_METADATA_KEY, Long.toUnsignedString(revision.getAsLong())));
      }
      switch (condition) {
        case WriteCondition.None none -> {}
        case WriteCondition.IfVersion ifVersion -> request.ifMatch(quote(ifVersion.version()));
        case WriteCondition.IfAbsent ifAbsent -> request.ifNoneMatch("*");
      }
      put =
          Objects.requireNonNull(
              client.putObject(request.build(), AsyncRequestBody.fromBytes(document.content())),
              "AWS SDK returned a null stage");
    } catch (RuntimeException failure) {
      return CompletableFuture.failedFuture(storageFailure(key, Operation.PUT, unwrap(failure)));
    }
    put.whenComplete(
        (response, failure) -> {
          if (failure == null) {
            String etag = response == null ? null : response.eTag();
            if (etag == null || etag.isBlank()) {
              result.completeExceptionally(
                  new StorageException.Operation("R2 put returned no etag for document"));
            } else {
              result.complete(unquote(etag));
            }
            return;
          }
          Throwable cause = unwrap(failure);
          if (condition instanceof WriteCondition.IfAbsent && isPreconditionFailed(cause)) {
            result.completeExceptionally(new ConditionFailedException(key, cause));
          } else if (condition instanceof WriteCondition.IfVersion && isNotFound(cause)) {
            result.completeExceptionally(notFound(key, cause));
          } else if (condition instanceof WriteCondition.IfVersion && isPreconditionFailed(cause)) {
            distinguishLostWrite(key, cause, result);
          } else {
            result.completeExceptionally(storageFailure(key, Operation.PUT, cause));
          }
        });
    return result;
  }

  /** After a 412, a HEAD request tells "changed" from "gone". */
  private void distinguishLostWrite(
      DocumentKey key, Throwable cause, CompletableFuture<String> result) {
    head(key)
        .whenComplete(
            (version, headFailure) -> {
              if (headFailure != null) {
                result.completeExceptionally(unwrap(headFailure));
              } else if (version.isEmpty()) {
                result.completeExceptionally(notFound(key, cause));
              } else {
                result.completeExceptionally(new ConditionFailedException(key, cause));
              }
            });
  }

  private static DocumentNotFoundException notFound(DocumentKey key, Throwable cause) {
    DocumentNotFoundException failure = new DocumentNotFoundException(key);
    failure.initCause(cause);
    return failure;
  }

  private static boolean isPreconditionFailed(Throwable cause) {
    return cause instanceof S3Exception serviceFailure
        && serviceFailure.statusCode() == PRECONDITION_FAILED;
  }

  private static String quote(String version) {
    return "\"" + version + "\"";
  }

  private static String unquote(@Nullable String etag) {
    if (etag == null) {
      throw new StorageException.Operation("R2 response has no etag");
    }
    String value = etag.strip();
    if (value.startsWith("W/")) {
      value = value.substring(2);
    }
    if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
      value = value.substring(1, value.length() - 1);
    }
    return value;
  }

  /** Reads {@code r2d1-rev}. A missing or unparsable value is no revision. */
  static OptionalLong parseRevision(@Nullable Map<String, String> metadata) {
    if (metadata == null) {
      return OptionalLong.empty();
    }
    String value = metadata.get(REVISION_METADATA_KEY);
    if (value == null || value.isEmpty() || value.length() > 19) {
      return OptionalLong.empty();
    }
    for (int index = 0; index < value.length(); index++) {
      char digit = value.charAt(index);
      if (digit < '0' || digit > '9') {
        return OptionalLong.empty();
      }
    }
    try {
      return OptionalLong.of(Long.parseLong(value));
    } catch (NumberFormatException overflow) {
      return OptionalLong.empty();
    }
  }

  @Override
  public void close() {
    if (ownsClient && clientClosed.compareAndSet(false, true)) {
      client.close();
    }
  }

  private <T> CompletionStage<T> executeValue(
      DocumentKey key, Operation operation, Supplier<CompletionStage<T>> invocation) {
    return executeValue(invocation, failure -> storageFailure(key, operation, failure));
  }

  private <T> CompletionStage<T> executeValue(
      Supplier<CompletionStage<T>> invocation,
      Function<Throwable, RuntimeException> failureMapper) {
    try {
      CompletionStage<T> stage =
          Objects.requireNonNull(invocation.get(), "AWS SDK returned a null stage");
      CompletableFuture<T> result = new CompletableFuture<>();
      stage.whenComplete(
          (value, failure) -> {
            if (failure == null) {
              result.complete(value);
            } else {
              result.completeExceptionally(failureMapper.apply(unwrap(failure)));
            }
          });
      return result;
    } catch (RuntimeException failure) {
      return CompletableFuture.failedFuture(failureMapper.apply(unwrap(failure)));
    }
  }

  private CompletionStage<@Nullable Void> executeVoid(
      DocumentKey key, Operation operation, Supplier<? extends CompletionStage<?>> invocation) {
    try {
      CompletionStage<?> stage =
          Objects.requireNonNull(invocation.get(), "AWS SDK returned a null stage");
      CompletableFuture<@Nullable Void> result = new CompletableFuture<>();
      stage.whenComplete(
          (ignored, failure) -> {
            if (failure == null) {
              result.complete(null);
              return;
            }
            Throwable cause = unwrap(failure);
            if (operation == Operation.DELETE && isNotFound(cause)) {
              result.complete(null);
            } else {
              result.completeExceptionally(storageFailure(key, operation, cause));
            }
          });
      return result;
    } catch (RuntimeException failure) {
      Throwable cause = unwrap(failure);
      if (operation == Operation.DELETE && isNotFound(cause)) {
        return CompletableFuture.<@Nullable Void>completedFuture(null);
      }
      return CompletableFuture.failedFuture(storageFailure(key, operation, cause));
    }
  }

  private static StorageException storageFailure(
      DocumentKey key, Operation operation, Throwable cause) {
    if ((operation == Operation.GET || operation == Operation.HEAD) && isNotFound(cause)) {
      DocumentNotFoundException failure = new DocumentNotFoundException(key);
      failure.initCause(cause);
      return failure;
    }
    return new StorageException(
        "R2 " + operation.label + " failed for document: " + key.collection() + "/" + key.id(),
        cause);
  }

  private static StorageException collectionFailure(
      String collection, Operation operation, Throwable cause) {
    return new StorageException(
        "R2 " + operation.label + " failed for collection: " + collection, cause);
  }

  private static DocumentPage documentPage(String collection, ListObjectsV2Response response) {
    Objects.requireNonNull(response, "AWS SDK returned a null list response");
    List<DocumentKey> keys =
        response.contents().stream()
            .map(object -> R2ObjectKey.toDocumentKey(collection, object.key()))
            .toList();
    Optional<DocumentCursor> nextCursor =
        Optional.ofNullable(response.nextContinuationToken()).map(DocumentCursor::new);
    if (Boolean.TRUE.equals(response.isTruncated()) && nextCursor.isEmpty()) {
      throw new StorageException.Operation(
          "R2 list response is truncated without a continuation cursor");
    }
    return new DocumentPage(keys, nextCursor);
  }

  private static boolean isNotFound(Throwable cause) {
    return cause instanceof NoSuchKeyException
        || (cause instanceof S3Exception serviceFailure && serviceFailure.statusCode() == 404);
  }

  private static Throwable unwrap(Throwable failure) {
    Throwable current = Objects.requireNonNull(failure, "failure");
    while ((current instanceof CompletionException || current instanceof ExecutionException)
        && current.getCause() != null
        && current.getCause() != current) {
      current = current.getCause();
    }
    return current;
  }

  private static String requireBucketName(String bucketName) {
    return requireText(bucketName, "bucketName");
  }

  private static String requireText(String value, String name) {
    Objects.requireNonNull(value, name);
    if (value.isBlank()) {
      throw new IllegalArgumentException(name + " must not be blank");
    }
    return value;
  }

  private enum Operation {
    PUT("put"),
    GET("get"),
    HEAD("head"),
    DELETE("delete"),
    LIST("list");

    private final String label;

    Operation(String label) {
      this.label = label;
    }
  }
}
