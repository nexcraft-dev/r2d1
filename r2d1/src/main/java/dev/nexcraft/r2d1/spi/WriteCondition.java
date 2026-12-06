package dev.nexcraft.r2d1.spi;

import java.util.Objects;

/** Precondition for one {@link ConditionalDocumentStore#write} call. */
public sealed interface WriteCondition {

  /** Write without a precondition. */
  record None() implements WriteCondition {}

  /** Write only if the stored object still has this version token. */
  record IfVersion(String version) implements WriteCondition {

    public IfVersion {
      SpiValidation.requireText(version, "version");
    }
  }

  /** Write only if no object exists. The check and the write must be one atomic operation. */
  record IfAbsent() implements WriteCondition {}

  static WriteCondition none() {
    return new None();
  }

  static WriteCondition ifVersion(String version) {
    return new IfVersion(Objects.requireNonNull(version, "version"));
  }

  static WriteCondition ifAbsent() {
    return new IfAbsent();
  }
}
