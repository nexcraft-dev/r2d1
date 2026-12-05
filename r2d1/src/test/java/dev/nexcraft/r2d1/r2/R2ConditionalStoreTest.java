package dev.nexcraft.r2d1.r2;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.nexcraft.r2d1.spi.ConditionFailedException;
import dev.nexcraft.r2d1.spi.DocumentKey;
import dev.nexcraft.r2d1.spi.DocumentNotFoundException;
import dev.nexcraft.r2d1.spi.DocumentVersion;
import dev.nexcraft.r2d1.spi.StorageException;
import dev.nexcraft.r2d1.spi.StoredDocument;
import dev.nexcraft.r2d1.spi.VersionedDocument;
import dev.nexcraft.r2d1.spi.WriteCondition;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;

class R2ConditionalStoreTest {

  private static final DocumentKey KEY = new DocumentKey("orders", "o-1");
  private static final StoredDocument DOCUMENT =
      new StoredDocument("{\"id\":\"o-1\"}".getBytes(StandardCharsets.UTF_8));

  private final RecordingS3AsyncClient recording = new RecordingS3AsyncClient();
  private final R2DocumentStore store = new R2DocumentStore(recording.client(), "documents");

  @Test
  void readsEtagWithoutQuotesAndRevisionFromCustomMetadata() throws Exception {
    recording.completeGetWith(
        GetObjectResponse.builder().eTag("\"abc123\"").metadata(Map.of("r2d1-rev", "42")).build(),
        DOCUMENT.content());

    Optional<VersionedDocument> read = store.getVersioned(KEY).toCompletableFuture().get();

    assertThat(read).isPresent();
    assertThat(read.orElseThrow().version()).isEqualTo("abc123");
    assertThat(read.orElseThrow().revision()).hasValue(42L);
    assertThat(read.orElseThrow().document()).isEqualTo(DOCUMENT);
  }

  @Test
  void stripsQuotesAndWeakPrefixFromTheEtag() throws Exception {
    recording.completeGetWith(
        GetObjectResponse.builder().eTag("W/\"weak1\"").build(), DOCUMENT.content());

    assertThat(store.getVersioned(KEY).toCompletableFuture().get().orElseThrow().version())
        .isEqualTo("weak1");
  }

  @Test
  void treatsMissingOrMalformedRevisionAsAbsent() {
    assertThat(R2DocumentStore.parseRevision(Map.of())).isEmpty();
    assertThat(R2DocumentStore.parseRevision(null)).isEmpty();
    assertThat(R2DocumentStore.parseRevision(Map.of("r2d1-rev", "-1"))).isEmpty();
    assertThat(R2DocumentStore.parseRevision(Map.of("r2d1-rev", "1e3"))).isEmpty();
    assertThat(R2DocumentStore.parseRevision(Map.of("r2d1-rev", "99999999999999999999"))).isEmpty();
    assertThat(R2DocumentStore.parseRevision(Map.of("r2d1-rev", "0"))).hasValue(0L);
  }

  @Test
  void getVersionedReturnsEmptyForAMissingObject() throws Exception {
    recording.failGetWith(NoSuchKeyException.builder().build());

    assertThat(store.getVersioned(KEY).toCompletableFuture().get()).isEmpty();
  }

  @Test
  void headReadsVersionAndReturnsEmptyForAMissingObject() throws Exception {
    recording.completeHeadWith(
        HeadObjectResponse.builder().eTag("\"e1\"").metadata(Map.of("r2d1-rev", "7")).build());
    assertThat(store.head(KEY).toCompletableFuture().get())
        .contains(new DocumentVersion("e1", OptionalLong.of(7L)));

    recording.failHeadWith(S3Exception.builder().statusCode(404).build());
    assertThat(store.head(KEY).toCompletableFuture().get()).isEmpty();
  }

  @Test
  void ifVersionSendsOneIfMatchRequestWithQuotedEtagAndRevisionMetadata() throws Exception {
    recording.completePutWith(PutObjectResponse.builder().eTag("\"new-etag\"").build());

    String version =
        store
            .write(KEY, DOCUMENT, WriteCondition.ifVersion("old-etag"), OptionalLong.of(1234L))
            .toCompletableFuture()
            .get();

    assertThat(version).isEqualTo("new-etag");
    assertThat(recording.putCalls()).isEqualTo(1);
    assertThat(recording.putRequest().ifMatch()).isEqualTo("\"old-etag\"");
    assertThat(recording.putRequest().ifNoneMatch()).isNull();
    assertThat(recording.putRequest().metadata()).containsEntry("r2d1-rev", "1234");
    assertThat(recording.headCalls()).isZero();
  }

