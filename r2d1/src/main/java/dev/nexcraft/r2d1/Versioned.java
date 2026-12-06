package dev.nexcraft.r2d1;

import java.util.Objects;

/**
 * A document with the opaque version that identifies the stored object it was read from.
 *
 * @param document the document
 * @param version opaque version token. Pass it to {@link R2D1Collection#put(Object, String)}.
 */
public record Versioned<T>(T document, String version) {

  public Versioned {
    Objects.requireNonNull(document, "document");
    Objects.requireNonNull(version, "version");
  }
}
