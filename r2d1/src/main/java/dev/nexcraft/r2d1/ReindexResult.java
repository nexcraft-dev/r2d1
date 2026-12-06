package dev.nexcraft.r2d1;

/** Outcome of {@link R2D1Collection#reindex(String)}. */
public enum ReindexResult {
  /** The document exists and its index row was written. */
  REINDEXED,
  /** The document does not exist and its index row was deleted. */
  REMOVED,
  /** Nothing changed: no document and no row, or a newer revision already is in the index. */
  NOOP
}
