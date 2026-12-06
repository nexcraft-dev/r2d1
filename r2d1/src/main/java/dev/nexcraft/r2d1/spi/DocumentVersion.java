package dev.nexcraft.r2d1.spi;

import java.util.Objects;
import java.util.OptionalLong;

/**
 * Version information of a stored document without its content.
 *
 * @param version opaque version token. For R2 this is the etag without quotes.
 * @param revision value of the {@code r2d1-rev} metadata, or empty when the object has none
 */
public record DocumentVersion(String version, OptionalLong revision) {

  public DocumentVersion {
    SpiValidation.requireText(version, "version");
    Objects.requireNonNull(revision, "revision");
  }
}
