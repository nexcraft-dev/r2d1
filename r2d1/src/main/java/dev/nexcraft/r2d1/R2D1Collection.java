package dev.nexcraft.r2d1;

import java.util.Optional;
import java.util.function.UnaryOperator;

/**
 * A named document collection exposed by an R2D1 adapter.
 *
 * <p>Document identifiers are non-blank strings so one identifier can be used consistently as a
 * document key and index value. Implementations must fail fast for null documents and null or blank
 * identifiers.
 *
 * @param <T> document type
 */
public interface R2D1Collection<T> {

  /**
   * Creates or replaces a document using the value of its {@code @Id}-annotated member.
   *
   * @param document document to store
   */
  void put(T document);

  /**
   * Finds a document by its identifier.
   *
   * @param id non-blank document identifier
   * @return the document, or an empty optional when no document has that identifier
   */
  Optional<T> get(String id);

  /**
   * Deletes a document by its identifier. Deleting an absent document has no effect.
   *
   * @param id non-blank document identifier
   */
  void delete(String id);

  /**
   * Rebuilds this collection's derived index from authoritative documents.
   *
   * <p>The document store is authoritative for both content and logical existence. This synchronous
   * maintenance operation is intended to run while application writes to the collection are paused.
   * It is idempotent for an unchanged authoritative collection, but it is not atomic: a failure
   * after index rows are cleared can leave the derived index incomplete. Resolve the failure and
   * invoke this method again to restore the projection.
   */
  void rebuildIndex();

  /**
   * Starts an immutable indexed query.
   *
   * @return a new query
   */
  Query<T> query();

  /**
   * Finds a document together with the opaque version of the stored object.
   *
   * <p>Pass the version to {@link #put(Object, String)} for an optimistic write.
   *
   * @param id non-blank document identifier
   * @return the document and its version, or an empty optional when no document has that identifier
   * @throws UnsupportedOperationException if the document store cannot read versions
   */
  default Optional<Versioned<T>> getVersioned(String id) {
    throw new UnsupportedOperationException("This collection does not support versioned reads");
  }

  /**
   * Replaces a document only if the stored object still has {@code ifVersion}.
   *
   * <p>The check and the write are one request to the document store. If the write loses, the index
   * is not changed. If the write succeeds and the index write fails, this method throws {@link
   * PersistenceException.PartialFailure}. A network failure during the write leaves the result
   * unknown: the write may have been committed.
   *
   * @param document replacement document
   * @param ifVersion version from {@link #getVersioned(String)}
   * @return the version of the stored object after the write
   * @throws PersistenceException.Conflict if the stored object changed
   * @throws PersistenceException.NotFound if the stored object does not exist
   * @throws UnsupportedOperationException if the document store cannot write conditionally
   */
  default WriteResult put(T document, String ifVersion) {
    throw new UnsupportedOperationException("This collection does not support conditional writes");
  }

  /**
   * Creates a document only if no document has the same identifier.
   *
   * <p>The check and the write are one request to the document store. This is not a check followed
   * by a write.
   *
   * @param document document to create
   * @return the version of the stored object
   * @throws PersistenceException.AlreadyExists if a document with this identifier exists
   * @throws UnsupportedOperationException if the document store cannot write conditionally
   */
  default WriteResult create(T document) {
    throw new UnsupportedOperationException("This collection does not support conditional writes");
  }

  /**
   * Reads a document, applies {@code mutator}, and writes the result with the version that was
   * read. It repeats on {@link PersistenceException.Conflict}, at most 5 times.
   *
   * <p>If {@code mutator} throws, the exception propagates and nothing is retried. A write that was
   * committed is never repeated. The mutator must return a document with the same identifier.
   *
   * @param id non-blank document identifier
   * @param mutator function that returns the new document
   * @return the stored document and its new version
   * @throws PersistenceException.NotFound if the document does not exist
   * @throws PersistenceException.Conflict if every attempt lost
   */
  default Versioned<T> update(String id, UnaryOperator<T> mutator) {
    return update(id, mutator, 5);
  }

  /**
   * Same as {@link #update(String, UnaryOperator)} with an explicit attempt limit.
   *
   * @param maxAttempts number of read-mutate-write attempts, at least 1
   */
  default Versioned<T> update(String id, UnaryOperator<T> mutator, int maxAttempts) {
    throw new UnsupportedOperationException("This collection does not support conditional writes");
  }

  /**
   * Repairs the index row of one document from the authoritative document.
   *
   * <p>It is safe to run at the same time as normal writes and safe to run twice.
   *
   * @param id non-blank document identifier
   * @return what the call did
   * @throws UnsupportedOperationException if the document store cannot read versions
   */
  default ReindexResult reindex(String id) {
    throw new UnsupportedOperationException("This collection does not support reindex(id)");
  }
}
