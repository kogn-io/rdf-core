// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.rdf4j.dataset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Stream;

import org.eclipse.rdf4j.common.iteration.CloseableIteration;
import org.eclipse.rdf4j.common.iteration.CloseableIteratorIteration;
import org.eclipse.rdf4j.model.Model;
import org.eclipse.rdf4j.model.Resource;
import org.eclipse.rdf4j.model.Statement;
import org.eclipse.rdf4j.model.Value;
import org.eclipse.rdf4j.model.impl.SimpleValueFactory;
import org.eclipse.rdf4j.query.MalformedQueryException;
import org.eclipse.rdf4j.query.QueryEvaluationException;
import org.eclipse.rdf4j.query.UpdateExecutionException;
import org.eclipse.rdf4j.repository.Repository;
import org.eclipse.rdf4j.repository.RepositoryConnection;
import org.eclipse.rdf4j.repository.RepositoryException;
import org.eclipse.rdf4j.repository.base.RepositoryConnectionWrapper;
import org.eclipse.rdf4j.repository.base.RepositoryWrapper;
import org.eclipse.rdf4j.repository.sail.SailRepository;
import org.eclipse.rdf4j.rio.RDFFormat;
import org.eclipse.rdf4j.rio.RDFHandlerException;
import org.eclipse.rdf4j.rio.Rio;
import org.eclipse.rdf4j.rio.UnsupportedRDFormatException;
import org.eclipse.rdf4j.sail.SailConflictException;
import org.eclipse.rdf4j.sail.SailConnection;
import org.eclipse.rdf4j.sail.helpers.SailConnectionWrapper;
import org.eclipse.rdf4j.sail.helpers.SailWrapper;
import org.eclipse.rdf4j.sail.memory.MemoryStore;
import org.eclipse.rdf4j.sail.nativerdf.NativeStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import io.kogn.rdf.dataset.BindingSet;
import io.kogn.rdf.dataset.ConcurrencyConflictException;
import io.kogn.rdf.dataset.DatasetStorageException;
import io.kogn.rdf.dataset.DatasetTx;
import io.kogn.rdf.dataset.MalformedSparqlException;
import io.kogn.rdf.dataset.RdfExportException;
import io.kogn.rdf.dataset.RdfFormat;
import io.kogn.rdf.dataset.SparqlEvaluationException;
import io.kogn.rdf.rdf4j.RDF4JFactory;
import io.kogn.rdf.rdf4j.RDF4JIRI;
import io.kogn.rdf.terms.Graph;
import io.kogn.rdf.terms.IRI;
import io.kogn.rdf.terms.Literal;
import io.kogn.rdf.terms.RDFTerm;
import io.kogn.rdf.terms.ReadableGraph;
import io.kogn.rdf.terms.Triple;
import io.kogn.rdf.terms.vocab.VocabXsd;

/**
 * Tests for the RDF4J dataset port implementations.
 *
 * <p>Uses an in-memory RDF4J store; no Spring context required.</p>
 */
class DatasetRdf4jTest {

  private Repository repository;
  private RDF4JFactory rdf;

  private static final IRI GRAPH_1 = RDF4JIRI.of("https://example.org/graph/1");
  private static final IRI GRAPH_2 = RDF4JIRI.of("https://example.org/graph/2");
  private static final IRI SUBJECT = RDF4JIRI.of("https://example.org/subject");
  private static final IRI PREDICATE = RDF4JIRI.of("https://example.org/predicate");
  private static final IRI OBJECT = RDF4JIRI.of("https://example.org/object");
  private static final IRI XSD_DOUBLE = RDF4JIRI.of("http://www.w3.org/2001/XMLSchema#double");

  @BeforeEach
  void setUp() {
    repository = new SailRepository(new MemoryStore());
    repository.init();
    rdf = new RDF4JFactory();
  }

  @AfterEach
  void tearDown() {
    if (repository != null) {
      repository.shutDown();
    }
  }

  private Graph singleTripleGraph() {
    final Graph graph = rdf.createGraph();
    graph.add(rdf.createTriple(SUBJECT, PREDICATE, OBJECT));
    return graph;
  }

  /**
   * A well-formed query whose evaluation always fails, without touching the network: the
   * {@code SERVICE} target has no host, so RDF4J's federated-service client gives up before it
   * opens a connection and reports a {@link QueryEvaluationException}.
   */
  private static final String UNREACHABLE_SERVICE_PATTERN = "SERVICE <urn:kognio:no-such-endpoint> { ?s ?p ?o }";

  /**
   * A well-formed update whose execution fails as soon as {@link #GRAPH_1} holds a triple: without
   * {@code SILENT}, {@code CREATE GRAPH} for an existing graph is an error, which RDF4J reports as
   * an {@link UpdateExecutionException}.
   */
  private static final String CREATE_EXISTING_GRAPH = "CREATE GRAPH <" + GRAPH_1.getIRIString() + ">";

  private Graph valueTriple(final String value) {
    final Graph graph = rdf.createGraph();
    graph.add(rdf.createTriple(SUBJECT, PREDICATE, rdf.createLiteral(value)));
    return graph;
  }

