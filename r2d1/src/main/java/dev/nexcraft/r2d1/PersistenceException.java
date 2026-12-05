package dev.nexcraft.r2d1;

import dev.nexcraft.r2d1.spi.DocumentKey;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import org.jspecify.annotations.Nullable;

/** Failure raised while coordinating authoritative documents with their derived index. */
public class PersistenceException extends RuntimeException {

  /**
   * Creates a persistence failure with a detail message.
   *
   * @param message failure detail
   */
  public PersistenceException(String message) {
    super(message);
  }

  /**
   * Creates a persistence failure with a detail message and cause.
   *
   * @param message failure detail
   * @param cause underlying failure
   */
  public PersistenceException(String message, Throwable cause) {
    super(message, cause);
  }

  /** Failure after the authoritative operation succeeded but the derived index operation failed. */
  public static final class PartialFailure extends PersistenceException {

    /** The index step that failed after the document write succeeded. */
    public enum Step {
      INDEX_UPSERT("index-upsert"),
      INDEX_DELETE("index-delete");

      private final String label;

      Step(String label) {
        this.label = label;
      }

      /** Returns the stable wire name, for example {@code index-upsert}. */
      public String label() {
        return label;
      }
    }

    private final DocumentKey documentKey;
    private final @Nullable Step step;
    private final OptionalLong revision;

    public PartialFailure(String message, DocumentKey documentKey, Throwable cause) {
      this(message, documentKey, cause, null, OptionalLong.empty());
    }

    public PartialFailure(
        String message,
        DocumentKey documentKey,
        Throwable cause,
        @Nullable Step step,
        OptionalLong revision) {
      super(message, cause);
      this.documentKey = Objects.requireNonNull(documentKey, "documentKey");
      this.step = step;
      this.revision = Objects.requireNonNull(revision, "revision");
    }

    public DocumentKey documentKey() {
      return documentKey;
    }

    public String collection() {
      return documentKey.collection();
    }

    public String id() {
      return documentKey.id();
    }

    /** Returns the failed step, or empty if the throwing code did not record it. */
    public Optional<Step> step() {
      return Optional.ofNullable(step);
    }

    /** Returns the revision of the written document when revisions are enabled. */
    public OptionalLong revision() {
      return revision;
    }
  }

  /** A conditional write failed because the stored document changed after it was read. */
  public static final class Conflict extends PersistenceException {

    private final DocumentKey documentKey;

    public Conflict(String message, DocumentKey documentKey, @Nullable Throwable cause) {
      super(message, cause);
      this.documentKey = Objects.requireNonNull(documentKey, "documentKey");
    }

    public DocumentKey documentKey() {
      return documentKey;
    }
  }

  /** A conditional write or update targeted a document that does not exist. */
  public static final class NotFound extends PersistenceException {

    private final DocumentKey documentKey;

    public NotFound(String message, DocumentKey documentKey, @Nullable Throwable cause) {
      super(message, cause);
      this.documentKey = Objects.requireNonNull(documentKey, "documentKey");
    }

    public DocumentKey documentKey() {
      return documentKey;
    }
  }

  /** {@code create} targeted a document that already exists. */
  public static final class AlreadyExists extends PersistenceException {

    private final DocumentKey documentKey;

    public AlreadyExists(String message, DocumentKey documentKey, @Nullable Throwable cause) {
      super(message, cause);
      this.documentKey = Objects.requireNonNull(documentKey, "documentKey");
    }

    public DocumentKey documentKey() {
      return documentKey;
    }
  }

  public static final class InconsistentState extends PersistenceException {

    /** Inconsistent document identity. */
    private final DocumentKey documentKey;

    /**
     * Creates an inconsistent-state failure for one document.
     *
     * @param message consistency failure detail
     * @param documentKey inconsistent document identity
     * @param cause underlying authoritative lookup failure
     */
    public InconsistentState(String message, DocumentKey documentKey, Throwable cause) {
      super(message, cause);
      this.documentKey = Objects.requireNonNull(documentKey, "documentKey");
    }

    /**
     * Returns the inconsistent document identity.
     *
     * @return inconsistent document key
     */
    public DocumentKey documentKey() {
      return documentKey;
    }
  }
}
