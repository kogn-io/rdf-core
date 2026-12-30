// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.rdf4j.dataset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.stream.Stream;

import org.eclipse.rdf4j.repository.Repository;
import org.eclipse.rdf4j.repository.sail.SailRepository;
import org.eclipse.rdf4j.sail.memory.MemoryStore;
import org.eclipse.rdf4j.sail.nativerdf.NativeStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import io.kogn.rdf.dataset.BindingSet;
import io.kogn.rdf.dataset.DatasetTx;
import io.kogn.rdf.dataset.RdfFormat;
import io.kogn.rdf.rdf4j.RDF4JFactory;
import io.kogn.rdf.terms.Graph;
import io.kogn.rdf.terms.IRI;
import io.kogn.rdf.terms.RDFTerm;
import io.kogn.rdf.terms.ReadableGraph;

/**
 * A SPARQL update stores terms {@code GraphStore#add} rejects (issue 312). A read that returns a
 * graph reports such a term as the state of the store it is, an {@link IllegalStateException}
 * naming the term, not as a defect of the call; {@code select}, which hands out single terms, and
 * the reads that convert nothing work.
 */
class UnreadableStoredTermTest {

  private static final String EX = "http://example.org/";
  private static final String XSD = "http://www.w3.org/2001/XMLSchema#";
  private static final String SELECT = "SELECT ?s ?p ?o WHERE { GRAPH ?g { ?s ?p ?o } }";
  private static final String CONSTRUCT = "CONSTRUCT { ?s ?p ?o } WHERE { GRAPH ?g { ?s ?p ?o } }";
  private static final RDF4JFactory RDF = new RDF4JFactory();
  private static final IRI GRAPH = RDF.createIRI(EX + "g");
  private static final IRI READABLE = RDF.createIRI(EX + "readable");
  private static final IRI PREDICATE = RDF.createIRI(EX + "p");

  @TempDir
  Path tmp;

  private Repository repository;

  /** The two sails the hosting adapter ships. */
  enum Backend {
    MEMORY(dir -> new SailRepository(new MemoryStore())), NATIVE(
        dir -> new SailRepository(new NativeStore(dir.toFile())));

    private final Function<Path, Repository> factory;

    Backend(final Function<Path, Repository> factory) {
      this.factory = factory;
    }
  }

  /**
   * The kinds of term RDF4J takes from an update and rejects on {@code add}: the SPARQL expression
   * creating one, the variable it is stored as, and what the message must name.
   */
  enum Stored {
    ILL_TYPED_INTEGER("\"abc\"^^<" + XSD + "integer>", "o", "\"abc\"^^<" + XSD + "integer>"), ILL_TYPED_DATE(
        "\"2020-13-45\"^^<" + XSD + "date>", "o", "\"2020-13-45\"^^<" + XSD + "date>"), LONG_LANGUAGE_TAG(
            "\"x\"@abcdefghijklmn", "o", "\"x\"@abcdefghijklmn"), LANGUAGE_TAG_WITH_SPACE(
                "STRLANG(\"x\", \"not a tag\")", "o", "\"x\"@not a tag"), DATATYPE_WITH_SPACE(
                    "STRDT(\"x\", IRI(\"" + EX + "a b\"))", "o", "\"x\"^^<" + EX + "a b>"), OBJECT_WITH_SPACE(
                        "IRI(\"" + EX + "a b\")", "o", EX + "a b"), OBJECT_WITH_SECOND_HASH("<" + EX + "a#b#c>", "o",
                            EX + "a#b#c"), BLANK_NODE_WITH_SPACE("BNODE(\"a b\")", "o", "_:a b"), SUBJECT_WITH_SPACE(
                                "IRI(\"" + EX + "a b\")", "s",
                                EX + "a b"), PREDICATE_WITH_SPACE("IRI(\"" + EX + "a b\")", "p", EX + "a b");

    private final String expression;
    private final String variable;
    private final String named;

    Stored(final String expression, final String variable, final String named) {
      this.expression = expression;
      this.variable = variable;
      this.named = named;
    }

