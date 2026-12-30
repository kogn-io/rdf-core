// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.dataset;

/**
 * Signals that the store failed while carrying out a graph operation, committing a transaction, or
 * being opened or closed for an operation of any port.
 *
 * <p>Thrown by the graph operations of {@link GraphStore} — and therefore of {@link DatasetTx},
 * which inherits them — and by {@link DatasetTx#contains}, when the backend could not do its
 * work: an I/O error of a file-backed store, a store that is shut down or locked, a failure
 * while reading the result. It is also thrown by {@link DatasetTransactor#inTransaction} when
 * the commit fails for any reason other than a lost race, which is reported as the more
 * specific {@link ConcurrencyConflictException}.</p>
 *
 * <p>{@link SparqlQuery}, {@link SparqlUpdate} and {@link DatasetExport} throw it as well when the
 * store cannot be opened for the call; what fails after that is a
 * {@link SparqlEvaluationException} or an {@link RdfExportException}. Every port also reports with
 * this type that an operation succeeded and only closing the store's connection failed after it.
 * The message says so; a write has been applied then, and repeating it would apply it twice.</p>
 *
 * <p>A port that opens stores, rather than working with one it was handed, may report a store
 * that cannot be opened with this type or with a more specific subtype of its own.</p>
 *
 * <p>This is the neutral, backend-independent form of a storage failure. Implementations
 * translate their backend's failure signal into it and keep the original as
 * {@linkplain Throwable#getCause() cause}, so a caller can handle a failing store without importing a backend type through a
 * port whose purpose is to keep the backend out of the consumer.</p>
 *
 * <p>What the type does <em>not</em> cover: a {@code null} argument ({@link NullPointerException}),
 * an RDF 1.2 triple term, a directional language string or a term the backend rejects in a
 * stored graph ({@link IllegalStateException}, see {@link GraphStore#snapshot}), and the use of a {@link DatasetTx} after its transaction has ended
 * ({@link IllegalStateException}, see {@link DatasetTx}) are defects of the call or of the stored
 * content, not failures of the store, and keep their own types. In particular a retry is pointless for them.</p>
 *
 * <p>Whether a retry of a storage failure can succeed depends on what failed, which the type
 * alone does not say; inspect the message or the cause. A failed {@link GraphStore#add} or
 * {@link GraphStore#remove} outside a transaction is rolled back, unless only the closing after
 * it failed; inside
 * {@link DatasetTransactor#inTransaction} the exception rolls the whole unit of work back like
 * any other.</p>
 */
public class DatasetStorageException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  /**
   * Creates a storage exception describing a failed graph operation or commit.
   *
   * @param message what went wrong in the store
   * @param cause the backend's original failure signal; may be {@code null}
   */
  public DatasetStorageException(final String message, final Throwable cause) {
    super(message, cause);
  }
}
