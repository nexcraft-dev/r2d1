package dev.nexcraft.r2d1.spi;

import java.util.Objects;
import org.jspecify.annotations.Nullable;

/** A precondition of a conditional write failed because the object exists or has changed. */
public final class ConditionFailedException extends StorageException {

  private final DocumentKey documentKey;

  public ConditionFailedException(DocumentKey documentKey, @Nullable Throwable cause) {
    super(messageFor(documentKey), cause);
    this.documentKey = documentKey;
  }

  public ConditionFailedException(DocumentKey documentKey) {
    super(messageFor(documentKey));
    this.documentKey = documentKey;
  }

  private static String messageFor(DocumentKey documentKey) {
    Objects.requireNonNull(documentKey, "documentKey");
    return "Write condition failed: " + documentKey.collection() + "/" + documentKey.id();
  }

  public DocumentKey documentKey() {
    return documentKey;
  }
}