    private String position() {
      return switch (variable) {
      case "s" -> "subject";
      case "p" -> "predicate";
      default -> "object";
      };
    }

    private String insert() {
      final String triple = Stream.of("s", "p", "o")
          .map(name -> name.equals(variable) ? "?x" : "<" + EX + name + ">")
          .reduce((left, right) -> left + " " + right)
          .orElseThrow();
      return "INSERT { GRAPH <" + EX + "g> { " + triple + " } } WHERE { BIND(" + expression + " AS ?x) }";
    }
  }

  /** Every read that returns a graph, on the standalone ports and on a transaction. */
  enum GraphRead {
    SNAPSHOT((repository, graph) -> new GraphStoreRdf4j(repository).snapshot(graph)), CONSTRUCT_QUERY(
        (repository, graph) -> new SparqlQueryRdf4j(repository).construct(CONSTRUCT)), TX_SNAPSHOT(
            inTransaction((tx, graph) -> tx.snapshot(graph))), TX_MATCH(
                inTransaction((tx, graph) -> tx.match(graph, null, null, null))), TX_CONSTRUCT(
                    inTransaction((tx, graph) -> tx.construct(CONSTRUCT)));

    private final BiFunction<Repository, IRI, ReadableGraph> read;

    GraphRead(final BiFunction<Repository, IRI, ReadableGraph> read) {
      this.read = read;
    }

    private static BiFunction<Repository, IRI, ReadableGraph> inTransaction(
        final BiFunction<DatasetTx, IRI, ReadableGraph> read) {
      return (repository, graph) -> new DatasetTransactorRdf4j(repository).inTransaction(tx -> read.apply(tx, graph));
    }
  }

  @AfterEach
  void tearDown() {
    repository.shutDown();
  }

  private void store(final Backend backend, final Stored stored) {
    repository = backend.factory.apply(tmp.resolve("store"));
    repository.init();
    new SparqlUpdateRdf4j(repository).update(stored.insert());
  }

  static Stream<Arguments> stored() {
    return Stream.of(Backend.values())
        .flatMap(backend -> Stream.of(Stored.values()).map(stored -> Arguments.of(backend, stored)));
  }

  @ParameterizedTest(name = "{1} on {0}")
  @MethodSource("stored")
  @DisplayName("every read returning a graph fails with an IllegalStateException naming the term and its position")
  void graphReadsNameTheTerm(final Backend backend, final Stored stored) {
    store(backend, stored);

    assertThat(GraphRead.values()).allSatisfy(read -> assertThatThrownBy(() -> read.read.apply(repository, GRAPH))
        .isExactlyInstanceOf(IllegalStateException.class)
        .hasMessageContaining(stored.named)
        .hasMessageContaining("(" + stored.position())
        .hasCauseInstanceOf(IllegalArgumentException.class));
  }

  @ParameterizedTest(name = "{1} on {0}")
  @MethodSource("stored")
  @DisplayName("select hands the term out as stored, on the port and in a transaction")
  void selectHandsOutTheTerm(final Backend backend, final Stored stored) {
    store(backend, stored);

    final List<BindingSet> rows = new SparqlQueryRdf4j(repository).select(SELECT).toList();
    final List<BindingSet> inTransaction = new DatasetTransactorRdf4j(repository)
        .inTransaction(tx -> tx.select(SELECT).toList());

    for (final List<BindingSet> found : List.of(rows, inTransaction)) {
      assertThat(found).hasSize(1);
      final RDFTerm term = found.getFirst().getValue(stored.variable).orElseThrow();
      assertThat(term.toString()).startsWith(stored.named);
    }
  }

