package dev.nexcraft.r2d1.spi;

import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.CompletionStage;

/**
 * A {@link DocumentStore} that can read version tokens and write with a precondition.
 *
 * <p>The check of a precondition and the write must be one atomic operation in the store. An
 * implementation must not check first and write second.
 *
 * <p>A failed precondition completes with {@link ConditionFailedException}. A missing object on
 * {@link WriteCondition.IfVersion} completes with {@link DocumentNotFoundException}.
 */
public interface ConditionalDocumentStore extends DocumentStore {

  /**
   * Reads a document with its version.
   *
   * @return the document, or an empty value if the document does not exist
   */
  CompletionStage<Optional<VersionedDocument>> getVersioned(DocumentKey key);

  /**
   * Reads the version of a document without its content.
   *
   * @return the version, or an empty value if the document does not exist
   */
  CompletionStage<Optional<DocumentVersion>> head(DocumentKey key);

  /**
   * Writes a document if the condition holds.
   *
   * @param revision value for the {@code r2d1-rev} metadata, or empty to write no revision
   * @return the version token of the new object
   */
  CompletionStage<String> write(
      DocumentKey key, StoredDocument document, WriteCondition condition, OptionalLong revision);
}
