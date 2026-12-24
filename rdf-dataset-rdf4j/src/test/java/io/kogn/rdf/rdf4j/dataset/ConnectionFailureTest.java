// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.rdf4j.dataset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Consumer;
import java.util.stream.Stream;

import org.eclipse.rdf4j.repository.Repository;
import org.eclipse.rdf4j.repository.RepositoryConnection;
import org.eclipse.rdf4j.repository.RepositoryException;
import org.eclipse.rdf4j.repository.base.RepositoryConnectionWrapper;
import org.eclipse.rdf4j.repository.base.RepositoryWrapper;
import org.eclipse.rdf4j.repository.sail.SailRepository;
import org.eclipse.rdf4j.sail.memory.MemoryStore;
import org.eclipse.rdf4j.sail.nativerdf.NativeStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import io.kogn.rdf.dataset.DatasetStorageException;
import io.kogn.rdf.dataset.RdfFormat;
import io.kogn.rdf.rdf4j.RDF4JFactory;
import io.kogn.rdf.rdf4j.RDF4JIRI;
import io.kogn.rdf.terms.Graph;
import io.kogn.rdf.terms.IRI;

/**
 * Opening and closing the connection behind a port operation: every port reports a failure of
 * either as the neutral {@link DatasetStorageException}, and a failed close never hides the
 * failure of the operation itself.
 */
class ConnectionFailureTest {

  private static final IRI GRAPH = RDF4JIRI.of("https://example.org/graph/1");
  private static final String TRIPLE = "<https://example.org/s> <https://example.org/p> <https://example.org/o>";
  private static final String INSERT = "INSERT DATA { GRAPH <" + GRAPH.getIRIString() + "> { " + TRIPLE + " } }";
  private static final String SYNTAX_ERROR = "THIS IS NOT SPARQL";

  @TempDir
  Path tmp;

  private Repository repository;

  @BeforeEach
  void setUp() {
    repository = new SailRepository(new MemoryStore());
    repository.init();
  }

  @AfterEach
  void tearDown() {
    repository.shutDown();
  }

  private static Graph oneTriple() {
    final RDF4JFactory rdf = new RDF4JFactory();
    final Graph graph = rdf.createGraph();
    graph.add(RDF4JIRI.of("https://example.org/s"), RDF4JIRI.of("https://example.org/p"),
        RDF4JIRI.of("https://example.org/o"));
    return graph;
  }

  private static Arguments operation(final String name, final Consumer<Repository> operation) {
    return Arguments.of(name, operation);
  }

