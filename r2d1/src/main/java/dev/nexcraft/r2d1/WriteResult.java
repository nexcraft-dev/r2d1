package dev.nexcraft.r2d1;

import java.util.Objects;

/**
 * Result of a conditional write.
 *
 * @param version opaque version token of the stored object after the write
 */
public record WriteResult(String version) {

  public WriteResult {
    Objects.requireNonNull(version, "version");
  }
}
