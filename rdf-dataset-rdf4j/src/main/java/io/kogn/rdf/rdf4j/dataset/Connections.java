// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.rdf4j.dataset;

import java.util.function.Function;

import org.eclipse.rdf4j.repository.Repository;
import org.eclipse.rdf4j.repository.RepositoryConnection;
import org.eclipse.rdf4j.repository.RepositoryException;

import io.kogn.rdf.dataset.DatasetStorageException;

/**
 * Runs one operation of a content adapter on a connection of its own, and reports a failure to
 * open or close that connection the same way for every port: as the neutral
 * {@link DatasetStorageException}. What fails in between is the operation's own failure and is
 * translated by the caller ({@link StorageErrors}, {@link SparqlErrors}, the export's own catch).
 *
 * <p><strong>Opening</strong> refuses a repository that is not initialized. RDF4J's
 * {@code SailRepository.getConnection()} initializes a repository that is not
 * initialized, and {@code shutDown()} only resets that state — so without this check a port used
 * after its repository was shut down silently starts the store again: a {@code MemoryStore} comes
 * back empty, a {@code NativeStore} locks its directory again. RDF4J does not tell "shut down"
 * from "never initialized", so a never-initialized repository is refused as well; the caller
 * initializes it. The check and the {@code getConnection()} after it are not atomic: a
 * {@code shutDown()} in between still lets RDF4J initialize the repository again. A repository
 * that refuses a second initialization itself, as the hosting adapter builds them, closes that
 * window.</p>
 *
 * <p><strong>Closing.</strong> If the operation failed, its failure is what the caller gets, and a
 * failed close is attached to it as suppressed. If the operation succeeded, the failed close is
 * reported, as a {@link DatasetStorageException} whose message says that the operation itself had
 * succeeded: a connection the backend cannot close is a store in trouble, which the caller learns
 * from nobody else, but it is no evaluation or export failure. A write has been applied then, and
 * a retry would apply it again.</p>
 */
final class Connections {

  private Connections() {
  }

  /**
   * Opens a connection to {@code repository}, runs {@code work} on it and closes it.
   *
   * @param <T> the type of the result
   * @param repository the repository to connect to
   * @param work the operation; translates the failures of its own RDF4J calls
   * @return the result of {@code work}
   * @throws DatasetStorageException if the repository is not initialized — shut down, or never
   *     initialized —, opening the connection fails, or closing it fails after {@code work}
   *     succeeded
   */
  static <T> T using(final Repository repository, final Function<RepositoryConnection, T> work) {
    final RepositoryConnection conn = StorageErrors.translating(() -> open(repository));
    Throwable failure = null;
    try {
      return work.apply(conn);
    } catch (Throwable e) {
      failure = e;
      throw e;
    } finally {
      close(conn, failure);
    }
  }

  private static RepositoryConnection open(final Repository repository) {
    if (!repository.isInitialized()) {
      throw new RepositoryException("the repository is not initialized: it was shut down, or never initialized");
    }
    return repository.getConnection();
  }

  private static void close(final RepositoryConnection conn, final Throwable failure) {
    try {
      conn.close();
    } catch (RuntimeException closeEx) {
      if (failure == null) {
        throw new DatasetStorageException(
            "the operation succeeded, but closing the connection failed: " + closeEx.getMessage(), closeEx);
      }
      failure.addSuppressed(closeEx);
    }
  }
}
