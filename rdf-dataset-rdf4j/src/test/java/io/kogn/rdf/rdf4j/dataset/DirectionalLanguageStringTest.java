// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.rdf4j.dataset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.function.Consumer;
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

import io.kogn.rdf.dataset.DatasetTx;
import io.kogn.rdf.dataset.GraphStore;
import io.kogn.rdf.dataset.RdfFormat;
import io.kogn.rdf.dataset.SparqlQuery;
import io.kogn.rdf.rdf4j.RDF4JFactory;
import io.kogn.rdf.terms.Graph;
import io.kogn.rdf.terms.IRI;
import io.kogn.rdf.terms.Literal;

/**
 * A SPARQL update can store an RDF 1.2 directional language string, which the port data model
 * cannot represent. Every read that converts into the data model rejects it the way it rejects a
 * triple term, instead of handing out the literal without its direction; reads that convert
 * nothing, the export and the ways to remove it keep working.
 */
class DirectionalLanguageStringTest {

  private static final String EX = "http://example.org/";
  private static final String TRIPLE = "<" + EX + "s> <" + EX + "p> \"x\"@en--ltr";
  private static final String IN_GRAPH = "{ GRAPH <" + EX + "g> { " + TRIPLE + " } }";
  private static final String SELECT = "SELECT ?o WHERE { GRAPH ?g { ?s ?p ?o } }";
  private static final String CONSTRUCT = "CONSTRUCT { ?s ?p ?o } WHERE { GRAPH ?g { ?s ?p ?o } }";
  private static final RDF4JFactory RDF = new RDF4JFactory();
  private static final IRI GRAPH = RDF.createIRI(EX + "g");
  private static final IRI SUBJECT = RDF.createIRI(EX + "s");
  private static final IRI PREDICATE = RDF.createIRI(EX + "p");
  private static final Literal WITHOUT_DIRECTION = RDF.createLiteral("x", "en");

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

  @AfterEach
  void tearDown() {
    repository.shutDown();
  }

  private void storeByInsert(final Backend backend) {
    repository = backend.factory.apply(tmp.resolve("store"));
    repository.init();
    new SparqlUpdateRdf4j(repository).update("INSERT DATA " + IN_GRAPH);
  }

  private void storeByLoad(final Backend backend) throws IOException {
    repository = backend.factory.apply(tmp.resolve("store"));
    repository.init();
    final Path document = Files.writeString(tmp.resolve("document.ttl"), TRIPLE + " .");
    new SparqlUpdateRdf4j(repository).update("LOAD <" + document.toUri() + "> INTO GRAPH <" + EX + "g>");
  }

  private <T> T inTransaction(final Function<DatasetTx, T> work) {
    return new DatasetTransactorRdf4j(repository).inTransaction(work);
  }

  /** Every read that converts a stored term, on the standalone ports and on a transaction. */
  static Stream<Arguments> convertingReads() {
    final Map<String, Consumer<DirectionalLanguageStringTest>> reads = Map.ofEntries(
        Map.entry("GraphStore.snapshot", test -> graphStore(test).snapshot(GRAPH)),
        Map.entry("SparqlQuery.select", test -> sparqlQuery(test).select(SELECT)),
        Map.entry("SparqlQuery.construct", test -> sparqlQuery(test).construct(CONSTRUCT)),
        Map.entry("DatasetTx.snapshot", test -> test.inTransaction(tx -> tx.snapshot(GRAPH))),
        Map.entry("DatasetTx.match", test -> test.inTransaction(tx -> tx.match(GRAPH, SUBJECT, null, null))),
        Map.entry("DatasetTx.select", test -> test.inTransaction(tx -> tx.select(SELECT))),
        Map.entry("DatasetTx.construct", test -> test.inTransaction(tx -> tx.construct(CONSTRUCT))));
    return Stream.of(Backend.values())
        .flatMap(backend -> reads.entrySet()
            .stream()
            .sorted(Map.Entry.comparingByKey())
            .map(read -> Arguments.of(read.getKey(), backend, read.getValue())));
  }

  private static GraphStore graphStore(final DirectionalLanguageStringTest test) {
    return new GraphStoreRdf4j(test.repository);
  }

  private static SparqlQuery sparqlQuery(final DirectionalLanguageStringTest test) {
    return new SparqlQueryRdf4j(test.repository);
  }

