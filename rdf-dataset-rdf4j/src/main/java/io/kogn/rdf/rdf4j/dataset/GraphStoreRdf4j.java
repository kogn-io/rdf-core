// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.rdf4j.dataset;

import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.ToLongFunction;

import org.eclipse.rdf4j.common.transaction.IsolationLevels;
import org.eclipse.rdf4j.model.Model;
import org.eclipse.rdf4j.model.Statement;
import org.eclipse.rdf4j.model.impl.LinkedHashModel;
import org.eclipse.rdf4j.repository.Repository;
import org.eclipse.rdf4j.repository.RepositoryConnection;
import org.eclipse.rdf4j.repository.RepositoryResult;

import io.kogn.rdf.dataset.DatasetStorageException;
import io.kogn.rdf.dataset.GraphStore;
import io.kogn.rdf.rdf4j.internal.RDF4JConverters;
import io.kogn.rdf.terms.IRI;
import io.kogn.rdf.terms.ReadableGraph;

/**
 * RDF4J-based implementation of {@link GraphStore}.
 *
 * <p>Each operation opens a dedicated {@link RepositoryConnection} from the
 * underlying {@link Repository} and closes it immediately after.</p>
 *
 * <p>A failure of the backend — an I/O error of a file-backed store, a repository that is shut
 * down — reaches the caller as the neutral {@link DatasetStorageException}, never as an RDF4J
 * type; see {@link StorageErrors} for what is and is not translated.</p>
 */
public class GraphStoreRdf4j implements GraphStore {

  private final Repository repository;

  /**
   * Creates a graph store backed by the given RDF4J repository.
   *
   * @param repository the repository to open connections against; must be
   *     initialized — an operation on a repository that is not (shut down, or never initialized)
   *     fails, it does not initialize the repository again
   * @throws NullPointerException if {@code repository} is {@code null}
   */
  public GraphStoreRdf4j(final Repository repository) {
    this.repository = Objects.requireNonNull(repository, "repository must not be null");
  }

  /**
   * {@inheritDoc}
   *
   * <p><strong>Inferred statements are counted.</strong> The delta is measured via
   * {@link RepositoryConnection#size}, which has no {@code includeInferred} parameter to exclude
   * them — RDF4J exposes no such variant — unlike {@link #snapshot}, which requests
   * {@code includeInferred=false} explicitly via {@link RepositoryConnection#getStatements}. This
   * only diverges from {@code snapshot}'s asserted-only view when a reasoning-capable
   * {@link org.eclipse.rdf4j.sail.Sail Sail} sits underneath; the {@code MemoryStore}/
   * {@code NativeStore} configurations this library ships never infer, so the two views coincide
   * today.</p>
   */
  @Override
  public long add(final IRI namedGraph, final ReadableGraph triples) {
    final org.eclipse.rdf4j.model.IRI context = RDF4JConverters.toRDF4JIRI(namedGraph);
    final List<Statement> statements = RDF4JConverters.toStatements(triples);
    return inTransaction(conn -> {
      final long before = conn.size(context);
      statements.forEach(
          statement -> conn.add(statement.getSubject(), statement.getPredicate(), statement.getObject(), context));
      return conn.size(context) - before;
    });
  }

  /**
   * {@inheritDoc}
   *
   * <p>Shares the {@link RepositoryConnection#size} inferred-statements caveat documented on
   * {@link #add(IRI, ReadableGraph)}.</p>
   */
  @Override
  public long remove(final IRI namedGraph, final ReadableGraph triples) {
    final org.eclipse.rdf4j.model.IRI context = RDF4JConverters.toRDF4JIRI(namedGraph);
    final List<Statement> statements = RDF4JConverters.toStatements(triples);
    return inTransaction(conn -> {
      final long before = conn.size(context);
      statements.forEach(
          statement -> conn.remove(statement.getSubject(), statement.getPredicate(), statement.getObject(), context));
      return before - conn.size(context);
    });
  }