  @Test
  void ifAbsentSendsIfNoneMatchStarInTheSameRequest() throws Exception {
    recording.completePutWith(PutObjectResponse.builder().eTag("\"e\"").build());

    store
        .write(KEY, DOCUMENT, WriteCondition.ifAbsent(), OptionalLong.empty())
        .toCompletableFuture()
        .get();

    assertThat(recording.putRequest().ifNoneMatch()).isEqualTo("*");
    assertThat(recording.putRequest().ifMatch()).isNull();
    assertThat(recording.putRequest().metadata()).isEmpty();
    assertThat(recording.putCalls()).isEqualTo(1);
    assertThat(recording.headCalls()).isZero();
  }

  @Test
  void unconditionalWriteSendsNoConditionHeaders() throws Exception {
    recording.completePutWith(PutObjectResponse.builder().eTag("\"e\"").build());

    store
        .write(KEY, DOCUMENT, WriteCondition.none(), OptionalLong.of(5L))
        .toCompletableFuture()
        .get();

    assertThat(recording.putRequest().ifMatch()).isNull();
    assertThat(recording.putRequest().ifNoneMatch()).isNull();
    assertThat(recording.putRequest().metadata()).containsEntry("r2d1-rev", "5");
  }

  @Test
  void ifAbsentReportsAnExistingObjectAsConditionFailure() {
    recording.failPutWith(S3Exception.builder().statusCode(412).build());

    assertThat(failure(store.write(KEY, DOCUMENT, WriteCondition.ifAbsent(), OptionalLong.empty())))
        .isInstanceOf(ConditionFailedException.class);
    assertThat(recording.headCalls()).isZero();
  }

  @Test
  void ifVersionWith412UsesHeadToReportAChangedObject() {
    recording.failPutWith(S3Exception.builder().statusCode(412).build());
    recording.completeHeadWith(HeadObjectResponse.builder().eTag("\"other\"").build());

    assertThat(
            failure(
                store.write(KEY, DOCUMENT, WriteCondition.ifVersion("v"), OptionalLong.empty())))
        .isInstanceOf(ConditionFailedException.class);
    assertThat(recording.headCalls()).isEqualTo(1);
  }

  @Test
  void ifVersionWith412UsesHeadToReportAMissingObject() {
    recording.failPutWith(S3Exception.builder().statusCode(412).build());
    recording.failHeadWith(S3Exception.builder().statusCode(404).build());

    assertThat(
            failure(
                store.write(KEY, DOCUMENT, WriteCondition.ifVersion("v"), OptionalLong.empty())))
        .isInstanceOf(DocumentNotFoundException.class);
  }

  @Test
  void ifVersionWith404ReportsAMissingObject() {
    recording.failPutWith(NoSuchKeyException.builder().build());

    assertThat(
            failure(
                store.write(KEY, DOCUMENT, WriteCondition.ifVersion("v"), OptionalLong.empty())))
        .isInstanceOf(DocumentNotFoundException.class);
  }

  @Test
  void otherFailuresAreStorageExceptionsNotConditionResults() {
    recording.failPutWith(S3Exception.builder().statusCode(500).build());

    assertThat(
            failure(
                store.write(KEY, DOCUMENT, WriteCondition.ifVersion("v"), OptionalLong.empty())))
        .isExactlyInstanceOf(StorageException.class);
  }

  private static Throwable failure(java.util.concurrent.CompletionStage<?> stage) {
    assertThatThrownBy(() -> stage.toCompletableFuture().get())
        .isInstanceOf(ExecutionException.class);
    try {
      stage.toCompletableFuture().get();
    } catch (ExecutionException failure) {
      Throwable cause = failure.getCause();
      return cause instanceof CompletionException && cause.getCause() != null
          ? cause.getCause()
          : cause;
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
    throw new AssertionError("stage did not fail");
  }
}