  /** One successful call per operation that opens a connection of its own. */
  static Stream<Arguments> operations() {
    return Stream.of(operation("select", r -> new SparqlQueryRdf4j(r).select("SELECT * WHERE { ?s ?p ?o }")),
        operation("construct", r -> new SparqlQueryRdf4j(r).construct("CONSTRUCT WHERE { ?s ?p ?o }")),
        operation("ask", r -> new SparqlQueryRdf4j(r).ask("ASK { ?s ?p ?o }")),
        operation("update", r -> new SparqlUpdateRdf4j(r).update(INSERT)),
        operation("export dataset",
            r -> new DatasetExportRdf4j(r).export(new ByteArrayOutputStream(), RdfFormat.NQUADS)),
        operation("export named graph",
            r -> new DatasetExportRdf4j(r).export(new ByteArrayOutputStream(), RdfFormat.TURTLE, GRAPH)),
        operation("GraphStore.add", r -> new GraphStoreRdf4j(r).add(GRAPH, oneTriple())),
        operation("GraphStore.remove", r -> new GraphStoreRdf4j(r).remove(GRAPH, oneTriple())),
        operation("GraphStore.clear", r -> new GraphStoreRdf4j(r).clear(GRAPH)),
        operation("GraphStore.snapshot", r -> new GraphStoreRdf4j(r).snapshot(GRAPH)),
        operation("GraphStore.count(graph)", r -> new GraphStoreRdf4j(r).count(GRAPH)),
        operation("GraphStore.count", r -> new GraphStoreRdf4j(r).count()),
        operation("inTransaction", r -> new DatasetTransactorRdf4j(r).inTransaction(tx -> tx.count())));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("operations")
  @DisplayName("a connection that cannot be opened is a DatasetStorageException on every port")
  void connectionCannotBeOpened(final String name, final Consumer<Repository> operation) {
    final RepositoryException failure = new RepositoryException("no connection left");
    final Repository noConnection = new RepositoryWrapper(repository) {
      @Override
      public RepositoryConnection getConnection() {
        throw failure;
      }
    };

    assertThatThrownBy(() -> operation.accept(noConnection)).isExactlyInstanceOf(DatasetStorageException.class)
        .hasCause(failure);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("operations")
  @DisplayName("a store that RDF4J cannot start when the connection is opened is a DatasetStorageException on every port")
  void storeCannotBeStarted(final String name, final Consumer<Repository> operation) throws IOException {
    // given — a NativeStore whose data directory is a file; the wrapper stands in for a repository
    // that calls itself initialized and starts its store only when a connection is asked for
    final Path file = Files.writeString(tmp.resolve("no-directory"), "");
    final Repository unopenable = new RepositoryWrapper(new SailRepository(new NativeStore(file.toFile()))) {
      @Override
      public boolean isInitialized() {
        return true;
      }
    };

    assertThatThrownBy(() -> operation.accept(unopenable)).isExactlyInstanceOf(DatasetStorageException.class)
        .hasCauseInstanceOf(RepositoryException.class);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("operations")
  @DisplayName("a repository that was shut down is a DatasetStorageException on every port, and stays shut down")
  void repositoryIsShutDown(final String name, final Consumer<Repository> operation) {
    repository.shutDown();

    assertThatThrownBy(() -> operation.accept(repository)).isExactlyInstanceOf(DatasetStorageException.class)
        .hasMessageContaining("not initialized");
    assertThat(repository.isInitialized()).isFalse();
  }

  /** Closes the real connection, then reports a failure. */
  private Repository failingClose(final RuntimeException failure) {
    return new RepositoryWrapper(repository) {
      @Override
      public RepositoryConnection getConnection() {
        return new RepositoryConnectionWrapper(this, super.getConnection()) {
          @Override
          public void close() {
            super.close();
            throw failure;
          }
        };
      }
    };
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("operations")
  @DisplayName("a failed close after a successful operation is a DatasetStorageException, no failure of the operation")
  void closeFailsAfterSuccess(final String name, final Consumer<Repository> operation) {
    final RuntimeException failure = new RepositoryException("close failed");

    assertThatThrownBy(() -> operation.accept(failingClose(failure))).isExactlyInstanceOf(DatasetStorageException.class)
        .hasMessageContaining("closing the connection failed")
        .hasCause(failure);
  }

  @Test
  @DisplayName("an update or a transaction whose close fails has been applied all the same")
  void closeFailsAfterCommit_theWriteIsDurable() {
    final Repository failingClose = failingClose(new RepositoryException("close failed"));
    final GraphStoreRdf4j store = new GraphStoreRdf4j(repository);

    assertThatThrownBy(() -> new SparqlUpdateRdf4j(failingClose).update(INSERT))
        .isInstanceOf(DatasetStorageException.class);
    assertThat(store.count(GRAPH)).isEqualTo(1L);

    store.clear(GRAPH);
    assertThatThrownBy(() -> new DatasetTransactorRdf4j(failingClose).inTransaction(tx -> tx.add(GRAPH, oneTriple())))
        .isInstanceOf(DatasetStorageException.class);
    assertThat(store.count(GRAPH)).isEqualTo(1L);
  }

  /** One failing call per port whose operation fails for a reason of its own once the connection is open. */
  static Stream<Arguments> failingOperations() {
    return Stream.of(operation("select", r -> new SparqlQueryRdf4j(r).select(SYNTAX_ERROR)),
        operation("construct", r -> new SparqlQueryRdf4j(r).construct(SYNTAX_ERROR)),
        operation("ask", r -> new SparqlQueryRdf4j(r).ask(SYNTAX_ERROR)),
        operation("update", r -> new SparqlUpdateRdf4j(r).update(SYNTAX_ERROR)),
        operation("export", r -> new DatasetExportRdf4j(r).export(new BrokenPipe(), RdfFormat.NQUADS)),
        operation("inTransaction", r -> new DatasetTransactorRdf4j(r).inTransaction(tx -> {
          throw new IllegalArgumentException("work failed");
        })));
  }

  /** A sink that takes no byte. */
  private static final class BrokenPipe extends OutputStream {
    @Override
    public void write(final int b) throws IOException {
      throw new IOException("broken pipe");
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("failingOperations")
  @DisplayName("a failed close does not hide the failure of the operation: it is attached as suppressed")
  void closeFailsAfterFailure(final String name, final Consumer<Repository> operation) {
    new GraphStoreRdf4j(repository).add(GRAPH, oneTriple());
    final Throwable own = catchThrowable(() -> operation.accept(repository));
    final RuntimeException failure = new RepositoryException("close failed");

    assertThatThrownBy(() -> operation.accept(failingClose(failure))).isExactlyInstanceOf(own.getClass())
        .hasMessage(own.getMessage())
        .satisfies(thrown -> assertThat(thrown.getSuppressed()).containsExactly(failure));
  }

  @Test
  @DisplayName("a failed rollback does not hide what ended the transaction: it is attached as suppressed")
  void rollbackFails_isSuppressed() {
    final RuntimeException rollbackFailure = new RepositoryException("rollback failed");
    final IllegalArgumentException own = new IllegalArgumentException("work failed");
    final Repository failingRollback = new RepositoryWrapper(repository) {
      @Override
      public RepositoryConnection getConnection() {
        return new RepositoryConnectionWrapper(this, super.getConnection()) {
          @Override
          public void rollback() {
            super.rollback();
            throw rollbackFailure;
          }
        };
      }
    };

    assertThatThrownBy(() -> new DatasetTransactorRdf4j(failingRollback).inTransaction(tx -> {
      throw own;
    })).isSameAs(own).satisfies(thrown -> assertThat(thrown.getSuppressed()).containsExactly(rollbackFailure));
  }
}