  /**
   * Runs a batch mutation inside a single explicit transaction so that the whole
   * triple set is applied atomically (commit on success, rollback on any
   * {@link RuntimeException} or {@link Error} the work function throws). Without
   * this, RDF4J auto-commits per statement, which leaves a half-applied graph on
   * failure and is slow for large batches.
   *
   * <p>The graph size is sampled before and after the mutation inside the same
   * transaction. A bare {@code conn.begin()} would run at the backend's default
   * isolation — {@code SNAPSHOT_READ} for both RDF4J's {@code MemoryStore} and
   * {@code NativeStore} — which only guarantees a single query result is
   * internally consistent, not that two reads in the same transaction (the
   * before- and after-sample) see the same snapshot; a concurrent commit to the
   * same named graph between the two samples would then leak into the delta.
   * The transaction is therefore opened at {@link IsolationLevels#SNAPSHOT}
   * instead, which does guarantee both samples see one consistent snapshot, so
   * the net delta returned to callers is race-free against concurrent writers to
   * the same named graph. {@code SNAPSHOT} rather than
   * {@code SERIALIZABLE} because this transaction never uses its reads as an
   * optimistic-concurrency guard for a later write — see
   * {@link DatasetTransactorRdf4j} for that stronger case.</p>
   */
  private long inTransaction(final ToLongFunction<RepositoryConnection> work) {
    return onConnection(conn -> {
      conn.begin(IsolationLevels.SNAPSHOT);
      try {
        final long result = work.applyAsLong(conn);
        conn.commit();
        return result;
      } catch (Throwable e) {
        try {
          conn.rollback();
        } catch (RuntimeException rollbackEx) {
          e.addSuppressed(rollbackEx);
        }
        throw e;
      }
    });
  }

  /**
   * Runs RDF4J calls on a connection of their own, translating their failures; see
   * {@link StorageErrors} for what may go in, and {@link Connections} for opening and closing.
   */
  private <T> T onConnection(final Function<RepositoryConnection, T> backendCalls) {
    return Connections.using(repository, conn -> StorageErrors.translating(() -> backendCalls.apply(conn)));
  }

  @Override
  public void clear(final IRI namedGraph) {
    final org.eclipse.rdf4j.model.IRI context = RDF4JConverters.toRDF4JIRI(namedGraph);
    onConnection(conn -> {
      conn.clear(context);
      return null;
    });
  }

  /**
   * {@inheritDoc}
   *
   * <p>Rejects an RDF 1.2 triple term or directional language string in the graph with an
   * {@link IllegalStateException}: a SPARQL update can store either, the port data model can
   * represent neither. A term RDF4J rejects when it is added, such as an ill-typed literal, fails
   * the same way.</p>
   *
   * @throws IllegalStateException if the graph holds an RDF 1.2 triple term or directional
   *     language string, or a term RDF4J rejects; for the latter the message names the term
   */
  @Override
  public ReadableGraph snapshot(final IRI namedGraph) {
    final org.eclipse.rdf4j.model.IRI context = RDF4JConverters.toRDF4JIRI(namedGraph);
    final List<Statement> statements = onConnection(conn -> {
      try (RepositoryResult<Statement> result = conn.getStatements(null, null, null, false, context)) {
        return result.asList();
      }
    });
    final Model model = new LinkedHashModel(statements);
    RDF4JConverters.requireRDF11Terms(model);
    return RDF4JValues.toGraph(model);
  }

  /**
   * {@inheritDoc}
   *
   * <p>Shares the {@link RepositoryConnection#size} inferred-statements caveat documented on
   * {@link #add(IRI, ReadableGraph)}.</p>
   */
  @Override
  public long count(final IRI namedGraph) {
    final org.eclipse.rdf4j.model.IRI context = RDF4JConverters.toRDF4JIRI(namedGraph);
    return onConnection(conn -> conn.size(context));
  }

  /**
   * {@inheritDoc}
   *
   * <p>Shares the {@link RepositoryConnection#size} inferred-statements caveat documented on
   * {@link #add(IRI, ReadableGraph)}.</p>
   */
  @Override
  public long count() {
    return onConnection(conn -> conn.size());
  }
}
