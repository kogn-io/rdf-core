// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.rdf4j.dataset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.stream.Stream;

import org.eclipse.rdf4j.repository.Repository;
import org.eclipse.rdf4j.repository.sail.SailRepository;
import org.eclipse.rdf4j.sail.memory.MemoryStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import io.kogn.rdf.dataset.DatasetTx;
import io.kogn.rdf.rdf4j.RDF4JFactory;
import io.kogn.rdf.rdf4j.RDF4JGraph;
import io.kogn.rdf.rdf4j.RDF4JIRI;
import io.kogn.rdf.terms.Graph;
import io.kogn.rdf.terms.IRI;
import io.kogn.rdf.terms.Literal;
import io.kogn.rdf.terms.RDFTerm;
import io.kogn.rdf.terms.SimpleGraph;

/**
 * A foreign {@link Literal} can carry the RDF 1.2 datatype {@code rdf:dirLangString} next to a
 * language tag, although the data model has no such literal. Every operation taking terms rejects
 * it, instead of treating it as the literal without a direction, which is another term.
 */
class ForeignDirectionalLiteralTest {

  private static final IRI GRAPH = RDF4JIRI.of("https://example.org/graph/1");
  private static final IRI SUBJECT = RDF4JIRI.of("https://example.org/s");
  private static final IRI PREDICATE = RDF4JIRI.of("https://example.org/p");
  private static final RDFTerm DIRECTIONAL = new DirectionalLiteral();
  private static final Map<String, RDFTerm> BINDINGS = Map.of("o", DIRECTIONAL);
  private static final String PATTERN = "{ GRAPH <" + GRAPH.getIRIString() + "> { ?s ?p ?o } }";
  private static final String SELECT = "SELECT * WHERE " + PATTERN;
  private static final String CONSTRUCT = "CONSTRUCT { ?s ?p ?o } WHERE " + PATTERN;
  private static final String ASK = "ASK " + PATTERN;
  private static final String DELETE = "DELETE " + PATTERN + " WHERE " + PATTERN;

  private Repository repository;

  /** A literal of a foreign implementation; the factories of this library refuse the datatype. */
  private static final class DirectionalLiteral implements Literal {
    @Override
    public String getLexicalForm() {
      return "x";
    }

    @Override
    public IRI getDatatype() {
      return RDF4JIRI.of("http://www.w3.org/1999/02/22-rdf-syntax-ns#dirLangString");
    }

    @Override
    public Optional<String> getLanguageTag() {
      return Optional.of("en");
    }

    @Override
    public String ntriplesString() {
      return "\"x\"@en--ltr";
    }
  }

  @BeforeEach
  void setUp() {
    repository = new SailRepository(new MemoryStore());
    repository.init();
    // the literal without the direction, which none of the operations may touch or find
    final Graph withoutDirection = new RDF4JGraph();
    withoutDirection.add(SUBJECT, PREDICATE, new RDF4JFactory().createLiteral("x", "en"));
    new GraphStoreRdf4j(repository).add(GRAPH, withoutDirection);
  }

  @AfterEach
  void tearDown() {
    repository.shutDown();
  }

  private static Graph directionalTriple() {
    final Graph graph = new SimpleGraph();
    graph.add(SUBJECT, PREDICATE, DIRECTIONAL);
    return graph;
  }

  private static Arguments operation(final String name, final Consumer<Repository> operation) {
    return Arguments.of(name, operation);
  }

  private static Arguments onTransaction(final String name, final Consumer<DatasetTx> operation) {
    return Arguments.of("DatasetTx." + name,
        (Consumer<Repository>) r -> new DatasetTransactorRdf4j(r).inTransaction(tx -> {
          operation.accept(tx);
          return null;
        }));
  }

  static Stream<Arguments> operationsTakingATerm() {
    return Stream.of(operation("GraphStore.add", r -> new GraphStoreRdf4j(r).add(GRAPH, directionalTriple())),
        operation("GraphStore.remove", r -> new GraphStoreRdf4j(r).remove(GRAPH, directionalTriple())),
        operation("select", r -> new SparqlQueryRdf4j(r).select(SELECT, BINDINGS)),
        operation("construct", r -> new SparqlQueryRdf4j(r).construct(CONSTRUCT, BINDINGS)),
        operation("ask", r -> new SparqlQueryRdf4j(r).ask(ASK, BINDINGS)),
        operation("update", r -> new SparqlUpdateRdf4j(r).update(DELETE, BINDINGS)),
        onTransaction("add", tx -> tx.add(GRAPH, directionalTriple())),
        onTransaction("remove", tx -> tx.remove(GRAPH, directionalTriple())),
        onTransaction("contains", tx -> tx.contains(GRAPH, SUBJECT, PREDICATE, DIRECTIONAL)),
        onTransaction("match", tx -> tx.match(GRAPH, SUBJECT, PREDICATE, DIRECTIONAL)),
        onTransaction("select", tx -> tx.select(SELECT, BINDINGS)),
        onTransaction("construct", tx -> tx.construct(CONSTRUCT, BINDINGS)),
        onTransaction("ask", tx -> tx.ask(ASK, BINDINGS)), onTransaction("update", tx -> tx.update(DELETE, BINDINGS)),
        operation("RDF4JGraph.add", r -> new RDF4JGraph().add(SUBJECT, PREDICATE, DIRECTIONAL)),
        operation("RDF4JFactory.createTriple", r -> new RDF4JFactory().createTriple(SUBJECT, PREDICATE, DIRECTIONAL)));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("operationsTakingATerm")
  @DisplayName("a foreign directional literal is an IllegalArgumentException and leaves the store alone")
  void foreignDirectionalLiteralIsRejected(final String name, final Consumer<Repository> operation) {
    assertThatThrownBy(() -> operation.accept(repository)).isExactlyInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("directional language string");
    assertThat(new GraphStoreRdf4j(repository).count()).isEqualTo(1L);
  }
}