  @ParameterizedTest(name = "{0} on {1}")
  @MethodSource("convertingReads")
  @DisplayName("a read into the data model rejects a stored directional language string")
  void convertingReadIsRejected(final String name, final Backend backend,
      final Consumer<DirectionalLanguageStringTest> read) {
    storeByInsert(backend);

    assertThatThrownBy(() -> read.accept(this)).isExactlyInstanceOf(IllegalStateException.class)
        .hasMessageContaining("directional language string");
  }

  @ParameterizedTest
  @EnumSource(Backend.class)
  @DisplayName("a directional language string that came in through LOAD is rejected the same way")
  void loadedLiteralIsRejected(final Backend backend) throws IOException {
    storeByLoad(backend);

    assertThatThrownBy(() -> graphStore(this).snapshot(GRAPH)).isExactlyInstanceOf(IllegalStateException.class)
        .hasMessageContaining("directional language string");
  }

  @ParameterizedTest
  @EnumSource(Backend.class)
  @DisplayName("reads that convert no term are unaffected; the literal without the direction is another term")
  void readsWithoutConversionAreUnaffected(final Backend backend) {
    storeByInsert(backend);

    assertThat(graphStore(this).count(GRAPH)).isEqualTo(1L);
    assertThat(sparqlQuery(this).ask("ASK { GRAPH ?g { ?s ?p ?o } }")).isTrue();
    assertThat(this.<Boolean>inTransaction(tx -> tx.contains(GRAPH, SUBJECT, PREDICATE, null))).isTrue();
    assertThat(this.<Boolean>inTransaction(tx -> tx.contains(GRAPH, SUBJECT, PREDICATE, WITHOUT_DIRECTION))).isFalse();
    assertThat(inTransaction(tx -> tx.match(GRAPH, SUBJECT, PREDICATE, WITHOUT_DIRECTION)).isEmpty()).isTrue();
  }

  @ParameterizedTest
  @EnumSource(Backend.class)
  @DisplayName("DatasetExport writes the literal with its direction")
  void exportWritesTheDirection(final Backend backend) {
    storeByInsert(backend);
    final ByteArrayOutputStream out = new ByteArrayOutputStream();

    new DatasetExportRdf4j(repository).export(out, RdfFormat.NQUADS);

    assertThat(out.toString(StandardCharsets.UTF_8)).contains("\"x\"@en--ltr");
  }

  @ParameterizedTest
  @EnumSource(Backend.class)
  @DisplayName("GraphStore.remove of the literal without the direction leaves the stored one alone")
  void removeWithoutTheDirectionRemovesNothing(final Backend backend) {
    storeByInsert(backend);
    final Graph withoutDirection = RDF.createGraph();
    withoutDirection.add(SUBJECT, PREDICATE, WITHOUT_DIRECTION);

    assertThat(graphStore(this).remove(GRAPH, withoutDirection)).isZero();
    assertThat(graphStore(this).count(GRAPH)).isEqualTo(1L);
  }

  /** The ways to get rid of the content; each leaves a graph that can be read again. */
  static Stream<Arguments> removals() {
    final Map<String, Consumer<DirectionalLanguageStringTest>> removals = Map.of("DELETE DATA",
        test -> new SparqlUpdateRdf4j(test.repository).update("DELETE DATA " + IN_GRAPH), "DELETE WHERE",
        test -> new SparqlUpdateRdf4j(test.repository)
            .update("DELETE WHERE { GRAPH <" + EX + "g> { <" + EX + "s> ?p ?o } }"),
        "DELETE WHERE on a transaction", test -> test.inTransaction(tx -> {
          tx.update("DELETE WHERE { GRAPH <" + EX + "g> { <" + EX + "s> ?p ?o } }");
          return null;
        }), "GraphStore.clear", test -> graphStore(test).clear(GRAPH));
    return Stream.of(Backend.values())
        .flatMap(backend -> removals.entrySet()
            .stream()
            .sorted(Map.Entry.comparingByKey())
            .map(removal -> Arguments.of(removal.getKey(), backend, removal.getValue())));
  }

  @ParameterizedTest(name = "{0} on {1}")
  @MethodSource("removals")
  @DisplayName("the content can still be removed, after which the graph reads again")
  void contentCanBeRemoved(final String name, final Backend backend,
      final Consumer<DirectionalLanguageStringTest> removal) {
    storeByInsert(backend);

    removal.accept(this);

    assertThat(graphStore(this).snapshot(GRAPH).isEmpty()).isTrue();
  }
}