  @ParameterizedTest(name = "{1} on {0}")
  @MethodSource("stored")
  @DisplayName("count, ask, contains and an export of every format do not fail on the term, and an update removes it")
  void readsWithoutConversionWork(final Backend backend, final Stored stored) {
    store(backend, stored);

    assertThat(new GraphStoreRdf4j(repository).count(GRAPH)).isEqualTo(1L);
    assertThat(new SparqlQueryRdf4j(repository).ask("ASK { GRAPH ?g { ?s ?p ?o } }")).isTrue();
    assertThat(
        new DatasetTransactorRdf4j(repository).<Boolean>inTransaction(tx -> tx.contains(GRAPH, null, null, null)))
        .isTrue();
    for (final RdfFormat format : RdfFormat.values()) {
      final ByteArrayOutputStream out = new ByteArrayOutputStream();
      new DatasetExportRdf4j(repository).export(out, format, GRAPH);
      assertThat(out.size()).as("%s", format).isPositive();
    }

    new SparqlUpdateRdf4j(repository).update("DELETE WHERE { GRAPH <" + EX + "g> { ?s ?p ?o } }");
    assertThat(new GraphStoreRdf4j(repository).snapshot(GRAPH).isEmpty()).isTrue();
  }

  @ParameterizedTest
  @EnumSource(Backend.class)
  @DisplayName("an export writes a forbidden character of an IRI percent-encoded, a literal and its tag as stored")
  void exportWritesTheTerm(final Backend backend) {
    store(backend, Stored.OBJECT_WITH_SPACE);
    new SparqlUpdateRdf4j(repository).update(Stored.ILL_TYPED_INTEGER.insert());
    new SparqlUpdateRdf4j(repository).update(Stored.LANGUAGE_TAG_WITH_SPACE.insert());
    final ByteArrayOutputStream out = new ByteArrayOutputStream();

    new DatasetExportRdf4j(repository).export(out, RdfFormat.NQUADS);

    assertThat(out.toString(StandardCharsets.UTF_8)).contains("<" + EX + "a%20b>")
        .contains(Stored.ILL_TYPED_INTEGER.named)
        .contains(Stored.LANGUAGE_TAG_WITH_SPACE.named);
  }

  @ParameterizedTest
  @EnumSource(Backend.class)
  @DisplayName("a match reads past the term if its pattern does not cover it, and an update removes it")
  void theRestStaysReadableAndTheTermRemovable(final Backend backend) {
    store(backend, Stored.ILL_TYPED_INTEGER);
    final Graph readable = RDF.createGraph();
    readable.add(READABLE, PREDICATE, RDF.createLiteral("x"));
    final GraphStoreRdf4j graphStore = new GraphStoreRdf4j(repository);
    graphStore.add(GRAPH, readable);

    assertThat(new DatasetTransactorRdf4j(repository).inTransaction(tx -> tx.match(GRAPH, READABLE, null, null)).size())
        .isEqualTo(1L);
    assertThatThrownBy(() -> graphStore.snapshot(GRAPH)).isExactlyInstanceOf(IllegalStateException.class);

    new SparqlUpdateRdf4j(repository).update("DELETE WHERE { GRAPH <" + EX + "g> { <" + EX + "s> ?p ?o } }");

    assertThat(graphStore.snapshot(GRAPH).size()).isEqualTo(1L);
  }

  @ParameterizedTest
  @EnumSource(Backend.class)
  @DisplayName("a graph whose IRI the backend rejects cannot be named in a call, a variable for the graph reaches it")
  void aGraphNamedByARejectedIRIIsReachedByVariable(final Backend backend) {
    store(backend, Stored.ILL_TYPED_INTEGER);
    final SparqlUpdateRdf4j update = new SparqlUpdateRdf4j(repository);
    update.update("DELETE WHERE { GRAPH ?g { ?s ?p ?o } }");
    update.update("INSERT { GRAPH ?g { <" + EX + "s> <" + EX + "p> 1 } } WHERE { BIND(IRI(\"" + EX + "a b\") AS ?g) }");
    final IRI rejected = RDF.createIRI(EX + "a b");

    assertThatThrownBy(() -> new GraphStoreRdf4j(repository).snapshot(rejected))
        .isExactlyInstanceOf(IllegalArgumentException.class);
    assertThat(new SparqlQueryRdf4j(repository).construct(CONSTRUCT).size()).isEqualTo(1L);

    update.update("DELETE WHERE { GRAPH ?g { ?s ?p ?o } }");
    assertThat(new GraphStoreRdf4j(repository).count()).isZero();
  }
}
