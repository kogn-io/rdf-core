// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.dataset;

/**
 * Signals that a dataset or a graph could not be serialized to the caller's stream.
 *
 * <p>Thrown by {@link DatasetExport} and {@link GraphExport} when writing fails — a broken pipe,
 * a full disk, a closed stream, or a serializer refusing what it was handed — and by
 * {@link DatasetExport} also when the open store fails while its statements are being read.
 * Export is a read, so either way the data is unaffected: a
 * failure here says only that the document did not reach its destination in full. A store that
 * cannot be opened at all, for instance because it is shut down, is a
 * {@link DatasetStorageException} instead; nothing has been written to the stream then.</p>
 *
 * <p>This is the neutral, backend-independent form of that failure. Implementations
 * translate their backend's I/O or handler signal into it and keep the original as
 * {@linkplain Throwable#getCause() cause}, so a caller can react to a failed dump without
 * catching a backend type leaking through a port whose purpose is to keep the backend out
 * of the consumer.</p>
 *
 * <p>Whether a retry can succeed depends on what failed, not on the request: unlike
 * {@link MalformedSparqlException}, which is deterministic, the same export to a fresh
 * stream may well work after a failed sink, but hardly after a failing read; inspect the cause. Note that a failed export may already have written a prefix of the
 * document — the stream is not rolled back, so a caller retrying must discard whatever the
 * failed attempt produced.</p>
 */
public class RdfExportException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  /**
   * Creates an export exception describing a failed serialization.
   *
   * @param message what went wrong while writing
   * @param cause the backend's original I/O or handler signal; may be {@code null}
   */
  public RdfExportException(final String message, final Throwable cause) {
    super(message, cause);
  }
}
