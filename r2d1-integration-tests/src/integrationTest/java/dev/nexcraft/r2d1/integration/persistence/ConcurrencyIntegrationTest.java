package dev.nexcraft.r2d1.integration.persistence;

import static dev.nexcraft.r2d1.integration.support.IntegrationDocuments.CONCURRENCY_COLLECTION;
import static dev.nexcraft.r2d1.integration.support.IntegrationSupport.await;
import static dev.nexcraft.r2d1.integration.support.IntegrationSupport.clearD1Collection;
import static dev.nexcraft.r2d1.integration.support.IntegrationSupport.clearR2Collection;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.nexcraft.r2d1.PersistenceCollectionFactory;
import dev.nexcraft.r2d1.PersistenceException;
import dev.nexcraft.r2d1.R2D1Collection;
import dev.nexcraft.r2d1.ReindexResult;
import dev.nexcraft.r2d1.Versioned;
import dev.nexcraft.r2d1.d1.D1IndexStore;
import dev.nexcraft.r2d1.integration.cloudflare.CloudflareIntegrationConfig;
import dev.nexcraft.r2d1.integration.support.IntegrationDocumentCodec;
import dev.nexcraft.r2d1.integration.support.IntegrationDocuments.ConcurrencyDocument;
import dev.nexcraft.r2d1.spi.DocumentKey;
import dev.nexcraft.r2d1.spi.StoredDocument;
import dev.nexcraft.r2d1.spi.WriteCondition;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Opt-in checks of the conditional-write contract against real R2 and D1. They verify the points
 * that no emulator can prove: atomic {@code If-None-Match: *}, {@code If-Match} on PutObject, and
 * the 412 versus 404 distinction.
 */
@Timeout(value = 5, unit = TimeUnit.MINUTES)
class ConcurrencyIntegrationTest {

  private static final IntegrationDocumentCodec CODEC = new IntegrationDocumentCodec();

  @Test
  void r2WritesConditionallyAndKeepsTheRevisionInCustomMetadata() throws Exception {
    CloudflareIntegrationConfig config = CloudflareIntegrationConfig.load();
    try (var documents = config.openR2()) {
      clearR2Collection(documents, CONCURRENCY_COLLECTION);
      try {
        DocumentKey key = new DocumentKey(CONCURRENCY_COLLECTION, "conditional");
        StoredDocument first = content("first");

        String created =
            await(documents.write(key, first, WriteCondition.ifAbsent(), OptionalLong.of(11L)));
        var read = await(documents.getVersioned(key)).orElseThrow();
        assertThat(read.version()).isEqualTo(created);
        assertThat(read.revision()).hasValue(11L);

        assertThatThrownBy(
                () ->
                    await(
                        documents.write(
                            key, content("dup"), WriteCondition.ifAbsent(), OptionalLong.empty())))
            .hasRootCauseInstanceOf(dev.nexcraft.r2d1.spi.ConditionFailedException.class);

        String next =
            await(
                documents.write(
                    key,
                    content("second"),
                    WriteCondition.ifVersion(created),
                    OptionalLong.of(12L)));
        assertThat(next).isNotEqualTo(created);

        assertThatThrownBy(
                () ->
                    await(
                        documents.write(
                            key,
                            content("stale"),
                            WriteCondition.ifVersion(created),
                            OptionalLong.empty())))
            .hasRootCauseInstanceOf(dev.nexcraft.r2d1.spi.ConditionFailedException.class);

        DocumentKey missing = new DocumentKey(CONCURRENCY_COLLECTION, "missing");
        assertThatThrownBy(
                () ->
                    await(
                        documents.write(
                            missing,
                            content("x"),
                            WriteCondition.ifVersion("deadbeef"),
                            OptionalLong.empty())))
            .hasRootCauseInstanceOf(dev.nexcraft.r2d1.spi.DocumentNotFoundException.class);
      } finally {
        clearR2Collection(documents, CONCURRENCY_COLLECTION);
      }
    }
  }

  @Test
  void concurrentCreatesHaveOneWinnerAndUpdatesDoNotLoseWrites() throws Exception {
    CloudflareIntegrationConfig config = CloudflareIntegrationConfig.load();
    try (var documents = config.openR2();
        var indexes = new D1IndexStore(config.d1(), HttpClient.newHttpClient(), true)) {
      clearR2Collection(documents, CONCURRENCY_COLLECTION);
      clearD1Collection(indexes, ConcurrencyDocument.class, CONCURRENCY_COLLECTION);
      try {
        R2D1Collection<ConcurrencyDocument> collection =
            new PersistenceCollectionFactory(documents, indexes, CODEC, indexes::initialize)
                .create(ConcurrencyDocument.class);

        List<Object> creates =
            runConcurrently(
                10,
                index ->
                    () ->
                        collection.create(new ConcurrencyDocument("once", "NZ", 0L, "p" + index)));
        assertThat(creates.stream().filter(PersistenceException.AlreadyExists.class::isInstance))
            .hasSize(9);

        runConcurrently(
            10,
            index ->
                () ->
                    collection.update(
                        "once",
                        value ->
                            new ConcurrencyDocument(
                                "once", "NZ", value.rank() + 1L, value.payload()),
                        50));
        assertThat(collection.get("once").orElseThrow().rank()).isEqualTo(10L);

        Versioned<ConcurrencyDocument> current = collection.getVersioned("once").orElseThrow();
        assertThat(collection.reindex("once")).isEqualTo(ReindexResult.REINDEXED);
        collection.delete("once");
        assertThat(collection.reindex("once")).isEqualTo(ReindexResult.NOOP);
        assertThat(current.version()).isNotBlank();
      } finally {
        clearR2Collection(documents, CONCURRENCY_COLLECTION);
        await(indexes.clear(CONCURRENCY_COLLECTION));
      }
    }
  }

  private static List<Object> runConcurrently(
      int threads, java.util.function.IntFunction<Callable<Object>> task) throws Exception {
    ExecutorService executor = Executors.newFixedThreadPool(threads);
    try {
      List<Future<Object>> futures = new ArrayList<>();
      for (int index = 0; index < threads; index++) {
        Callable<Object> body = task.apply(index);
        futures.add(
            executor.submit(
                () -> {
                  try {
                    return body.call();
                  } catch (PersistenceException failure) {
                    return failure;
                  }
                }));
      }
      List<Object> outcomes = new ArrayList<>();
      for (Future<Object> future : futures) {
        outcomes.add(future.get(2, TimeUnit.MINUTES));
      }
      return outcomes;
    } finally {
      executor.shutdownNow();
    }
  }

  private static StoredDocument content(String value) {
    return new StoredDocument(value.getBytes(StandardCharsets.UTF_8));
  }
}