  private void awaitUninterruptibly(final CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  private void awaitUninterruptibly(final CyclicBarrier barrier) {
    try {
      barrier.await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    } catch (BrokenBarrierException e) {
      throw new IllegalStateException(e);
    }
  }

  /**
   * The two Sail implementations the RDF4J hosting adapter actually ships
   * ({@code IN_MEMORY} / {@code PERSISTENT}) — used to parameterize the tests whose guarantees are
   * store-specific (isolation, conflict detection) rather than plain functional behaviour, which is
   * identical across Sails via the shared {@code RepositoryConnection} API.
   */
  private enum Backend {
    MEMORY {
      @Override
      Repository create(final Path tempDir) {
        return new SailRepository(new MemoryStore());
      }
    },
    NATIVE {
      @Override
      Repository create(final Path tempDir) {
        return new SailRepository(new NativeStore(tempDir.toFile()));
      }
    };

    abstract Repository create(Path tempDir);
  }

  // -------------------------------------------------------------------------

  @Nested
  @DisplayName("GraphStoreRdf4j")
  class GraphStoreTests {

    private GraphStoreRdf4j store;

    @BeforeEach
    void setUp() {
      store = new GraphStoreRdf4j(repository);
    }

    @Test
    @DisplayName("add increases count in named graph")
    void add_singleTriple_countIsOne() {
      // given
      final Graph graph = singleTripleGraph();

      // when
      store.add(GRAPH_1, graph);

      // then
      assertThat(store.count(GRAPH_1)).isEqualTo(1L);
    }

    @Test
    @DisplayName("add returns the net number of triples inserted")
    void add_singleTriple_returnsOne() {
      // when / then
      assertThat(store.add(GRAPH_1, singleTripleGraph())).isEqualTo(1L);
    }

    @Test
    @DisplayName("add returns 0 when all triples are already present (idempotent)")
    void add_duplicate_returnsZero() {
      // given
      store.add(GRAPH_1, singleTripleGraph());

      // when / then
      assertThat(store.add(GRAPH_1, singleTripleGraph())).isEqualTo(0L);
    }

    @Test
    @DisplayName("remove returns the net number of triples removed")
    void remove_existingTriple_returnsOne() {
      // given
      store.add(GRAPH_1, singleTripleGraph());

      // when / then
      assertThat(store.remove(GRAPH_1, singleTripleGraph())).isEqualTo(1L);
    }

    @Test
    @DisplayName("remove returns 0 when no triple was present")
    void remove_absentTriple_returnsZero() {
      // when / then
      assertThat(store.remove(GRAPH_1, singleTripleGraph())).isEqualTo(0L);
    }

    @Test
    @DisplayName("a snapshot finds, deduplicates and removes its own triples (issue #152 R1-1)")
    void snapshot_graphFindsItsOwnTriples() {
      // given
      store.add(GRAPH_1, singleTripleGraph());
      final Triple triple = rdf.createTriple(SUBJECT, PREDICATE, OBJECT);

      // when
      final Graph snapshot = (Graph) store.snapshot(GRAPH_1);

      // then
      assertThat(snapshot.contains(triple)).isTrue();
      snapshot.add(triple);
      assertThat(snapshot.size()).isEqualTo(1L);
      snapshot.remove(triple);
      assertThat(snapshot.isEmpty()).isTrue();
    }

    @Test
    @DisplayName("snapshot returns the added triples")
    void snapshot_afterAdd_returnsTriples() {
      // given
      store.add(GRAPH_1, singleTripleGraph());

      // when
      final ReadableGraph snapshot = store.snapshot(GRAPH_1);

      // then
      assertThat(snapshot.size()).isEqualTo(1L);
    }

    @Test
    @SuppressWarnings("removal")
    @DisplayName("the deprecated export(IRI) returns the same graph as snapshot(IRI)")
    void deprecatedExport_returnsSameGraphAsSnapshot() {
      // given
      store.add(GRAPH_1, singleTripleGraph());

      // when
      final ReadableGraph viaExport = store.export(GRAPH_1);
      final ReadableGraph viaSnapshot = store.snapshot(GRAPH_1);

      // then
      assertThat(viaExport.stream().toList()).containsExactlyInAnyOrderElementsOf(viaSnapshot.stream().toList());
      assertThat(viaExport.size()).isEqualTo(1L);
    }

    @Test
    @DisplayName("remove deletes the specified triples")
    void remove_afterAdd_triplesAreGone() {
      // given
      final Graph graph = singleTripleGraph();
      store.add(GRAPH_1, graph);

      // when
      store.remove(GRAPH_1, graph);

      // then
      assertThat(store.count(GRAPH_1)).isEqualTo(0L);
    }

    @Test
    @DisplayName("clear empties the named graph")
    void clear_afterAdd_graphIsEmpty() {
      // given
      store.add(GRAPH_1, singleTripleGraph());

      // when
      store.clear(GRAPH_1);

      // then
      assertThat(store.count(GRAPH_1)).isEqualTo(0L);
    }

    @Test
    @DisplayName("count() returns total across all named graphs")
    void count_acrossMultipleGraphs_returnsTotal() {
      // given
      store.add(GRAPH_1, singleTripleGraph());
      store.add(GRAPH_2, singleTripleGraph());

      // when / then
      assertThat(store.count()).isEqualTo(2L);
    }

    @Test
    @DisplayName("count per graph is isolated from other graphs")
    void count_perGraph_isIsolated() {
      // given
      store.add(GRAPH_1, singleTripleGraph());

      // when / then
      assertThat(store.count(GRAPH_1)).isEqualTo(1L);
      assertThat(store.count(GRAPH_2)).isEqualTo(0L);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("backendInterruptions")
    @DisplayName("add rolls back a half-applied batch when the backend fails on a later triple, with an Error as well"
        + " as with an exception (issue #68)")
    void add_backendFailsPartwayThrough_rollsBackHalfAppliedBatch(final Throwable failure) {
      // given
      final InterruptedBatch backend = new InterruptedBatch(repository, failure);

      // when, then — the first triple reached the backend, the second did not
      assertThatThrownBy(() -> new GraphStoreRdf4j(backend).add(GRAPH_1, twoTriples()))
          .satisfies(thrown -> assertThat(Stream.of(thrown, thrown.getCause())).contains(failure));
      assertThat(backend.calls).containsExactly("add", "add", "rollback", "close");
      assertThat(store.count(GRAPH_1)).isZero();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("backendInterruptions")
    @DisplayName("remove rolls back a half-applied batch when the backend fails on a later triple")
    void remove_backendFailsPartwayThrough_rollsBackHalfAppliedBatch(final Throwable failure) {
      // given
      store.add(GRAPH_1, twoTriples());
      final InterruptedBatch backend = new InterruptedBatch(repository, failure);

      // when, then
      assertThatThrownBy(() -> new GraphStoreRdf4j(backend).remove(GRAPH_1, twoTriples()))
          .satisfies(thrown -> assertThat(Stream.of(thrown, thrown.getCause())).contains(failure));
      assertThat(backend.calls).containsExactly("remove", "remove", "rollback", "close");
      assertThat(store.count(GRAPH_1)).isEqualTo(2L);
    }

    static Stream<Throwable> backendInterruptions() {
      return Stream.of(new RepositoryException("disk full"), new StackOverflowError("deliberate failure"));
    }

    private Graph twoTriples() {
      final Graph graph = singleTripleGraph();
      graph.add(rdf.createTriple(SUBJECT, PREDICATE, rdf.createLiteral("second")));
      return graph;
    }

    /**
     * Carries out the first mutation of a batch and fails the second. Records the calls that
     * matter for the rollback: closing an RDF4J connection rolls an open transaction back too, so
     * the state of the store alone does not show who did it.
     */
    private static final class InterruptedBatch extends RepositoryWrapper {

      private final List<String> calls = new ArrayList<>();
      private final Throwable failure;

      InterruptedBatch(final Repository delegate, final Throwable failure) {
        super(delegate);
        this.failure = failure;
      }

      private void mutate(final String name, final Runnable mutation) {
        calls.add(name);
        if (calls.size() == 1) {
          mutation.run();
        } else if (failure instanceof Error error) {
          throw error;
        } else {
          throw (RuntimeException) failure;
        }
      }

      @Override
      public RepositoryConnection getConnection() {
        final RepositoryConnection target = super.getConnection();
        return new RepositoryConnectionWrapper(this, target) {
          @Override
          public void add(final Resource s, final org.eclipse.rdf4j.model.IRI p, final org.eclipse.rdf4j.model.Value o,
              final Resource... contexts) {
            mutate("add", () -> target.add(s, p, o, contexts));
          }

          @Override
          public void remove(final Resource s, final org.eclipse.rdf4j.model.IRI p,
              final org.eclipse.rdf4j.model.Value o, final Resource... contexts) {
            mutate("remove", () -> target.remove(s, p, o, contexts));
          }

          @Override
          public void rollback() {
            calls.add("rollback");
            super.rollback();
          }

          @Override
          public void close() {
            calls.add("close");
            super.close();
          }
        };
      }
    }

    @Test
    @DisplayName("count over the whole store includes the default graph, which no named-graph count reaches")
    void count_includesTheDefaultGraph() {
      // given — an update without a GRAPH clause lands in the default graph
      store.add(GRAPH_1, singleTripleGraph());
      new SparqlUpdateRdf4j(repository).update("INSERT DATA { <" + SUBJECT.getIRIString() + "> <"
          + PREDICATE.getIRIString() + "> \"in the default graph\" }");

      // when, then
      assertThat(store.count()).isEqualTo(2L);
      assertThat(store.count(GRAPH_1)).isEqualTo(1L);
    }

    @Test
    @DisplayName("add with a null named graph fails with a clear NullPointerException, not a bare"
        + " NPE out of Object#getClass three frames deep (issue #85)")
    void add_withNullNamedGraph_throwsNullPointerExceptionWithMessage() {
      // when, then — the failure must name the violated precondition rather than surface as an
      // unqualified NullPointerException out of iri.getIRIString() on RDF4JConverters#toRDF4JIRI.
      assertThatThrownBy(() -> store.add(null, singleTripleGraph())).isInstanceOf(NullPointerException.class)
          .hasMessage("iri must not be null");
    }
  }

  // -------------------------------------------------------------------------

  @Nested
  @DisplayName("SparqlUpdateRdf4j")
  class SparqlUpdateTests {

    private SparqlUpdateRdf4j sparqlUpdate;
    private SparqlQueryRdf4j sparqlQuery;

    @BeforeEach
    void setUp() {
      sparqlUpdate = new SparqlUpdateRdf4j(repository);
      sparqlQuery = new SparqlQueryRdf4j(repository);
    }

    @ParameterizedTest
    @ValueSource(strings = {"DELETE DATA { %s }", "DELETE WHERE { %s }", "DELETE { %1$s } WHERE { %1$s }",
        "DELETE { %1$s } INSERT { GRAPH <https://example.org/graph/other> { %1$s } } WHERE { %1$s }"})
    @DisplayName("a delete without a GRAPH clause removes the triple from every named graph and the default graph")
    void update_graphLessDelete_removesFromEveryGraph(final String template) {
      // given
      final String triple = "<" + SUBJECT.getIRIString() + "> <" + PREDICATE.getIRIString() + "> <"
          + OBJECT.getIRIString() + ">";
      final GraphStoreRdf4j store = new GraphStoreRdf4j(repository);
      store.add(GRAPH_1, singleTripleGraph());
      store.add(GRAPH_2, singleTripleGraph());
      store.add(GRAPH_2, valueTriple("unrelated"));
      sparqlUpdate.update("INSERT DATA { " + triple + " }");

      // when
      sparqlUpdate.update(template.formatted(triple));

      // then — only the triple that did not match is left, and what the last template inserted
      assertThat(store.count(GRAPH_1)).isZero();
      assertThat(store.count(GRAPH_2)).isEqualTo(1L);
      final long inserted = store.count(RDF4JIRI.of("https://example.org/graph/other"));
      assertThat(store.count()).isEqualTo(1L + inserted);
    }

    @Test
    @DisplayName("INSERT DATA makes triple visible")
    void update_insertData_tripleIsVisible() {
      // given
      final String insert = "INSERT DATA { GRAPH <" + GRAPH_1.getIRIString() + "> { <" + SUBJECT.getIRIString() + "> <"
          + PREDICATE.getIRIString() + "> <" + OBJECT.getIRIString() + "> } }";
      final String ask = "ASK { GRAPH <" + GRAPH_1.getIRIString() + "> { <" + SUBJECT.getIRIString() + "> <"
          + PREDICATE.getIRIString() + "> <" + OBJECT.getIRIString() + "> } }";

      // when
      sparqlUpdate.update(insert);

      // then
      assertThat(sparqlQuery.ask(ask)).isTrue();
    }

    @Test
    @DisplayName("DELETE DATA removes the triple")
    void update_deleteData_tripleIsGone() {
      // given
      final String graphIRI = GRAPH_1.getIRIString();
      final String triple = " <" + SUBJECT.getIRIString() + "> <" + PREDICATE.getIRIString() + "> <"
          + OBJECT.getIRIString() + "> ";
      sparqlUpdate.update("INSERT DATA { GRAPH <" + graphIRI + "> {" + triple + "} }");

      // when
      sparqlUpdate.update("DELETE DATA { GRAPH <" + graphIRI + "> {" + triple + "} }");

      // then
      assertThat(sparqlQuery.ask("ASK { GRAPH <" + graphIRI + "> { ?s ?p ?o } }")).isFalse();
    }

    @Test
    @DisplayName("update — malformed SPARQL fails with the neutral MalformedSparqlException, not a backend type")
    void update_malformedSparql_throwsNeutralException() {
      // given — a syntactically broken update. The ports document this as a parse failure; the
      // backend's MalformedQueryException must not leak, and the type must not be the
      // IllegalArgumentException the Javadoc used to (wrongly) name — see issue #31.
      assertThatThrownBy(() -> sparqlUpdate.update("INSERT DATA { this is not sparql"))
          .isInstanceOf(MalformedSparqlException.class)
          .isNotInstanceOf(IllegalArgumentException.class)
          .hasCauseInstanceOf(MalformedQueryException.class);
    }

    @Test
    @DisplayName("update with bindings — pre-bound variables are substituted before the insert runs")
    void update_withBindings_insertsBoundValues() {
      // given — INSERT DATA cannot carry variables at all (SPARQL 1.1 requires ground triples
      // there), so the bindings overload is exercised via the WHERE {} idiom: one empty solution,
      // filled in entirely from the bindings map, not from the query string.
      final Map<String, RDFTerm> bindings = Map.of("g", GRAPH_1, "s", SUBJECT, "p", PREDICATE, "o", OBJECT);

      // when
      sparqlUpdate.update("INSERT { GRAPH ?g { ?s ?p ?o } } WHERE {}", bindings);

      // then
      assertThat(sparqlQuery.ask("ASK { GRAPH <" + GRAPH_1.getIRIString() + "> { <" + SUBJECT.getIRIString() + "> <"
          + PREDICATE.getIRIString() + "> <" + OBJECT.getIRIString() + "> } }")).isTrue();
    }

    @Test
    @DisplayName("update with bindings — a literal value containing SPARQL-breaking syntax is stored"
        + " verbatim, not interpreted as part of the query")
    void update_withBindings_literalValueIsNotInterpretedAsSparql() {
      // given — this is the injection scenario issue #38 exists to close: a value that, if
      // concatenated into the query string instead of bound, would close the current block and
      // append a second, attacker-controlled operation. Binding it must insert exactly the one
      // triple the query describes, with the literal's lexical form intact.
      final String payload = "} } ; INSERT { GRAPH <" + GRAPH_1.getIRIString() + "> { <" + SUBJECT.getIRIString()
          + "> <" + PREDICATE.getIRIString() + "> \"injected\" } } WHERE {} #";

      // when
      sparqlUpdate.update("INSERT { GRAPH ?g { ?s ?p ?o } } WHERE {}",
          Map.of("g", GRAPH_1, "s", SUBJECT, "p", PREDICATE, "o", rdf.createLiteral(payload)));

      // then — exactly one triple exists, and its object is the payload string, not two triples
      // (one legitimate, one injected)
      final List<BindingSet> rows = sparqlQuery
          .select("SELECT ?o WHERE { GRAPH <" + GRAPH_1.getIRIString() + "> { ?s ?p ?o } }")
          .toList();
      assertThat(rows).hasSize(1);
      assertThat(rows.get(0).getValue("o"))
          .hasValueSatisfying(term -> assertThat(((Literal) term).getLexicalForm()).isEqualTo(payload));
      assertThat(sparqlQuery.ask("ASK { GRAPH <" + GRAPH_1.getIRIString() + "> { ?s ?p \"injected\" } }")).isFalse();
    }

    @Test
    @DisplayName("update with bindings — malformed SPARQL fails with the neutral MalformedSparqlException")
    void update_withBindingsMalformedSparql_throwsNeutralException() {
      assertThatThrownBy(() -> sparqlUpdate.update("INSERT DATA { this is not sparql", Map.of("s", SUBJECT)))
          .isInstanceOf(MalformedSparqlException.class)
          .isNotInstanceOf(IllegalArgumentException.class)
          .hasCauseInstanceOf(MalformedQueryException.class);
    }

    @Test
    @DisplayName("update — a failure while executing well-formed SPARQL surfaces as the neutral"
        + " SparqlEvaluationException, not UpdateExecutionException")
    void update_executionFails_throwsNeutralEvaluationException() {
      // given — the update parses; it is the execution that fails (issue #86)
      sparqlUpdate.update("INSERT DATA { GRAPH <" + GRAPH_1.getIRIString() + "> { <" + SUBJECT.getIRIString() + "> <"
          + PREDICATE.getIRIString() + "> <" + OBJECT.getIRIString() + "> } }");

      // when / then
      assertThatThrownBy(() -> sparqlUpdate.update(CREATE_EXISTING_GRAPH)).isInstanceOf(SparqlEvaluationException.class)
          .isNotInstanceOf(MalformedSparqlException.class)
          .hasCauseInstanceOf(UpdateExecutionException.class);
    }

    @Test
    @DisplayName("update with bindings — a failure while executing surfaces as the neutral SparqlEvaluationException")
    void update_withBindingsExecutionFails_throwsNeutralEvaluationException() {
      // given
      sparqlUpdate.update("INSERT DATA { GRAPH <" + GRAPH_1.getIRIString() + "> { <" + SUBJECT.getIRIString() + "> <"
          + PREDICATE.getIRIString() + "> <" + OBJECT.getIRIString() + "> } }");

      // when / then
      assertThatThrownBy(() -> sparqlUpdate.update(CREATE_EXISTING_GRAPH, Map.of("s", SUBJECT)))
          .isInstanceOf(SparqlEvaluationException.class)
          .hasCauseInstanceOf(UpdateExecutionException.class);
    }
  }

  // -------------------------------------------------------------------------

  @Nested
  @DisplayName("SparqlQueryRdf4j")
  class SparqlQueryTests {

    private SparqlUpdateRdf4j sparqlUpdate;
    private SparqlQueryRdf4j sparqlQuery;

    @BeforeEach
    void setUp() {
      sparqlUpdate = new SparqlUpdateRdf4j(repository);
      sparqlQuery = new SparqlQueryRdf4j(repository);
    }

    private void insertSingleTriple() {
      sparqlUpdate.update("INSERT DATA { GRAPH <" + GRAPH_1.getIRIString() + "> { <" + SUBJECT.getIRIString() + "> <"
          + PREDICATE.getIRIString() + "> <" + OBJECT.getIRIString() + "> } }");
    }

    @Test
    @DisplayName("ask returns true when the pattern matches")
    void ask_match_returnsTrue() {
      // given
      insertSingleTriple();

      // when / then
      assertThat(sparqlQuery.ask("ASK { GRAPH <" + GRAPH_1.getIRIString() + "> { ?s ?p ?o } }")).isTrue();
    }

    @Test
    @DisplayName("ask returns false when the pattern has no match")
    void ask_noMatch_returnsFalse() {
      // when / then
      assertThat(sparqlQuery.ask("ASK { GRAPH <" + GRAPH_1.getIRIString() + "> { ?s ?p ?o } }")).isFalse();
    }

    @Test
    @DisplayName("select returns one binding set per matching row")
    void select_matchingPattern_returnsRows() {
      // given
      insertSingleTriple();

      // when
      final List<BindingSet> results = sparqlQuery.select("SELECT ?s WHERE { GRAPH <" + GRAPH_1.getIRIString()
          + "> { ?s <" + PREDICATE.getIRIString() + "> <" + OBJECT.getIRIString() + "> } }").toList();

      // then
      assertThat(results).hasSize(1);
      assertThat(results.get(0).getValue("s"))
          .hasValueSatisfying(term -> assertThat(((IRI) term).getIRIString()).isEqualTo(SUBJECT.getIRIString()));
    }

    @Test
    @DisplayName("select stream is consumable after the call returns")
    void select_streamMaterialised_consumableAfterReturn() {
      // given
      insertSingleTriple();

      // when
      final Stream<BindingSet> stream = sparqlQuery
          .select("SELECT ?s WHERE { GRAPH <" + GRAPH_1.getIRIString() + "> { ?s ?p ?o } }");

      // then — connection already closed, stream still consumable
      assertThat(stream.toList()).hasSize(1);
    }

    @Test
    @DisplayName("construct returns a graph with the matching triples")
    void construct_matchingPattern_returnsGraph() {
      // given
      insertSingleTriple();

      // when
      final ReadableGraph constructed = sparqlQuery
          .construct("CONSTRUCT { ?s ?p ?o } WHERE { GRAPH <" + GRAPH_1.getIRIString() + "> { ?s ?p ?o } }");

      // then
      assertThat(constructed.size()).isEqualTo(1L);
    }

    @Test
    @DisplayName("select — malformed SPARQL fails with the neutral MalformedSparqlException")
    void select_malformedSparql_throwsNeutralException() {
      assertThatThrownBy(() -> sparqlQuery.select("SELECT ?s WHERE {{{").toList())
          .isInstanceOf(MalformedSparqlException.class)
          .isNotInstanceOf(IllegalArgumentException.class)
          .hasCauseInstanceOf(MalformedQueryException.class);
    }

    @Test
    @DisplayName("construct — malformed SPARQL fails with the neutral MalformedSparqlException")
    void construct_malformedSparql_throwsNeutralException() {
      assertThatThrownBy(() -> sparqlQuery.construct("CONSTRUCT WHERE not valid"))
          .isInstanceOf(MalformedSparqlException.class)
          .isNotInstanceOf(IllegalArgumentException.class)
          .hasCauseInstanceOf(MalformedQueryException.class);
    }

    @Test
    @DisplayName("ask — malformed SPARQL fails with the neutral MalformedSparqlException")
    void ask_malformedSparql_throwsNeutralException() {
      assertThatThrownBy(() -> sparqlQuery.ask("ASK { this is not sparql")).isInstanceOf(MalformedSparqlException.class)
          .isNotInstanceOf(IllegalArgumentException.class)
          .hasCauseInstanceOf(MalformedQueryException.class);
    }

    @Test
    @DisplayName("select with bindings — bound subject narrows the result to the matching row")
    void select_withBindings_narrowsToMatchingRow() {
      // given
      insertSingleTriple();
      sparqlUpdate.update("INSERT DATA { GRAPH <" + GRAPH_1.getIRIString() + "> { <https://example.org/other> <"
          + PREDICATE.getIRIString() + "> <" + OBJECT.getIRIString() + "> } }");

      // when
      final List<BindingSet> results = sparqlQuery
          .select(
              "SELECT ?o WHERE { GRAPH <" + GRAPH_1.getIRIString() + "> { ?s <" + PREDICATE.getIRIString() + "> ?o } }",
              Map.of("s", SUBJECT))
          .toList();

      // then — the store has two matching triples for the un-bound pattern; the bound ?s narrows
      // to exactly the one belonging to SUBJECT
      assertThat(results).hasSize(1);
      assertThat(results.get(0).getValue("o"))
          .hasValueSatisfying(term -> assertThat(((IRI) term).getIRIString()).isEqualTo(OBJECT.getIRIString()));
    }

    @Test
    @DisplayName("select with bindings — a literal value containing a quote is matched exactly, not"
        + " parsed as SPARQL syntax")
    void select_withBindings_literalWithQuoteIsMatchedVerbatim() {
      // given — a label value with an embedded quote and newline, inserted via a bound update (so
      // no hand-escaping is needed on either side of this test). Concatenated into a query string
      // unescaped, a value like this breaks the query; bound, it must just work.
      final String value = "a \"quoted\" value\nwith a newline";
      sparqlUpdate.update("INSERT { GRAPH ?g { ?s ?p ?o } } WHERE {}",
          Map.of("g", GRAPH_1, "s", SUBJECT, "p", PREDICATE, "o", rdf.createLiteral(value)));

      // when
      final boolean found = sparqlQuery.ask("ASK { GRAPH <" + GRAPH_1.getIRIString() + "> { <" + SUBJECT.getIRIString()
          + "> <" + PREDICATE.getIRIString() + "> ?o } }", Map.of("o", rdf.createLiteral(value)));

      // then
      assertThat(found).isTrue();
    }

    @Test
    @DisplayName("construct with bindings — bound subject narrows the constructed graph")
    void construct_withBindings_narrowsGraph() {
      // given
      insertSingleTriple();

      // when
      final ReadableGraph constructed = sparqlQuery.construct(
          "CONSTRUCT { ?s ?p ?o } WHERE { GRAPH <" + GRAPH_1.getIRIString() + "> { ?s ?p ?o } }", Map.of("s", SUBJECT));

      // then
      assertThat(constructed.size()).isEqualTo(1L);
    }

    @Test
    @DisplayName("ask with bindings — bound pattern with no match returns false")
    void ask_withBindings_noMatch_returnsFalse() {
      // given
      insertSingleTriple();

      // when / then
      assertThat(sparqlQuery.ask("ASK { GRAPH <" + GRAPH_1.getIRIString() + "> { ?s ?p ?o } }",
          Map.of("s", RDF4JIRI.of("https://example.org/unrelated")))).isFalse();
    }

    @Test
    @DisplayName("select — a failure while evaluating well-formed SPARQL surfaces as the neutral"
        + " SparqlEvaluationException, not QueryEvaluationException")
    void select_evaluationFails_throwsNeutralEvaluationException() {
      // given — the query parses; it is the evaluation that fails (issue #86)
      assertThatThrownBy(() -> sparqlQuery.select("SELECT * WHERE { " + UNREACHABLE_SERVICE_PATTERN + " }").toList())
          .isInstanceOf(SparqlEvaluationException.class)
          .isNotInstanceOf(MalformedSparqlException.class)
          .hasCauseInstanceOf(QueryEvaluationException.class);
    }

    @Test
    @DisplayName("select — a foreign RuntimeException from the backend surfaces as the neutral"
        + " SparqlEvaluationException, not the backend type")
    void select_whenAForeignRuntimeExceptionEscapesTheBackend_throwsNeutralEvaluationException() {
      // given — a sail (e.g. an inferencer or federation) that signals via a plain RuntimeException
      // rather than an RDF4JException; SailRepositoryConnection passes such a type on unwrapped, so
      // catching RDF4JException alone would let it through (the gap #99 found in DatasetExportRdf4j)
      final Repository foreignFailure = new RepositoryWrapper(repository) {
        @Override
        public RepositoryConnection getConnection() {
          return new RepositoryConnectionWrapper(this, super.getConnection()) {
            @Override
            public org.eclipse.rdf4j.query.TupleQuery prepareTupleQuery(final org.eclipse.rdf4j.query.QueryLanguage ql,
                final String query) {
              throw new RuntimeException("unwrapped sail failure");
            }
          };
        }
      };

      // when / then
      assertThatThrownBy(() -> new SparqlQueryRdf4j(foreignFailure).select("SELECT * WHERE { ?s ?p ?o }"))
          .isInstanceOf(SparqlEvaluationException.class)
          .hasRootCauseMessage("unwrapped sail failure");
    }

    @Test
    @DisplayName("select with bindings — a failure while evaluating surfaces as the neutral SparqlEvaluationException")
    void select_withBindingsEvaluationFails_throwsNeutralEvaluationException() {
      assertThatThrownBy(
          () -> sparqlQuery.select("SELECT * WHERE { " + UNREACHABLE_SERVICE_PATTERN + " }", Map.of("p", PREDICATE))
              .toList())
          .isInstanceOf(SparqlEvaluationException.class)
          .hasCauseInstanceOf(QueryEvaluationException.class);
    }

    @Test
    @DisplayName("construct — a failure while evaluating surfaces as the neutral SparqlEvaluationException")
    void construct_evaluationFails_throwsNeutralEvaluationException() {
      assertThatThrownBy(
          () -> sparqlQuery.construct("CONSTRUCT { ?s ?p ?o } WHERE { " + UNREACHABLE_SERVICE_PATTERN + " }"))
          .isInstanceOf(SparqlEvaluationException.class)
          .hasCauseInstanceOf(QueryEvaluationException.class);
    }

    @Test
    @DisplayName("ask — a failure while evaluating surfaces as the neutral SparqlEvaluationException")
    void ask_evaluationFails_throwsNeutralEvaluationException() {
      assertThatThrownBy(() -> sparqlQuery.ask("ASK { " + UNREACHABLE_SERVICE_PATTERN + " }"))
          .isInstanceOf(SparqlEvaluationException.class)
          .hasCauseInstanceOf(QueryEvaluationException.class);
    }

    @Test
    @DisplayName("select with bindings — malformed SPARQL fails with the neutral MalformedSparqlException")
    void select_withBindingsMalformedSparql_throwsNeutralException() {
      assertThatThrownBy(() -> sparqlQuery.select("SELECT ?s WHERE {{{", Map.of("s", SUBJECT)).toList())
          .isInstanceOf(MalformedSparqlException.class)
          .isNotInstanceOf(IllegalArgumentException.class)
          .hasCauseInstanceOf(MalformedQueryException.class);
    }

    @Test
    @DisplayName("select with bindings — a null-valued binding fails with a clear NullPointerException,"
        + " not a bare NPE three frames deep out of Object#getClass (issue #73)")
    void select_withNullValuedBinding_throwsNullPointerExceptionWithMessage() {
      // given — a caller error: the bindings map itself is non-null, but one of its entries maps
      // to a null value instead of a bound RDFTerm.
      final Map<String, RDFTerm> bindings = Collections.singletonMap("s", null);

      // when, then — the failure must name the violated precondition rather than surface as an
      // unqualified NullPointerException out of term.getClass() on RDF4JConverters' unsupported-type
      // fallback.
      assertThatThrownBy(() -> sparqlQuery.select("SELECT * WHERE {}", bindings).toList())
          .isInstanceOf(NullPointerException.class)
          .hasMessage("bindings must not hold a null value, but ?s is null");
    }
  }

  // -------------------------------------------------------------------------

  @Nested
  @DisplayName("DatasetExportRdf4j")
  class DatasetExportTests {

    private DatasetExportRdf4j export;
    private GraphStoreRdf4j store;

    @BeforeEach
    void setUp() {
      export = new DatasetExportRdf4j(repository);
      store = new GraphStoreRdf4j(repository);
    }

    /**
     * Parses back what the exporter wrote. Asserting on the parsed statements rather than on the
     * raw bytes is deliberate: an RDF4J export hands the writer every namespace declaration the
     * repository knows, so even a dump with no statements is not an empty byte array.
     */
    private Model parse(final ByteArrayOutputStream out, final RDFFormat format) throws IOException {
      return Rio.parse(new ByteArrayInputStream(out.toByteArray()), "", format);
    }

    @Test
    @DisplayName("whole dataset in TriG carries every named graph and its graph name")
    void exportDataset_asTriG_keepsGraphNames() throws IOException {
      // given
      store.add(GRAPH_1, singleTripleGraph());
      store.add(GRAPH_2, valueTriple("value-2"));
      final ByteArrayOutputStream out = new ByteArrayOutputStream();

      // when
      export.export(out, RdfFormat.TRIG);

      // then
      final Model parsed = parse(out, RDFFormat.TRIG);
      assertThat(parsed).hasSize(2);
      assertThat(parsed.contexts()).extracting(Resource::stringValue)
          .containsExactlyInAnyOrder(GRAPH_1.getIRIString(), GRAPH_2.getIRIString());
    }

    @Test
    @DisplayName("whole dataset in N-Quads carries every named graph and its graph name")
    void exportDataset_asNQuads_keepsGraphNames() throws IOException {
      // given
      store.add(GRAPH_1, singleTripleGraph());
      store.add(GRAPH_2, valueTriple("value-2"));
      final ByteArrayOutputStream out = new ByteArrayOutputStream();

      // when
      export.export(out, RdfFormat.NQUADS);

      // then
      final Model parsed = parse(out, RDFFormat.NQUADS);
      assertThat(parsed).hasSize(2);
      assertThat(parsed.contexts()).extracting(Resource::stringValue)
          .containsExactlyInAnyOrder(GRAPH_1.getIRIString(), GRAPH_2.getIRIString());
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = RdfFormat.class, names = {"TURTLE", "NTRIPLES"})
    @DisplayName("whole dataset in a triple-only format is refused before anything is written")
    void exportDataset_asTripleOnlyFormat_isRejected(final RdfFormat format) {
      // given — two named graphs a triple-only document could only flatten into one
      store.add(GRAPH_1, singleTripleGraph());
      store.add(GRAPH_2, valueTriple("value-2"));
      final ByteArrayOutputStream out = new ByteArrayOutputStream();

      // when / then — the guard rejects the format rather than silently losing the graph names,
      // and the caller's stream is left untouched
      assertThatThrownBy(() -> export.export(out, format)).isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining(format.name());
      assertThat(out.size()).isZero();
    }

    @Test
    @DisplayName("empty dataset yields a document with no statements")
    void exportDataset_whenEmpty_writesNoStatements() throws IOException {
      // given — nothing added
      final ByteArrayOutputStream out = new ByteArrayOutputStream();

      // when
      export.export(out, RdfFormat.TRIG);

      // then
      assertThat(parse(out, RDFFormat.TRIG)).isEmpty();
    }

    @Test
    @DisplayName("single named graph in Turtle contains that graph's triples only")
    void exportNamedGraph_asTurtle_containsOnlyThatGraph() throws IOException {
      // given
      store.add(GRAPH_1, singleTripleGraph());
      store.add(GRAPH_2, valueTriple("value-2"));
      final ByteArrayOutputStream out = new ByteArrayOutputStream();

      // when
      export.export(out, RdfFormat.TURTLE, GRAPH_1);

      // then — one triple, and Turtle carries no graph name for it
      final Model parsed = parse(out, RDFFormat.TURTLE);
      assertThat(parsed).hasSize(1);
      assertThat(parsed.contexts()).containsExactly((Resource) null);
      assertThat(parsed.iterator().next().getObject().stringValue()).isEqualTo(OBJECT.getIRIString());
    }

    @Test
    @DisplayName("single named graph in N-Triples contains that graph's triples only")
    void exportNamedGraph_asNTriples_containsOnlyThatGraph() throws IOException {
      // given
      store.add(GRAPH_1, singleTripleGraph());
      store.add(GRAPH_2, valueTriple("value-2"));
      final ByteArrayOutputStream out = new ByteArrayOutputStream();

      // when
      export.export(out, RdfFormat.NTRIPLES, GRAPH_2);

      // then
      final Model parsed = parse(out, RDFFormat.NTRIPLES);
      assertThat(parsed).hasSize(1);
      assertThat(parsed.iterator().next().getObject().stringValue()).isEqualTo("value-2");
    }

    @Test
    @DisplayName("single named graph in a quad-capable format keeps the graph name")
    void exportNamedGraph_asTriG_keepsTheGraphName() throws IOException {
      // given
      store.add(GRAPH_1, singleTripleGraph());
      final ByteArrayOutputStream out = new ByteArrayOutputStream();

      // when
      export.export(out, RdfFormat.TRIG, GRAPH_1);

      // then — the dump round-trips back into the same named graph
      assertThat(parse(out, RDFFormat.TRIG).contexts()).extracting(Resource::stringValue)
          .containsExactly(GRAPH_1.getIRIString());
    }

    @Test
    @DisplayName("named graph that does not exist yields a document with no statements,"
        + " mirroring GraphStore#snapshot(IRI)")
    void exportNamedGraph_whenGraphIsAbsent_writesNoStatements() throws IOException {
      // given — GRAPH_2 was never written to
      store.add(GRAPH_1, singleTripleGraph());
      final ByteArrayOutputStream out = new ByteArrayOutputStream();

      // when
      export.export(out, RdfFormat.TURTLE, GRAPH_2);

      // then
      assertThat(parse(out, RDFFormat.TURTLE)).isEmpty();
    }

    @Test
    @DisplayName("a Turtle dump carries the repository's namespace declarations as prefix lines")
    void exportDataset_asTurtle_carriesNamespaceDeclarations() {
      // given
      try (RepositoryConnection conn = repository.getConnection()) {
        conn.setNamespace("ex", "http://example.org/ns#");
      }
      store.add(GRAPH_1, singleTripleGraph());
      final ByteArrayOutputStream out = new ByteArrayOutputStream();

      // when
      export.export(out, RdfFormat.TURTLE, GRAPH_1);

      // then — checked on the raw bytes: parsing back would normalize the prefixes away
      assertThat(out.toString(StandardCharsets.UTF_8)).contains("@prefix ex: <http://example.org/ns#>");
    }

    @Test
    @DisplayName("namespace declarations travel along even when the export contains no statement")
    void exportDataset_asTriGWhenEmpty_stillCarriesNamespaceDeclarations() {
      // given
      try (RepositoryConnection conn = repository.getConnection()) {
        conn.setNamespace("ex", "http://example.org/ns#");
      }
      final ByteArrayOutputStream out = new ByteArrayOutputStream();

      // when
      export.export(out, RdfFormat.TRIG);

      // then
      assertThat(out.toString(StandardCharsets.UTF_8)).contains("@prefix ex: <http://example.org/ns#>");
    }

    @Test
    @DisplayName("single named graph in N-Quads keeps the graph name")
    void exportNamedGraph_asNQuads_keepsTheGraphName() throws IOException {
      // given
      store.add(GRAPH_1, singleTripleGraph());
      store.add(GRAPH_2, valueTriple("value-2"));
      final ByteArrayOutputStream out = new ByteArrayOutputStream();

      // when
      export.export(out, RdfFormat.NQUADS, GRAPH_1);

      // then — the dump round-trips back into the same named graph, and only that one
      final Model parsed = parse(out, RDFFormat.NQUADS);
      assertThat(parsed).hasSize(1);
      assertThat(parsed.contexts()).extracting(Resource::stringValue).containsExactly(GRAPH_1.getIRIString());
    }

    /**
     * Literals a Turtle document can abbreviate, in lexical forms the abbreviation would not keep,
     * next to the canonical form of the same value where the two could merge into one.
     */
    private Graph literalsWithNonCanonicalForms() {
      final Graph graph = rdf.createGraph();
      Stream.of(rdf.createLiteral("042", VocabXsd.INTEGER), rdf.createLiteral("42", VocabXsd.INTEGER),
          rdf.createLiteral("+7", VocabXsd.INTEGER), rdf.createLiteral("1.50", VocabXsd.DECIMAL),
          rdf.createLiteral("1.5", VocabXsd.DECIMAL), rdf.createLiteral("1e0", XSD_DOUBLE),
          rdf.createLiteral("1.0E0", XSD_DOUBLE), rdf.createLiteral("INF", XSD_DOUBLE),
          rdf.createLiteral("1", VocabXsd.BOOLEAN), rdf.createLiteral("true", VocabXsd.BOOLEAN),
          rdf.createLiteral("042"), rdf.createLiteral("line\n\"quoted\"\ttab\r\\"), rdf.createLiteral("042", "de-AT"))
          .forEach(literal -> graph.add(rdf.createTriple(SUBJECT, PREDICATE, literal)));
      return graph;
    }

    private void assertHoldsExactly(final Model parsed, final Graph stored) {
      assertThat(parsed.stream().map(st -> RDF4JValues.toTerm(st.getObject()).ntriplesString()).toList())
          .containsExactlyInAnyOrderElementsOf(stored.stream().map(t -> t.getObject().ntriplesString()).toList());
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(RdfFormat.class)
    @DisplayName("a single named graph read back holds the stored literals, lexical form and datatype unchanged")
    void exportNamedGraph_keepsTheLexicalFormOfLiterals(final RdfFormat format) throws IOException {
      // given
      final Graph stored = literalsWithNonCanonicalForms();
      store.add(GRAPH_1, stored);
      final ByteArrayOutputStream out = new ByteArrayOutputStream();

      // when
      export.export(out, format, GRAPH_1);

      // then
      assertHoldsExactly(parse(out, toRio(format)), stored);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = RdfFormat.class, names = {"TRIG", "NQUADS"})
    @DisplayName("a whole dataset read back holds the stored literals, lexical form and datatype unchanged")
    void exportDataset_keepsTheLexicalFormOfLiterals(final RdfFormat format) throws IOException {
      // given
      final Graph stored = literalsWithNonCanonicalForms();
      store.add(GRAPH_1, stored);
      final ByteArrayOutputStream out = new ByteArrayOutputStream();

      // when
      export.export(out, format);

      // then
      assertHoldsExactly(parse(out, toRio(format)), stored);
    }

    private RDFFormat toRio(final RdfFormat format) {
      return switch (format) {
      case TURTLE -> RDFFormat.TURTLE;
      case NTRIPLES -> RDFFormat.NTRIPLES;
      case TRIG -> RDFFormat.TRIG;
      case NQUADS -> RDFFormat.NQUADS;
      };
    }

    @Test
    @DisplayName("an export reads asserted statements only: a reasoning sail's derived statements stay out")
    void export_readsAssertedStatementsOnly() throws IOException {
      // given — a sail that, like an inferencer, adds a derived statement to every read that asks
      // for inferred ones; modelled by hand because an inferencer would be a new test dependency
      final SailRepository reasoning = new SailRepository(new SailWrapper(new MemoryStore()) {
        @Override
        public SailConnection getConnection() {
          return new SailConnectionWrapper(super.getConnection()) {
            @Override
            public CloseableIteration<? extends Statement> getStatements(final Resource subj,
                final org.eclipse.rdf4j.model.IRI pred, final Value obj, final boolean includeInferred,
                final Resource... contexts) {
              final CloseableIteration<? extends Statement> asserted = super.getStatements(subj, pred, obj,
                  includeInferred, contexts);
              if (!includeInferred) {
                return asserted;
              }
              final List<Statement> all = new ArrayList<>();
              try (asserted) {
                while (asserted.hasNext()) {
                  all.add(asserted.next());
                }
              }
              all.add(SimpleValueFactory.getInstance()
                  .createStatement(SimpleValueFactory.getInstance().createIRI("urn:derived:s"),
                      SimpleValueFactory.getInstance().createIRI("urn:derived:p"),
                      SimpleValueFactory.getInstance().createIRI("urn:derived:o")));
              return new CloseableIteratorIteration<>(all.iterator());
            }
          };
        }
      });
      reasoning.init();
      try {
        new GraphStoreRdf4j(reasoning).add(GRAPH_1, singleTripleGraph());
        try (RepositoryConnection conn = reasoning.getConnection()) {
          // the double does derive when asked, so the assertion below is not vacuous
          assertThat(conn.getStatements(null, null, null, true).stream().count()).isEqualTo(2L);
        }
        final ByteArrayOutputStream out = new ByteArrayOutputStream();

        // when
        new DatasetExportRdf4j(reasoning).export(out, RdfFormat.TRIG);

        // then
        assertThat(parse(out, RDFFormat.TRIG)).hasSize(1)
            .noneMatch(statement -> statement.getSubject().stringValue().startsWith("urn:derived:"));
      } finally {
        reasoning.shutDown();
      }
    }

    @ParameterizedTest
    @MethodSource("bothOverloads")
    @DisplayName("the caller's stream is flushed but not closed")
    void export_leavesTheCallersStreamOpen(final ExportCall call) {
      // given
      store.add(GRAPH_1, singleTripleGraph());
      final CloseTrackingOutputStream out = new CloseTrackingOutputStream();

      // when
      call.run(export, out);

      // then — everything the writer produced has reached the stream (no explicit flush by the
      // test), and closing it is left to whoever opened it
      assertThat(out.size()).isPositive();
      assertThat(out.closed).isFalse();
    }

    @ParameterizedTest
    @MethodSource("bothOverloads")
    @DisplayName("a failing sink surfaces as the neutral RdfExportException, not an RDF4J type")
    void export_whenTheStreamFails_throwsNeutralExportException(final ExportCall call) {
      // given
      store.add(GRAPH_1, singleTripleGraph());

      // when / then
      assertThatThrownBy(() -> call.run(export, new FailingOutputStream())).isInstanceOf(RdfExportException.class)
          .hasCauseInstanceOf(RDFHandlerException.class)
          .hasRootCauseInstanceOf(IOException.class);
    }

    @ParameterizedTest
    @MethodSource("bothOverloads")
    @DisplayName("a connection failure while reading surfaces as the neutral RdfExportException, not RepositoryException")
    void export_whenTheConnectionFails_throwsNeutralExportException(final ExportCall call) {
      // given — the read side of the connection, not the sink, fails this time
      final Repository failingExport = new RepositoryWrapper(repository) {
        @Override
        public RepositoryConnection getConnection() {
          return new RepositoryConnectionWrapper(this, super.getConnection()) {
            @Override
            public void export(final org.eclipse.rdf4j.rio.RDFHandler handler, final Resource... contexts) {
              throw new RepositoryException("connection failed mid-read");
            }
          };
        }
      };

      // when / then
      assertThatThrownBy(() -> call.run(new DatasetExportRdf4j(failingExport), new ByteArrayOutputStream()))
          .isInstanceOf(RdfExportException.class)
          .hasCauseInstanceOf(RepositoryException.class)
          .hasRootCauseMessage("connection failed mid-read");
    }

    @ParameterizedTest
    @MethodSource("bothOverloads")
    @DisplayName("no writer registered for the format surfaces as the neutral RdfExportException,"
        + " not UnsupportedRDFormatException")
    void export_whenNoWriterIsRegisteredForTheFormat_throwsNeutralExportException(final ExportCall call) {
      // given — simulates a consumer excluding a Rio writer factory (e.g. rdf4j-rio-trig), which
      // makes Rio.createWriter throw UnsupportedRDFormatException; that type extends
      // RuntimeException directly, not RDF4JException, so it used to slip past the old
      // RepositoryException | RDFHandlerException catch
      final Repository noWriterForFormat = new RepositoryWrapper(repository) {
        @Override
        public RepositoryConnection getConnection() {
          return new RepositoryConnectionWrapper(this, super.getConnection()) {
            @Override
            public void export(final org.eclipse.rdf4j.rio.RDFHandler handler, final Resource... contexts) {
              throw new UnsupportedRDFormatException("no factory for TRIG");
            }
          };
        }
      };

      // when / then
      assertThatThrownBy(() -> call.run(new DatasetExportRdf4j(noWriterForFormat), new ByteArrayOutputStream()))
          .isInstanceOf(RdfExportException.class)
          .hasCauseInstanceOf(UnsupportedRDFormatException.class)
          .hasRootCauseMessage("no factory for TRIG");
    }

    @ParameterizedTest
    @MethodSource("bothOverloads")
    @DisplayName("a foreign RuntimeException from the sail iteration surfaces as the neutral"
        + " RdfExportException, not the backend type")
    void export_whenAForeignRuntimeExceptionEscapesTheSail_throwsNeutralExportException(final ExportCall call) {
      // given — a sail (e.g. an inferencer or federation) that signals via a plain
      // RuntimeException rather than SailException; SailRepositoryConnection only wraps
      // SailException into RepositoryException, so anything else used to reach the caller
      // unwrapped
      final Repository foreignFailure = new RepositoryWrapper(repository) {
        @Override
        public RepositoryConnection getConnection() {
          return new RepositoryConnectionWrapper(this, super.getConnection()) {
            @Override
            public void export(final org.eclipse.rdf4j.rio.RDFHandler handler, final Resource... contexts) {
              throw new RuntimeException("unwrapped sail failure");
            }
          };
        }
      };

      // when / then
      assertThatThrownBy(() -> call.run(new DatasetExportRdf4j(foreignFailure), new ByteArrayOutputStream()))
          .isInstanceOf(RdfExportException.class)
          .hasCauseInstanceOf(RuntimeException.class)
          .hasRootCauseMessage("unwrapped sail failure");
    }

    @ParameterizedTest
    @MethodSource("nullableArguments")
    @DisplayName("null out or format fails with a NullPointerException naming the violated precondition,"
        + " on both overloads")
    void export_withNullStreamOrFormat_throwsNullPointerException(final NullCall call) {
      final ByteArrayOutputStream out = new ByteArrayOutputStream();

      assertThatThrownBy(() -> call.run(export, null, RdfFormat.TRIG)).isInstanceOf(NullPointerException.class)
          .hasMessage("out must not be null");
      assertThatThrownBy(() -> call.run(export, out, null)).isInstanceOf(NullPointerException.class)
          .hasMessage("format must not be null");
    }

    @Test
    @DisplayName("null named graph fails with a NullPointerException naming the violated precondition")
    void export_withNullNamedGraph_throwsNullPointerException() {
      assertThatThrownBy(() -> export.export(new ByteArrayOutputStream(), RdfFormat.TURTLE, null))
          .isInstanceOf(NullPointerException.class)
          .hasMessage("iri must not be null");
    }

    /** One call shape of the port, against a fixed format; the graph is {@code GRAPH_1} where one is taken. */
    @FunctionalInterface
    private interface ExportCall {
      void run(DatasetExportRdf4j export, OutputStream out);
    }

    /** One call shape of the port with the format left to the caller of the lambda. */
    @FunctionalInterface
    private interface NullCall {
      void run(DatasetExportRdf4j export, OutputStream out, RdfFormat format);
    }

    static Stream<Arguments> bothOverloads() {
      return Stream.of(
          Arguments.of(Named.of("export(out, format)", (ExportCall) (e, out) -> e.export(out, RdfFormat.TRIG))),
          Arguments.of(Named.of("export(out, format, namedGraph)",
              (ExportCall) (e, out) -> e.export(out, RdfFormat.TRIG, GRAPH_1))));
    }

    static Stream<Arguments> nullableArguments() {
      return Stream.of(
          Arguments.of(Named.of("export(out, format)", (NullCall) (e, out, format) -> e.export(out, format))),
          Arguments.of(Named.of("export(out, format, namedGraph)",
              (NullCall) (e, out, format) -> e.export(out, format, GRAPH_1))));
    }
  }

  /** An {@link OutputStream} that records whether anyone closed it. */
  private static final class CloseTrackingOutputStream extends ByteArrayOutputStream {

    private boolean closed;

    @Override
    public void close() throws IOException {
      closed = true;
      super.close();
    }
  }

  /** An {@link OutputStream} that refuses every write, standing in for a broken sink. */
  private static final class FailingOutputStream extends OutputStream {

    @Override
    public void write(final int b) throws IOException {
      throw new IOException("sink is gone");
    }
  }

  // -------------------------------------------------------------------------

  @Nested
  @DisplayName("DatasetTransactorRdf4j")
  class DatasetTransactorTests {

    private DatasetTransactorRdf4j transactor;
    private GraphStoreRdf4j store;

    @BeforeEach
    void setUp() {
      transactor = new DatasetTransactorRdf4j(repository);
      store = new GraphStoreRdf4j(repository);
    }

    @Test
    @DisplayName("a snapshot taken inside a transaction finds, deduplicates and removes its own triples"
        + " (issue #152 R1-1)")
    void txSnapshot_graphFindsItsOwnTriples() {
      // given
      store.add(GRAPH_1, singleTripleGraph());
      final Triple triple = rdf.createTriple(SUBJECT, PREDICATE, OBJECT);

      // when
      final Graph snapshot = transactor.inTransaction(tx -> (Graph) tx.snapshot(GRAPH_1));

      // then
      assertThat(snapshot.contains(triple)).isTrue();
      snapshot.add(triple);
      assertThat(snapshot.size()).isEqualTo(1L);
      snapshot.remove(triple);
      assertThat(snapshot.isEmpty()).isTrue();
    }

    @Test
    @DisplayName("commit path — mutations visible after inTransaction")
    void inTransaction_commit_mutationsArePersisted() {
      // given
      final Graph graph = singleTripleGraph();

      // when
      transactor.inTransaction(tx -> {
        tx.add(GRAPH_1, graph);
        return null;
      });

      // then
      assertThat(store.count(GRAPH_1)).isEqualTo(1L);
    }

    @Test
    @DisplayName("rollback — exception in work lambda rolls back all mutations")
    void inTransaction_exceptionInWork_rollsBack() {
      // given
      final Graph graph = singleTripleGraph();

      // when
      assertThatThrownBy(() -> transactor.inTransaction(tx -> {
        tx.add(GRAPH_1, graph);
        throw new RuntimeException("deliberate failure");
      })).isInstanceOf(RuntimeException.class).hasMessage("deliberate failure");

      // then
      assertThat(store.count(GRAPH_1)).isEqualTo(0L);
    }

    @Test
    @DisplayName("rollback — Error thrown by work rolls back all mutations and propagates" + " unchanged (issue #68)")
    void inTransaction_errorInWork_rollsBackAndPropagatesUnchanged() {
      // given — the port's contract (see DatasetTransactor class Javadoc) promises rollback for
      // any RuntimeException *or* Error the work function throws. StackOverflowError stands in for
      // a JVM-level failure; the explicit catch used to be RuntimeException-only, so this failure
      // used to skip the explicit conn.rollback() here (see issue #68).
      final Graph graph = singleTripleGraph();

      // when
      assertThatThrownBy(() -> transactor.inTransaction(tx -> {
        tx.add(GRAPH_1, graph);
        throw new StackOverflowError("deliberate failure");
      })).isInstanceOf(StackOverflowError.class).hasMessage("deliberate failure");

      // then
      assertThat(store.count(GRAPH_1)).isEqualTo(0L);
    }

    @Test
    @DisplayName("nested inTransaction on the same thread is rejected")
    void inTransaction_nestedCall_throwsIllegalStateException() {
      // given — the port forbids nesting (see DatasetTransactor Javadoc); a nested call on the
      // same thread must be rejected loudly rather than silently opening a second, independent
      // transaction.
      // when, then
      assertThatThrownBy(() -> transactor.inTransaction(tx -> transactor.inTransaction(innerTx -> null)))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("nested transactions are not supported");
    }

    @Test
    @DisplayName("the nesting guard is cleared after the outer transaction throws, so the next call succeeds")
    void inTransaction_afterExceptionInOuter_guardIsClearedForNextCall() {
      // given — a previous call failed; the ThreadLocal guard must still be cleared in `finally`
      // so this thread is not permanently locked out of future transactions.
      assertThatThrownBy(() -> transactor.inTransaction(tx -> {
        throw new RuntimeException("deliberate failure");
      })).isInstanceOf(RuntimeException.class);

      // when, then — a normal, non-nested transaction on the same thread still works
      final Graph graph = singleTripleGraph();
      transactor.inTransaction(tx -> {
        tx.add(GRAPH_1, graph);
        return null;
      });
      assertThat(store.count(GRAPH_1)).isEqualTo(1L);
    }

    @Test
    @DisplayName("sequential (non-nested) transactions on the same thread both succeed")
    void inTransaction_sequentialCalls_bothSucceed() {
      // given, when
      transactor.inTransaction(tx -> {
        tx.add(GRAPH_1, valueTriple("value-1"));
        return null;
      });
      transactor.inTransaction(tx -> {
        tx.add(GRAPH_1, valueTriple("value-2"));
        return null;
      });

      // then
      assertThat(store.count(GRAPH_1)).isEqualTo(2L);
    }

    @Test
    @DisplayName("a transaction on a different dataset nested on the same thread is allowed")
    void inTransaction_nestedOnDifferentTransactor_isAllowed() {
      // given — the guard is per transactor instance, not process-wide: being inside a
      // transaction on one transactor (dataset) must not block an independent transaction on
      // another. Only self-nesting on the same transactor is forbidden.
      final Repository otherRepository = new SailRepository(new MemoryStore());
      otherRepository.init();
      try {
        final DatasetTransactorRdf4j otherTransactor = new DatasetTransactorRdf4j(otherRepository);
        final GraphStoreRdf4j otherStore = new GraphStoreRdf4j(otherRepository);

        // when
        transactor.inTransaction(outer -> otherTransactor.inTransaction(inner -> {
          inner.add(GRAPH_1, singleTripleGraph());
          return null;
        }));

        // then
        assertThat(otherStore.count(GRAPH_1)).isEqualTo(1L);
      } finally {
        otherRepository.shutDown();
      }
    }

    @Test
    @DisplayName("a failure in the work lambda is not reported as a concurrency conflict")
    void inTransaction_exceptionInWork_isNotTranslatedToConflict() {
      // given — a bug in the caller's own work function. It must stay distinguishable from a lost
      // race, otherwise a retry loop catching conflicts would spin forever on a programming error.
      // when, then
      assertThatThrownBy(() -> transactor.inTransaction(tx -> {
        throw new NullPointerException("bug in the caller's work");
      })).isInstanceOf(NullPointerException.class).isNotInstanceOf(ConcurrencyConflictException.class);
    }

    @Test
    @DisplayName("a commit failure that is not a conflict passes through untranslated")
    void inTransaction_nonConflictCommitFailure_isNotTranslatedToConflict() {
      // given — a repository whose commit fails for a reason unrelated to a lost race. Only a
      // SailConflictException in the cause chain may become a ConcurrencyConflictException:
      // translating anything else would make a retry loop spin on a permanent failure.
      final Repository failingCommit = new RepositoryWrapper(repository) {
        @Override
        public RepositoryConnection getConnection() {
          return new RepositoryConnectionWrapper(this, super.getConnection()) {
            @Override
            public void commit() {
              throw new RepositoryException("storage failure, not a conflict");
            }
          };
        }
      };

      // when, then
      assertThatThrownBy(() -> new DatasetTransactorRdf4j(failingCommit).inTransaction(tx -> null))
          .isInstanceOf(DatasetStorageException.class)
          .hasCauseInstanceOf(RepositoryException.class)
          .hasMessage("storage failure, not a conflict")
          .isNotInstanceOf(ConcurrencyConflictException.class);
    }

    @Test
    @DisplayName("read-your-writes — select sees triples added in the same transaction")
    void inTransaction_selectAfterAdd_seesUncommittedTriples() {
      // given
      final Graph graph = singleTripleGraph();

      // when
      final List<BindingSet> results = transactor.inTransaction(tx -> {
        tx.add(GRAPH_1, graph);
        return tx.select("SELECT ?s WHERE { GRAPH <" + GRAPH_1.getIRIString() + "> { ?s <" + PREDICATE.getIRIString()
            + "> <" + OBJECT.getIRIString() + "> } }").toList();
      });

      // then
      assertThat(results).hasSize(1);
    }

    @Test
    @DisplayName("read-your-writes — ask returns true for triple added in the same transaction")
    void inTransaction_askAfterAdd_returnsTrue() {
      // given
      final Graph graph = singleTripleGraph();

      // when
      final boolean found = transactor.inTransaction(tx -> {
        tx.add(GRAPH_1, graph);
        return tx.ask("ASK { GRAPH <" + GRAPH_1.getIRIString() + "> { <" + SUBJECT.getIRIString() + "> ?p ?o } }");
      });

      // then
      assertThat(found).isTrue();
    }

    @Test
    @DisplayName("read-your-writes — construct returns graph with triples added in the same transaction")
    void inTransaction_constructAfterAdd_returnsGraph() {
      // given
      final Graph graph = singleTripleGraph();

      // when
      final ReadableGraph constructed = transactor.inTransaction(tx -> {
        tx.add(GRAPH_1, graph);
        return tx.construct("CONSTRUCT { ?s ?p ?o } WHERE { GRAPH <" + GRAPH_1.getIRIString() + "> { ?s ?p ?o } }");
      });

      // then
      assertThat(constructed.size()).isEqualTo(1L);
    }

    @Test
    @DisplayName("add returns the net number of triples inserted, like GraphStore#add")
    void inTransaction_add_returnsNetDelta() {
      // when
      final long delta = transactor.inTransaction(tx -> tx.add(GRAPH_1, singleTripleGraph()));

      // then
      assertThat(delta).isEqualTo(1L);
    }

    @Test
    @DisplayName("add returns 0 when all triples are already present (idempotent)")
    void inTransaction_addDuplicate_returnsZero() {
      // given
      store.add(GRAPH_1, singleTripleGraph());

      // when
      final long delta = transactor.inTransaction(tx -> tx.add(GRAPH_1, singleTripleGraph()));

      // then
      assertThat(delta).isEqualTo(0L);
    }

    @Test
    @DisplayName("add returns the delta of only the new triples when the input graph mixes an"
        + " already-present triple with a new one")
    void inTransaction_addMixedPresentAndNewTriples_returnsDeltaOfNewOnly() {
      // given — GRAPH_1 already has SUBJECT/PREDICATE/OBJECT; the input graph repeats that exact
      // triple and adds one genuinely new one. Only the new triple must count towards the delta.
      store.add(GRAPH_1, singleTripleGraph());
      final Graph mixed = rdf.createGraph();
      mixed.add(rdf.createTriple(SUBJECT, PREDICATE, OBJECT));
      mixed.add(rdf.createTriple(SUBJECT, PREDICATE, rdf.createLiteral("new-value")));

      // when
      final long delta = transactor.inTransaction(tx -> tx.add(GRAPH_1, mixed));

      // then
      assertThat(delta).isEqualTo(1L);
      assertThat(store.count(GRAPH_1)).isEqualTo(2L);
    }

    @Test
    @DisplayName("count observes the whole named graph — a concurrent add to it fails this"
        + " transaction's commit as a conflict, unlike add/remove which conflict only on the"
        + " triples they touch (issue #64 / ADR-0012)")
    void inTransaction_countThenConcurrentAddToSameGraph_commitFailsAsConflict() throws InterruptedException {
      // given — tx1 reads tx.count(GRAPH_1) first, then waits for a second, independent
      // transaction to add an unrelated triple to the same graph and commit, before tx1 itself
      // commits. Two latches make the interleave deterministic: tx1 signals "count read" (latch
      // A), the writer thread waits for that, runs its own full inTransaction adding a triple to
      // GRAPH_1 (commit completes), then signals "done" (latch B); only then does tx1's work
      // function return and its own commit run. count() reads via
      // RepositoryConnection#size(context), a whole-graph observation, so this conflict is the
      // deliberately kept guard behaviour — see the "count/snapshot remain whole-graph guards"
      // documentation on DatasetTxRdf4j/DatasetTransactorRdf4j and ADR-0012 — not the bug add/
      // remove had.
      final CountDownLatch countRead = new CountDownLatch(1);
      final CountDownLatch concurrentAddCommitted = new CountDownLatch(1);

      final Thread writer = new Thread(() -> {
        awaitUninterruptibly(countRead);
        transactor.inTransaction(tx -> {
          tx.add(GRAPH_1, valueTriple("concurrent"));
          return null;
        });
        concurrentAddCommitted.countDown();
      });
      writer.start();

      // when, then
      assertThatThrownBy(() -> transactor.inTransaction(tx -> {
        tx.count(GRAPH_1);
        countRead.countDown();
        awaitUninterruptibly(concurrentAddCommitted);
        return null;
      })).isInstanceOf(ConcurrencyConflictException.class);

      writer.join();
    }

    @Test
    @DisplayName("remove returns the net number of triples removed, like GraphStore#remove")
    void inTransaction_remove_returnsNetDelta() {
      // given
      store.add(GRAPH_1, singleTripleGraph());

      // when
      final long delta = transactor.inTransaction(tx -> tx.remove(GRAPH_1, singleTripleGraph()));

      // then
      assertThat(delta).isEqualTo(1L);
    }

    @Test
    @DisplayName("snapshot returns the triples added in the same transaction")
    void inTransaction_snapshotAfterAdd_returnsTriples() {
      // when
      final ReadableGraph snapshot = transactor.inTransaction(tx -> {
        tx.add(GRAPH_1, singleTripleGraph());
        return tx.snapshot(GRAPH_1);
      });

      // then
      assertThat(snapshot.size()).isEqualTo(1L);
    }

    @Test
    @DisplayName("count(graph) reflects triples added in the same transaction")
    void inTransaction_countPerGraphAfterAdd_returnsOne() {
      // when
      final long count = transactor.inTransaction(tx -> {
        tx.add(GRAPH_1, singleTripleGraph());
        return tx.count(GRAPH_1);
      });

      // then
      assertThat(count).isEqualTo(1L);
    }

    @Test
    @DisplayName("count() reflects triples added in the same transaction, across named graphs")
    void inTransaction_countTotalAfterAdd_returnsTotal() {
      // when
      final long count = transactor.inTransaction(tx -> {
        tx.add(GRAPH_1, singleTripleGraph());
        tx.add(GRAPH_2, singleTripleGraph());
        return tx.count();
      });

      // then
      assertThat(count).isEqualTo(2L);
    }

    @Test
    @DisplayName("read-your-writes — SPARQL UPDATE within transaction visible via ask in same transaction")
    void inTransaction_sparqlUpdateThenAsk_seesUpdate() {
      // when
      final boolean found = transactor.inTransaction(tx -> {
        tx.update("INSERT DATA { GRAPH <" + GRAPH_1.getIRIString() + "> { <" + SUBJECT.getIRIString() + "> <"
            + PREDICATE.getIRIString() + "> <" + OBJECT.getIRIString() + "> } }");
        return tx.ask("ASK { GRAPH <" + GRAPH_1.getIRIString() + "> { ?s ?p ?o } }");
      });

      // then
      assertThat(found).isTrue();
    }

    @Test
    @DisplayName("contains — exact triple pattern matches")
    void contains_exactPattern_returnsTrue() {
      // given
      store.add(GRAPH_1, singleTripleGraph());

      // when
      final boolean found = transactor.inTransaction(tx -> tx.contains(GRAPH_1, SUBJECT, PREDICATE, OBJECT));

      // then
      assertThat(found).isTrue();
    }

    @Test
    @DisplayName("contains — absent pattern does not match")
    void contains_absentPattern_returnsFalse() {
      // given
      store.add(GRAPH_1, singleTripleGraph());

      // when
      final boolean found = transactor
          .inTransaction(tx -> tx.contains(GRAPH_1, SUBJECT, PREDICATE, rdf.createLiteral("other")));

      // then
      assertThat(found).isFalse();
    }

    @Test
    @DisplayName("contains — null matches any component")
    void contains_nullWildcards_match() {
      // given
      store.add(GRAPH_1, singleTripleGraph());

      // when
      final boolean objectWildcard = transactor.inTransaction(tx -> tx.contains(GRAPH_1, SUBJECT, PREDICATE, null));
      final boolean subjectWildcard = transactor.inTransaction(tx -> tx.contains(GRAPH_1, null, PREDICATE, null));
      final boolean allWildcards = transactor.inTransaction(tx -> tx.contains(GRAPH_1, null, null, null));

      // then
      assertThat(objectWildcard).isTrue();
      assertThat(subjectWildcard).isTrue();
      assertThat(allWildcards).isTrue();
    }

    @Test
    @DisplayName("contains — is scoped to the named graph")
    void contains_otherNamedGraph_returnsFalse() {
      // given
      store.add(GRAPH_1, singleTripleGraph());

      // when
      final boolean found = transactor.inTransaction(tx -> tx.contains(GRAPH_2, SUBJECT, PREDICATE, OBJECT));

      // then
      assertThat(found).isFalse();
    }

    @Test
    @DisplayName("read-your-writes — contains sees a triple added in the same transaction")
    void inTransaction_containsAfterAdd_returnsTrue() {
      // given
      final Graph graph = singleTripleGraph();

      // when
      final boolean found = transactor.inTransaction(tx -> {
        tx.add(GRAPH_1, graph);
        return tx.contains(GRAPH_1, SUBJECT, PREDICATE, null);
      });

      // then
      assertThat(found).isTrue();
    }

    @Test
    @DisplayName("match — returns exactly the triples of the pattern, null matching any component")
    void match_nullWildcards_returnMatchingTriples() {
      // given
      final IRI other = RDF4JIRI.of("https://example.org/other");
      final Graph graph = rdf.createGraph();
      graph.add(rdf.createTriple(SUBJECT, PREDICATE, OBJECT));
      graph.add(rdf.createTriple(SUBJECT, PREDICATE, rdf.createLiteral("value")));
      graph.add(rdf.createTriple(other, PREDICATE, OBJECT));
      store.add(GRAPH_1, graph);

      // when
      final ReadableGraph exact = transactor.inTransaction(tx -> tx.match(GRAPH_1, SUBJECT, PREDICATE, OBJECT));
      final ReadableGraph bySubject = transactor.inTransaction(tx -> tx.match(GRAPH_1, SUBJECT, null, null));
      final ReadableGraph byObject = transactor.inTransaction(tx -> tx.match(GRAPH_1, null, null, OBJECT));
      final ReadableGraph all = transactor.inTransaction(tx -> tx.match(GRAPH_1, null, null, null));
      final ReadableGraph absent = transactor
          .inTransaction(tx -> tx.match(GRAPH_1, SUBJECT, PREDICATE, rdf.createLiteral("absent")));

      // then
      assertThat(exact.size()).isEqualTo(1L);
      assertThat(bySubject.size()).isEqualTo(2L);
      assertThat(bySubject.contains(rdf.createTriple(SUBJECT, PREDICATE, rdf.createLiteral("value")))).isTrue();
      assertThat(byObject.size()).isEqualTo(2L);
      assertThat(byObject.contains(rdf.createTriple(other, PREDICATE, OBJECT))).isTrue();
      assertThat(all.size()).isEqualTo(3L);
      assertThat(absent.isEmpty()).isTrue();
    }

    @Test
    @DisplayName("match — is scoped to the named graph")
    void match_otherNamedGraph_returnsEmpty() {
      // given
      store.add(GRAPH_1, singleTripleGraph());

      // when
      final ReadableGraph found = transactor.inTransaction(tx -> tx.match(GRAPH_2, SUBJECT, null, null));

      // then
      assertThat(found.isEmpty()).isTrue();
    }

    @Test
    @DisplayName("read-your-writes — match sees a triple added in the same transaction, and its result"
        + " is a snapshot that later writes do not change")
    void inTransaction_matchAfterAdd_seesTheTripleAndKeepsASnapshot() {
      // when
      final ReadableGraph matched = transactor.inTransaction(tx -> {
        tx.add(GRAPH_1, singleTripleGraph());
        final ReadableGraph result = tx.match(GRAPH_1, SUBJECT, null, null);
        tx.add(GRAPH_1, valueTriple("later"));
        return result;
      });

      // then
      assertThat(matched.size()).isEqualTo(1L);
      assertThat(matched.contains(rdf.createTriple(SUBJECT, PREDICATE, OBJECT))).isTrue();
    }

    @Test
    @DisplayName("match observes only its pattern — a concurrent add of another subject to the same graph"
        + " lets both commit (issue #226)")
    void inTransaction_matchThenConcurrentAddOfAnotherSubject_bothCommit() throws InterruptedException {
      // given — a pattern bound to SUBJECT; the competing transaction adds a triple of another
      // subject to the same named graph and commits before this one does. snapshot(GRAPH_1) in
      // place of match would observe the whole graph and lose the commit, see
      // inTransaction_countThenConcurrentAddToSameGraph_commitFailsAsConflict.
      store.add(GRAPH_1, singleTripleGraph());
      final IRI otherSubject = RDF4JIRI.of("https://example.org/other-subject");

      // when
      final Throwable outcome = matchThenConcurrentAdd(otherSubject);

      // then
      assertThat(outcome).isNull();
      assertThat(store.count(GRAPH_1)).isEqualTo(2L);
    }

    @Test
    @DisplayName("match observes its pattern — a concurrent add of a matching triple fails this transaction's"
        + " commit as a conflict (issue #226)")
    void inTransaction_matchThenConcurrentAddOfAMatchingTriple_commitFailsAsConflict() throws InterruptedException {
      // given
      store.add(GRAPH_1, singleTripleGraph());

      // when
      final Throwable outcome = matchThenConcurrentAdd(SUBJECT);

      // then
      assertThat(outcome).isInstanceOf(ConcurrencyConflictException.class);
    }

    /**
     * Reads {@code match(GRAPH_1, SUBJECT, *, *)}, lets a second transaction add
     * {@code (competingSubject, PREDICATE, "concurrent")} to {@code GRAPH_1} and commit, then
     * commits; returns what the first transaction ended with, {@code null} for a commit.
     */
    private Throwable matchThenConcurrentAdd(final IRI competingSubject) throws InterruptedException {
      final CountDownLatch matched = new CountDownLatch(1);
      final CountDownLatch concurrentAddCommitted = new CountDownLatch(1);
      final AtomicReference<Throwable> writerFailure = new AtomicReference<>();
      final Graph competing = rdf.createGraph();
      competing.add(rdf.createTriple(competingSubject, PREDICATE, rdf.createLiteral("concurrent")));
      final Thread writer = new Thread(() -> {
        try {
          awaitUninterruptibly(matched);
          transactor.inTransaction(tx -> tx.add(GRAPH_1, competing));
        } catch (RuntimeException e) {
          writerFailure.set(e);
        } finally {
          concurrentAddCommitted.countDown();
        }
      });
      writer.start();

      Throwable outcome = null;
      try {
        transactor.inTransaction(tx -> {
          tx.match(GRAPH_1, SUBJECT, null, null);
          matched.countDown();
          awaitUninterruptibly(concurrentAddCommitted);
          return null;
        });
      } catch (RuntimeException e) {
        outcome = e;
      }
      writer.join();
      assertThat(writerFailure.get()).isNull();
      return outcome;
    }

    @Test
    @DisplayName("tx.update — malformed SPARQL fails with the neutral MalformedSparqlException")
    void inTransaction_updateMalformedSparql_throwsNeutralException() {
      assertThatThrownBy(() -> transactor.inTransaction(tx -> {
        tx.update("INSERT DATA { this is not sparql");
        return null;
      })).isInstanceOf(MalformedSparqlException.class)
          .isNotInstanceOf(IllegalArgumentException.class)
          .hasCauseInstanceOf(MalformedQueryException.class);
    }

    @Test
    @DisplayName("tx.select — malformed SPARQL fails with the neutral MalformedSparqlException")
    void inTransaction_selectMalformedSparql_throwsNeutralException() {
      assertThatThrownBy(() -> transactor.inTransaction(tx -> tx.select("SELECT ?s WHERE {{{").toList()))
          .isInstanceOf(MalformedSparqlException.class)
          .isNotInstanceOf(IllegalArgumentException.class)
          .hasCauseInstanceOf(MalformedQueryException.class);
    }

    @Test
    @DisplayName("tx.ask — malformed SPARQL fails with the neutral MalformedSparqlException")
    void inTransaction_askMalformedSparql_throwsNeutralException() {
      assertThatThrownBy(() -> transactor.inTransaction(tx -> tx.ask("ASK { this is not sparql")))
          .isInstanceOf(MalformedSparqlException.class)
          .isNotInstanceOf(IllegalArgumentException.class)
          .hasCauseInstanceOf(MalformedQueryException.class);
    }

    @Test
    @DisplayName("tx.construct — malformed SPARQL fails with the neutral MalformedSparqlException")
    void inTransaction_constructMalformedSparql_throwsNeutralException() {
      assertThatThrownBy(() -> transactor.inTransaction(tx -> tx.construct("CONSTRUCT WHERE not valid")))
          .isInstanceOf(MalformedSparqlException.class)
          .isNotInstanceOf(IllegalArgumentException.class)
          .hasCauseInstanceOf(MalformedQueryException.class);
    }

    @Test
    @DisplayName("tx.update — a failure while executing surfaces as the neutral SparqlEvaluationException"
        + " and rolls the transaction back")
    void inTransaction_updateExecutionFails_throwsNeutralEvaluationExceptionAndRollsBack() {
      // given — the add and the failing update share one unit of work, so neither may survive
      new GraphStoreRdf4j(repository).add(GRAPH_1, singleTripleGraph());

      // when / then
      assertThatThrownBy(() -> transactor.inTransaction(tx -> {
        tx.add(GRAPH_2, singleTripleGraph());
        tx.update(CREATE_EXISTING_GRAPH);
        return null;
      })).isInstanceOf(SparqlEvaluationException.class).hasCauseInstanceOf(UpdateExecutionException.class);
      assertThat(new GraphStoreRdf4j(repository).count(GRAPH_2)).isZero();
    }

    @Test
    @DisplayName("tx.select — a failure while evaluating surfaces as the neutral SparqlEvaluationException")
    void inTransaction_selectEvaluationFails_throwsNeutralEvaluationException() {
      assertThatThrownBy(() -> transactor
          .inTransaction(tx -> tx.select("SELECT * WHERE { " + UNREACHABLE_SERVICE_PATTERN + " }").toList()))
          .isInstanceOf(SparqlEvaluationException.class)
          .hasCauseInstanceOf(QueryEvaluationException.class);
    }

    @Test
    @DisplayName("tx.ask — a failure while evaluating surfaces as the neutral SparqlEvaluationException")
    void inTransaction_askEvaluationFails_throwsNeutralEvaluationException() {
      assertThatThrownBy(() -> transactor.inTransaction(tx -> tx.ask("ASK { " + UNREACHABLE_SERVICE_PATTERN + " }")))
          .isInstanceOf(SparqlEvaluationException.class)
          .hasCauseInstanceOf(QueryEvaluationException.class);
    }

    @Test
    @DisplayName("tx.construct — a failure while evaluating surfaces as the neutral SparqlEvaluationException")
    void inTransaction_constructEvaluationFails_throwsNeutralEvaluationException() {
      assertThatThrownBy(() -> transactor
          .inTransaction(tx -> tx.construct("CONSTRUCT { ?s ?p ?o } WHERE { " + UNREACHABLE_SERVICE_PATTERN + " }")))
          .isInstanceOf(SparqlEvaluationException.class)
          .hasCauseInstanceOf(QueryEvaluationException.class);
    }

    @Test
    @DisplayName("tx.update with bindings — read-your-writes sees the bound values via tx.ask in the"
        + " same transaction")
    void inTransaction_updateWithBindingsThenAsk_seesUpdate() {
      // when
      final boolean found = transactor.inTransaction(tx -> {
        tx.update("INSERT { GRAPH ?g { ?s ?p ?o } } WHERE {}",
            Map.of("g", GRAPH_1, "s", SUBJECT, "p", PREDICATE, "o", OBJECT));
        return tx.ask("ASK { GRAPH <" + GRAPH_1.getIRIString() + "> { ?s ?p ?o } }", Map.of("s", SUBJECT, "o", OBJECT));
      });

      // then
      assertThat(found).isTrue();
    }

    @Test
    @DisplayName("tx.select with bindings — bound subject narrows the result to the matching row")
    void inTransaction_selectWithBindings_narrowsToMatchingRow() {
      // given
      final Graph graph = singleTripleGraph();

      // when
      final List<BindingSet> results = transactor.inTransaction(tx -> {
        tx.add(GRAPH_1, graph);
        return tx
            .select("SELECT ?o WHERE { GRAPH <" + GRAPH_1.getIRIString() + "> { ?s ?p ?o } }", Map.of("s", SUBJECT))
            .toList();
      });

      // then
      assertThat(results).hasSize(1);
    }

    @Test
    @DisplayName("tx.construct with bindings — bound subject narrows the constructed graph")
    void inTransaction_constructWithBindings_narrowsGraph() {
      // given
      final Graph graph = singleTripleGraph();

      // when
      final ReadableGraph constructed = transactor.inTransaction(tx -> {
        tx.add(GRAPH_1, graph);
        return tx.construct("CONSTRUCT { ?s ?p ?o } WHERE { GRAPH <" + GRAPH_1.getIRIString() + "> { ?s ?p ?o } }",
            Map.of("s", SUBJECT));
      });

      // then
      assertThat(constructed.size()).isEqualTo(1L);
    }
  }

  // -------------------------------------------------------------------------

  @Nested
  @DisplayName("backend divergence — MemoryStore vs NativeStore")
  class BackendDivergenceTests {

    /**
     * Two triples that make GRAPH_1, SUBJECT and PREDICATE known to the store without satisfying
     * {@code ASK { GRAPH GRAPH_1 { SUBJECT PREDICATE ?o } }}.
     */
    private Graph seedTriples() {
      final Graph graph = rdf.createGraph();
      graph
          .add(rdf.createTriple(SUBJECT, RDF4JIRI.of("https://example.org/seed-predicate"), rdf.createLiteral("seed")));
      graph
          .add(rdf.createTriple(RDF4JIRI.of("https://example.org/seed-subject"), PREDICATE, rdf.createLiteral("seed")));
      return graph;
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Backend.class)
    @DisplayName("a transaction adding or removing a triple conflicts with a concurrent commit that changed the same"
        + " triple (ADR-0012)")
    void inTransaction_writeThenConcurrentCommitOfTheSameTriple_commitFailsAsConflict(final Backend backend,
        @TempDir final Path tempDir) {
      final Repository backendRepository = backend.create(tempDir);
      backendRepository.init();
      try {
        final GraphStoreRdf4j backendStore = new GraphStoreRdf4j(backendRepository);
        final DatasetTransactorRdf4j backendTransactor = new DatasetTransactorRdf4j(backendRepository);

        assertThatThrownBy(() -> backendTransactor.inTransaction(tx -> {
          tx.add(GRAPH_1, valueTriple("contended"));
          runInAnotherThread(
              () -> backendTransactor.inTransaction(other -> other.add(GRAPH_1, valueTriple("contended"))));
          return null;
        })).isInstanceOf(ConcurrencyConflictException.class);
        assertThat(backendStore.count(GRAPH_1)).isEqualTo(1L);

        assertThatThrownBy(() -> backendTransactor.inTransaction(tx -> {
          tx.remove(GRAPH_1, valueTriple("contended"));
          runInAnotherThread(
              () -> backendTransactor.inTransaction(other -> other.remove(GRAPH_1, valueTriple("contended"))));
          return null;
        })).isInstanceOf(ConcurrencyConflictException.class);
        assertThat(backendStore.count(GRAPH_1)).isZero();
      } finally {
        backendRepository.shutDown();
      }
    }

    private void runInAnotherThread(final Runnable work) {
      final Thread thread = new Thread(work);
      thread.start();
      try {
        thread.join();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException(e);
      }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Backend.class)
    @DisplayName("overlapping transactions adding disjoint triples to the same named graph both"
        + " commit (regression test for issue #64)")
    void inTransaction_overlappingDisjointAdds_toSameNamedGraph_bothCommitsSucceed(final Backend backend,
        @TempDir final Path tempDir) throws InterruptedException {
      // given — two independent transactions each add one triple, disjoint from the other's, to
      // the same named graph. A barrier inside each work function forces both writes to complete
      // before either transaction commits, so the two commits genuinely race instead of relying on
      // a timing window. Neither transaction reads anything the other writes, so under a correct
      // SERIALIZABLE implementation neither should conflict.
      //
      // Before the fix for issue #64, DatasetTxRdf4j#add computed its return delta by sampling
      // RepositoryConnection#size(context) before and after the mutation. RDF4J's
      // ObservingSailDataset registers size(context) as a wildcard read of the *entire* named
      // graph, so it conflicted with ANY concurrent commit to that graph — including this one,
      // which shares no triple with it. That made this exact scenario fail on effectively every
      // run (20 of 20 measured against MemoryStore). Since the fix, add/remove observe only the
      // triples they themselves touch (RepositoryConnection#hasStatement per triple), so two
      // transactions writing disjoint triples to the same graph must not conflict — see ADR-0012.
      final Repository backendRepository = backend.create(tempDir);
      backendRepository.init();
      try {
        final GraphStoreRdf4j backendStore = new GraphStoreRdf4j(backendRepository);
        final DatasetTransactorRdf4j backendTransactor = new DatasetTransactorRdf4j(backendRepository);
        final CyclicBarrier bothWritesDone = new CyclicBarrier(2);
        final AtomicReference<Throwable> firstFailure = new AtomicReference<>();
        final AtomicReference<Throwable> secondFailure = new AtomicReference<>();

        final Thread first = new Thread(() -> {
          try {
            backendTransactor.inTransaction(tx -> {
              tx.add(GRAPH_1, valueTriple("value-1"));
              awaitUninterruptibly(bothWritesDone);
              return null;
            });
          } catch (RuntimeException e) {
            firstFailure.set(e);
          }
        });
        final Thread second = new Thread(() -> {
          try {
            backendTransactor.inTransaction(tx -> {
              tx.add(GRAPH_1, valueTriple("value-2"));
              awaitUninterruptibly(bothWritesDone);
              return null;
            });
          } catch (RuntimeException e) {
            secondFailure.set(e);
          }
        });

        // when
        first.start();
        second.start();
        first.join();
        second.join();

        // then — neither commit lost a race, and the graph holds both disjoint triples
        assertThat(firstFailure.get()).isNull();
        assertThat(secondFailure.get()).isNull();
        assertThat(backendStore.count(GRAPH_1)).isEqualTo(2L);
      } finally {
        backendRepository.shutDown();
      }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Backend.class)
    @DisplayName("add returns the exact delta despite a concurrent commit to the same named graph"
        + " between the before/after size samples")
    void add_concurrentCommitToSameGraphBetweenSamples_returnsExactDelta(final Backend backend,
        @TempDir final Path tempDir) throws InterruptedException {
      // given — a connection wrapper that pauses right after the first size() call inside
      // GraphStoreRdf4j#add (the "before" sample) so a second thread can commit an unrelated
      // triple to the same named graph before the "after" sample runs. The interleave is forced
      // by latches, not by hoping a timing window is hit — this repo's tests treat wall-clock
      // races as flaky by nature (issue #22/#23) and require a deterministic reproduction instead.
      // Verified against both backends per #52: the delta-race fix (#32/#47) was originally proven
      // only against MemoryStore.
      final Repository backendRepository = backend.create(tempDir);
      backendRepository.init();
      try {
        final GraphStoreRdf4j backendStore = new GraphStoreRdf4j(backendRepository);
        final CountDownLatch beforeSampleTaken = new CountDownLatch(1);
        final CountDownLatch concurrentWriteCommitted = new CountDownLatch(1);
        final AtomicInteger sizeCalls = new AtomicInteger();
        final Repository interleaved = new RepositoryWrapper(backendRepository) {
          @Override
          public RepositoryConnection getConnection() {
            return new RepositoryConnectionWrapper(this, super.getConnection()) {
              @Override
              public long size(final Resource... contexts) {
                final long result = super.size(contexts);
                if (sizeCalls.incrementAndGet() == 1) {
                  beforeSampleTaken.countDown();
                  awaitUninterruptibly(concurrentWriteCommitted);
                }
                return result;
              }
            };
          }
        };
        final GraphStoreRdf4j interleavedStore = new GraphStoreRdf4j(interleaved);
        final AtomicLong delta = new AtomicLong();

        // when
        final Thread adder = new Thread(() -> delta.set(interleavedStore.add(GRAPH_1, singleTripleGraph())));
        adder.start();
        beforeSampleTaken.await();
        backendStore.add(GRAPH_1, valueTriple("concurrent"));
        concurrentWriteCommitted.countDown();
        adder.join();

        // then — the delta reported by add() must be exactly the one triple it itself inserted; the
        // concurrently committed unrelated triple must not leak into it. Under a bare begin() (the
        // backend's default SNAPSHOT_READ) the two size() samples are two independent reads of the
        // then-current committed state, so the concurrent commit above leaks into the "after" sample
        // and this delta comes back as 2.
        assertThat(delta.get()).isEqualTo(1L);
        assertThat(backendStore.count(GRAPH_1)).isEqualTo(2L);
      } finally {
        backendRepository.shutDown();
      }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Backend.class)
    @DisplayName("overlapping transactions racing an ASK-guarded write, guard IRIs already known to the store"
        + " — the loser's commit fails, only one write wins")
    void inTransaction_overlappingAskGuardedWrites_whenGuardIrisKnownToStore_loserCommitFails(final Backend backend,
        @TempDir final Path tempDir) throws InterruptedException {
      // given — both transactions check "does this resource already have a value?" before writing.
      // A barrier makes both ASKs happen before either write (the ASK-guard-defeat scenario from
      // issue #17); a latch then forces the second transaction's commit to happen strictly after the
      // first's, so the outcome — who wins the race — is deterministic instead of flaky.
      //
      // The seed is load-bearing, not scenery: it puts GRAPH_1, SUBJECT and PREDICATE into the store
      // *before* the race, without satisfying the guard. A SERIALIZABLE guard read over IRIs the
      // store has never seen does not reliably register an observation, so the conflict below goes
      // undetected in a timing-dependent 6–12% of runs — see the "Limits" section on
      // DatasetTransactorRdf4j and issue #23. Without the seed this test is flaky because the
      // guarantee itself is. Per #52, that unseeded rate has since been re-measured against
      // NativeStore too (0 of 7000 runs missed the conflict — see DatasetTransactorRdf4j's
      // "Reconciled against NativeStore" Limits paragraph); this seeded case here is the
      // deterministic side of the guarantee, which the parameterization confirms holds on
      // NativeStore as well as on MemoryStore.
      final Repository backendRepository = backend.create(tempDir);
      backendRepository.init();
      try {
        final GraphStoreRdf4j backendStore = new GraphStoreRdf4j(backendRepository);
        final DatasetTransactorRdf4j backendTransactor = new DatasetTransactorRdf4j(backendRepository);
        backendStore.add(GRAPH_1, seedTriples());
        final String askGuard = "ASK { GRAPH <" + GRAPH_1.getIRIString() + "> { <" + SUBJECT.getIRIString() + "> <"
            + PREDICATE.getIRIString() + "> ?o } }";
        final CyclicBarrier bothGuardsChecked = new CyclicBarrier(2);
        final CountDownLatch firstCommitted = new CountDownLatch(1);
        final AtomicReference<Throwable> secondFailure = new AtomicReference<>();

        final Thread winner = new Thread(() -> {
          backendTransactor.inTransaction(tx -> {
            tx.ask(askGuard);
            awaitUninterruptibly(bothGuardsChecked);
            tx.add(GRAPH_1, valueTriple("value-1"));
            return null;
          });
          firstCommitted.countDown();
        });
        final Thread loser = new Thread(() -> {
          try {
            backendTransactor.inTransaction(tx -> {
              final boolean alreadyPresent = tx.ask(askGuard);
              awaitUninterruptibly(bothGuardsChecked);
              awaitUninterruptibly(firstCommitted);
              if (!alreadyPresent) {
                tx.add(GRAPH_1, valueTriple("value-2"));
              }
              return null;
            });
          } catch (RuntimeException e) {
            secondFailure.set(e);
          }
        });

        // when
        winner.start();
        loser.start();
        winner.join();
        loser.join();

        // then — the loser's commit is rejected as a conflict, the store holds the two seed triples
        // plus exactly one of the two racing writes. The failure reaches the caller as the port's
        // neutral ConcurrencyConflictException, with the backend's signal kept as cause.
        assertThat(secondFailure.get()).isInstanceOf(ConcurrencyConflictException.class)
            .hasCauseInstanceOf(RepositoryException.class)
            .hasRootCauseInstanceOf(SailConflictException.class);
        assertThat(backendStore.count(GRAPH_1)).isEqualTo(3L);
      } finally {
        backendRepository.shutDown();
      }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Backend.class)
    @DisplayName("overlapping transactions racing a contains-guarded first insert, guard IRIs unknown"
        + " to the store — the loser's commit fails, only one write wins")
    void inTransaction_overlappingContainsGuardedWrites_whenGuardIrisUnknownToStore_loserCommitFails(
        final Backend backend, @TempDir final Path tempDir) throws InterruptedException {
      // given — the same race as the ASK test above, minus the seed: nothing in the store mentions
      // GRAPH_1, SUBJECT or PREDICATE yet, so this is the first-insert uniqueness case of issue #23.
      // The guard reads through contains() rather than SPARQL, which registers the observation the
      // SPARQL path fails to register — so the conflict is detected here where the ASK variant
      // misses it in a timing-dependent share of runs.
      final Repository backendRepository = backend.create(tempDir);
      backendRepository.init();
      try {
        final GraphStoreRdf4j backendStore = new GraphStoreRdf4j(backendRepository);
        final DatasetTransactorRdf4j backendTransactor = new DatasetTransactorRdf4j(backendRepository);
        final CyclicBarrier bothGuardsChecked = new CyclicBarrier(2);
        final CountDownLatch firstCommitted = new CountDownLatch(1);
        final AtomicReference<Throwable> secondFailure = new AtomicReference<>();

        final Thread winner = new Thread(() -> {
          backendTransactor.inTransaction(tx -> {
            tx.contains(GRAPH_1, SUBJECT, PREDICATE, null);
            awaitUninterruptibly(bothGuardsChecked);
            tx.add(GRAPH_1, valueTriple("value-1"));
            return null;
          });
          firstCommitted.countDown();
        });
        final Thread loser = new Thread(() -> {
          try {
            backendTransactor.inTransaction(tx -> {
              final boolean alreadyPresent = tx.contains(GRAPH_1, SUBJECT, PREDICATE, null);
              awaitUninterruptibly(bothGuardsChecked);
              awaitUninterruptibly(firstCommitted);
              if (!alreadyPresent) {
                tx.add(GRAPH_1, valueTriple("value-2"));
              }
              return null;
            });
          } catch (RuntimeException e) {
            secondFailure.set(e);
          }
        });

        // when
        winner.start();
        loser.start();
        winner.join();
        loser.join();

        // then — the loser's commit is rejected as a conflict, exactly one of the two writes landed
        assertThat(secondFailure.get()).isInstanceOf(ConcurrencyConflictException.class)
            .hasCauseInstanceOf(RepositoryException.class)
            .hasRootCauseInstanceOf(SailConflictException.class);
        assertThat(backendStore.count(GRAPH_1)).isEqualTo(1L);
      } finally {
        backendRepository.shutDown();
      }
    }

    @Test
    @DisplayName("NativeStore — a concurrent clear of the named graph fails a match that found nothing in it,"
        + " as a conflict (issue #226)")
    void inTransaction_matchThenConcurrentClear_onNativeStore_commitFailsAsConflict(@TempDir final Path tempDir)
        throws InterruptedException {
      // given — GRAPH_1 holds no triple about SUBJECT, so the clear removes nothing the match
      // read. RDF4J's sail-base Changeset records clear(context) as a deprecated context, and
      // every observed pattern in that context counts as changed.
      // when
      final Throwable outcome = matchThenConcurrentClear(Backend.NATIVE, tempDir);

      // then
      assertThat(outcome).isInstanceOf(ConcurrencyConflictException.class)
          .hasRootCauseInstanceOf(SailConflictException.class);
    }

    @Test
    @DisplayName("MemoryStore — a concurrent clear of the named graph lets a match that found nothing in it"
        + " commit (issue #226)")
    void inTransaction_matchThenConcurrentClear_onMemoryStore_bothCommit(@TempDir final Path tempDir)
        throws InterruptedException {
      // when
      final Throwable outcome = matchThenConcurrentClear(Backend.MEMORY, tempDir);

      // then
      assertThat(outcome).isNull();
    }

    @Test
    @DisplayName("NativeStore — a concurrent clear of another named graph lets a match in GRAPH_1 commit"
        + " (issue #238)")
    void inTransaction_matchThenConcurrentClearOfOtherGraph_onNativeStore_commits(@TempDir final Path tempDir)
        throws InterruptedException {
      // given — the match observes a pattern in GRAPH_1 only, the clear removes GRAPH_2. RDF4J
      // 6.1.0's Changeset records the cleared context without a deprecated-statement set and
      // throws a NullPointerException at commit for every pattern observed in another context.
      // when
      final Throwable outcome = readThenConcurrentClearOfGraph2(tempDir,
          tx -> assertThat(tx.match(GRAPH_1, SUBJECT, null, null).size()).isEqualTo(1L));

      // then
      assertThat(outcome).isNull();
    }

    @Test
    @DisplayName("NativeStore — a concurrent clear of a named graph fails a read over all graphs as a conflict"
        + " (issue #238)")
    void inTransaction_readOverAllGraphsThenConcurrentClear_onNativeStore_commitFailsAsConflict(
        @TempDir final Path tempDir) throws InterruptedException {
      // given — GRAPH ?g makes the read observe its pattern over all contexts. GRAPH_2 holds no
      // triple about SUBJECT, so the clear removes nothing the read matched; RDF4J's sail-base
      // Changeset still counts a pattern observed over all contexts as changed by any cleared
      // context, whatever the clear removed.
      final String anyGraph = "ASK { GRAPH ?g { <" + SUBJECT.getIRIString() + "> ?p ?o } }";

      // when
      final Throwable outcome = readThenConcurrentClearOfGraph2(tempDir, tx -> assertThat(tx.ask(anyGraph)).isTrue());

      // then
      assertThat(outcome).isInstanceOf(ConcurrencyConflictException.class)
          .hasRootCauseInstanceOf(SailConflictException.class);
    }

    /**
     * On a {@code NativeStore}, seeds {@code GRAPH_1} with the single triple about {@code SUBJECT}
     * and {@code GRAPH_2} with one about another subject, runs {@code reader} in a transaction, lets
     * a second transaction clear {@code GRAPH_2} and commit, then commits; returns what the first
     * transaction ended with, {@code null} for a commit.
     */
    private Throwable readThenConcurrentClearOfGraph2(final Path tempDir, final Consumer<DatasetTx> reader)
        throws InterruptedException {
      final Repository backendRepository = Backend.NATIVE.create(tempDir);
      backendRepository.init();
      try {
        final GraphStoreRdf4j backendStore = new GraphStoreRdf4j(backendRepository);
        final DatasetTransactorRdf4j backendTransactor = new DatasetTransactorRdf4j(backendRepository);
        final Graph other = rdf.createGraph();
        other
            .add(rdf.createTriple(RDF4JIRI.of("https://example.org/other-subject"), PREDICATE, rdf.createLiteral("x")));
        backendStore.add(GRAPH_1, singleTripleGraph());
        backendStore.add(GRAPH_2, other);
        final CountDownLatch readDone = new CountDownLatch(1);
        final CountDownLatch clearCommitted = new CountDownLatch(1);
        final AtomicReference<Throwable> clearFailure = new AtomicReference<>();
        final Thread clearer = new Thread(() -> {
          try {
            awaitUninterruptibly(readDone);
            backendTransactor.inTransaction(tx -> {
              tx.clear(GRAPH_2);
              return null;
            });
          } catch (RuntimeException e) {
            clearFailure.set(e);
          } finally {
            clearCommitted.countDown();
          }
        });
        clearer.start();

        Throwable outcome = null;
        try {
          backendTransactor.inTransaction(tx -> {
            try {
              reader.accept(tx);
            } finally {
              // a failing read must still release the clearer, or join() below never returns
              readDone.countDown();
            }
            awaitUninterruptibly(clearCommitted);
            return null;
          });
        } catch (RuntimeException e) {
          outcome = e;
        }
        clearer.join();
        assertThat(clearFailure.get()).isNull();
        assertThat(backendStore.count(GRAPH_2)).isZero();
        assertThat(backendStore.count(GRAPH_1)).isEqualTo(1L);
        return outcome;
      } finally {
        backendRepository.shutDown();
      }
    }

    /**
     * Seeds {@code GRAPH_1} with one triple about another subject, reads
     * {@code match(GRAPH_1, SUBJECT, *, *)} (nothing found), lets a second transaction clear
     * {@code GRAPH_1} and commit, then commits; returns what the first transaction ended with,
     * {@code null} for a commit.
     */
    private Throwable matchThenConcurrentClear(final Backend backend, final Path tempDir) throws InterruptedException {
      final Repository backendRepository = backend.create(tempDir);
      backendRepository.init();
      try {
        final GraphStoreRdf4j backendStore = new GraphStoreRdf4j(backendRepository);
        final DatasetTransactorRdf4j backendTransactor = new DatasetTransactorRdf4j(backendRepository);
        final Graph other = rdf.createGraph();
        other
            .add(rdf.createTriple(RDF4JIRI.of("https://example.org/other-subject"), PREDICATE, rdf.createLiteral("x")));
        backendStore.add(GRAPH_1, other);
        final CountDownLatch matched = new CountDownLatch(1);
        final CountDownLatch clearCommitted = new CountDownLatch(1);
        final AtomicReference<Throwable> clearFailure = new AtomicReference<>();
        final Thread clearer = new Thread(() -> {
          try {
            awaitUninterruptibly(matched);
            backendTransactor.inTransaction(tx -> {
              tx.clear(GRAPH_1);
              return null;
            });
          } catch (RuntimeException e) {
            clearFailure.set(e);
          } finally {
            clearCommitted.countDown();
          }
        });
        clearer.start();

        Throwable outcome = null;
        try {
          backendTransactor.inTransaction(tx -> {
            final long found = tx.match(GRAPH_1, SUBJECT, null, null).size();
            matched.countDown();
            awaitUninterruptibly(clearCommitted);
            assertThat(found).isZero();
            return null;
          });
        } catch (RuntimeException e) {
          outcome = e;
        }
        clearer.join();
        assertThat(clearFailure.get()).isNull();
        assertThat(backendStore.count(GRAPH_1)).isZero();
        return outcome;
      } finally {
        backendRepository.shutDown();
      }
    }
  }
}
