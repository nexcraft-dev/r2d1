package dev.nexcraft.r2d1.spi;

import java.util.Objects;
import java.util.OptionalLong;

/**
 * A stored document together with its opaque version token and optional revision.
 *
 * @param document stored bytes
 * @param version opaque version token. For R2 this is the etag without quotes.
 * @param revision value of the {@code r2d1-rev} metadata, or empty when the object has none
 */
public record VersionedDocument(StoredDocument document, String version, OptionalLong revision) {

  public VersionedDocument {
    Objects.requireNonNull(document, "document");
    SpiValidation.requireText(version, "version");
    Objects.requireNonNull(revision, "revision");
  }
}
