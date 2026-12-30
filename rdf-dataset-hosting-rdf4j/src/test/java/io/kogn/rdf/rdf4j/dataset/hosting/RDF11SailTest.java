// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.rdf4j.dataset.hosting;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Stream;

import org.eclipse.rdf4j.common.transaction.IsolationLevels;
import org.eclipse.rdf4j.model.Literal;
import org.eclipse.rdf4j.model.Statement;
import org.eclipse.rdf4j.model.Value;
import org.eclipse.rdf4j.model.ValueFactory;
import org.eclipse.rdf4j.model.impl.SimpleValueFactory;
import org.eclipse.rdf4j.repository.Repository;
import org.eclipse.rdf4j.repository.RepositoryConnection;
import org.eclipse.rdf4j.repository.sail.SailRepository;
import org.eclipse.rdf4j.repository.util.Repositories;
import org.eclipse.rdf4j.sail.Sail;
import org.eclipse.rdf4j.sail.SailConnection;
import org.eclipse.rdf4j.sail.memory.MemoryStore;
import org.eclipse.rdf4j.sail.nativerdf.NativeStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import io.kogn.rdf.dataset.DatasetExport;
import io.kogn.rdf.dataset.RdfFormat;
import io.kogn.rdf.dataset.SparqlEvaluationException;
import io.kogn.rdf.dataset.hosting.DatasetHandle;
import io.kogn.rdf.dataset.hosting.DatasetId;
import io.kogn.rdf.dataset.hosting.DatasetStoreConfig;
import io.kogn.rdf.dataset.hosting.DatasetStoreConfig.Persistence;
import io.kogn.rdf.rdf4j.RDF4JIRI;
import io.kogn.rdf.rdf4j.dataset.DatasetExportRdf4j;
import io.kogn.rdf.rdf4j.dataset.DatasetTransactorRdf4j;
import io.kogn.rdf.rdf4j.dataset.GraphStoreRdf4j;
import io.kogn.rdf.rdf4j.dataset.SparqlUpdateRdf4j;
import io.kogn.rdf.terms.Graph;
import io.kogn.rdf.terms.IRI;
import io.kogn.rdf.terms.SimpleGraph;
import io.kogn.rdf.terms.SimpleRdf;

/**
 * A store the hosting adapter builds refuses the RDF 1.2 terms the port data model cannot represent
 * on every way in, and still lets go of the ones an earlier version stored.
 */
class RDF11SailTest {

  private static final String EX = "http://example.org/";
  private static final IRI GRAPH = RDF4JIRI.of(EX + "g");
  private static final IRI LEGACY = RDF4JIRI.of(EX + "legacy");
  private static final String PRESENT = "INSERT DATA { GRAPH <" + EX + "g> { <" + EX + "present> <" + EX + "p> 1 } }";
  private static final ValueFactory VALUES = SimpleValueFactory.getInstance();

  @TempDir
  Path tmp;

  private Sail store;
  private Repository repository;
  private DatasetLifecycleRdf4j lifecycle;

  /** The two stores the hosting adapter builds. */
  enum Store {
    MEMORY(Persistence.IN_MEMORY, dir -> new MemoryStore()), NATIVE(Persistence.PERSISTENT,
        dir -> new NativeStore(dir.toFile()));

    private final Persistence persistence;
    private final Function<Path, Sail> factory;

    Store(final Persistence persistence, final Function<Path, Sail> factory) {
      this.persistence = persistence;
      this.factory = factory;
    }
  }

  /** The two kinds of content outside the data model, each in the forms a write can state it. */
  enum Content {
    TRIPLE_TERM("triple term", "<" + EX + "s> <" + EX + "p> <<( <" + EX + "a> <" + EX + "b> <" + EX + "c> )>>",
        "TRIPLE(<" + EX + "a>, <" + EX + "b>, <" + EX + "c>)",
        VALUES.createTripleTerm(VALUES.createIRI(EX + "a"), VALUES.createIRI(EX + "b"),
            VALUES.createIRI(EX + "c"))), REIFIED_TRIPLE("triple term",
                "<< <" + EX + "s> <" + EX + "p> <" + EX + "c> >> <" + EX + "q> 1",
                "TRIPLE(<" + EX + "s>, <" + EX + "p>, TRIPLE(<" + EX + "a>, <" + EX + "b>, <" + EX + "c>))",
                VALUES.createTripleTerm(VALUES.createIRI(EX + "s"), VALUES.createIRI(EX + "p"),
                    VALUES.createTripleTerm(VALUES.createIRI(EX + "a"), VALUES.createIRI(EX + "b"),
                        VALUES.createIRI(EX + "c")))), DIRECTIONAL("directional language string",
                            "<" + EX + "s> <" + EX + "p> \"x\"@en--ltr", "STRLANGDIR(\"x\", \"en\", \"ltr\")",
                            VALUES.createLiteral("x", "en", Literal.BaseDirection.LTR));

    private final String kind;
    private final String triples;
    private final String expression;
    private final Value value;

    Content(final String kind, final String triples, final String expression, final Value value) {
      this.kind = kind;
      this.triples = triples;
      this.expression = expression;
      this.value = value;
    }
  }

  @AfterEach
  void tearDown() {
    if (repository != null) {
      repository.shutDown();
    }
    if (lifecycle != null) {
      lifecycle.shutDownAll();
    }
  }

  private void open(final Store kind) {
    store = kind.factory.apply(tmp.resolve("store"));
    repository = new OneShotSailRepository(new RDF11Sail(store));
    repository.init();
    update(PRESENT);
  }

  /** Stores content the way a version without the check did: straight into the store beneath it. */
  private void openWithLegacy(final Store kind, final Content content) {
    open(kind);
    Repositories.consume(new SailRepository(store),
        conn -> conn.prepareUpdate("INSERT DATA { GRAPH <" + EX + "legacy> { " + content.triples + " } }").execute());
  }

  private void update(final String sparql) {
    new SparqlUpdateRdf4j(repository).update(sparql);
  }

  private long count(final IRI graph) {
    return new GraphStoreRdf4j(repository).count(graph);
  }

  private String document(final Content content) throws IOException {
    return Files
        .writeString(tmp.resolve("document.ttl"), "<" + EX + "first> <" + EX + "p> 1 . " + content.triples + " .")
        .toUri()
        .toString();
  }

  static Stream<Arguments> updates() {
    final Map<String, Function<Content, String>> updates = Map.of("INSERT DATA",
        content -> "INSERT DATA { GRAPH <" + EX + "g> { <" + EX + "first> <" + EX + "p> 1 . " + content.triples
            + " } }",
        "INSERT DATA into the default graph", content -> "INSERT DATA { " + content.triples + " }", "INSERT WHERE",
        content -> "INSERT { GRAPH <"
            + EX + "g> { <" + EX + "s> <" + EX + "p> ?o } } WHERE { BIND(" + content.expression + " AS ?o) }",
        "DELETE INSERT WHERE",
        content -> "DELETE { GRAPH <" + EX + "g> { ?s ?p ?old } } INSERT { GRAPH <" + EX
            + "g> { ?s ?p ?o } } WHERE { GRAPH <" + EX + "g> { ?s ?p ?old } BIND(" + content.expression + " AS ?o) }",
        "a sequence whose second update is rejected", content -> "INSERT DATA { GRAPH <" + EX + "g> { <" + EX
            + "first> <" + EX + "p> 1 } } ; INSERT DATA { GRAPH <" + EX + "g> { " + content.triples + " } }");
    return combined(updates);
  }

  static Stream<Arguments> copies() {
    final String from = " <" + EX + "legacy> TO <" + EX + "g>";
    return combined(Map.of("ADD", "ADD" + from, "ADD SILENT", "ADD SILENT" + from, "COPY", "COPY" + from, "COPY SILENT",
        "COPY SILENT" + from, "MOVE", "MOVE" + from, "MOVE SILENT", "MOVE SILENT" + from, "INSERT WHERE",
        "INSERT { GRAPH <" + EX + "g> { ?s ?p ?o } } WHERE { GRAPH <" + EX + "legacy> { ?s ?p ?o } }"));
  }

  static Stream<Arguments> removals() {
    return combined(Map.of("DELETE DATA",
        (Function<Content, String>) content -> "DELETE DATA { GRAPH <" + EX + "legacy> { " + content.triples + " } }",
        "DELETE WHERE", content -> "DELETE WHERE { GRAPH <" + EX + "legacy> { ?s ?p ?o } }", "CLEAR",
        content -> "CLEAR GRAPH <" + EX + "legacy>"))
        // the reifier is a blank node, which DELETE DATA cannot name
        .filter(
            arguments -> !("DELETE DATA".equals(arguments.get()[0]) && arguments.get()[2] == Content.REIFIED_TRIPLE));
  }

  private static Stream<Arguments> combined(final Map<String, ?> ways) {
    return Stream.of(Store.values())
        .flatMap(store -> Stream.of(Content.values())
            .flatMap(content -> ways.entrySet()
                .stream()
                .sorted(Map.Entry.comparingByKey())
                .map(way -> Arguments.of(way.getKey(), store, content, way.getValue()))));
  }

  private void assertRejected(final String sparql, final Content content) {
    assertThatThrownBy(() -> update(sparql)).isExactlyInstanceOf(SparqlEvaluationException.class)
        .hasMessageContaining("RDF 1.2 " + content.kind);
  }

  private void assertOnlyPresentContent() {
    assertThat(count(GRAPH)).isEqualTo(1L);
    Repositories
        .consume(repository,
            conn -> assertThat(conn.hasStatement(VALUES.createIRI(EX + "present"), null,
                VALUES.createLiteral("1", VALUES.createIRI("http://www.w3.org/2001/XMLSchema#integer")), false))
                .isTrue());
  }

  @ParameterizedTest(name = "{0}, {2} on {1}")
  @MethodSource("updates")
  @DisplayName("an update that would store the content is rejected and changes nothing")
  void updateIsRejected(final String name, final Store kind, final Content content,
      final Function<Content, String> sparql) {
    open(kind);

    assertRejected(sparql.apply(content), content);

    assertOnlyPresentContent();
    assertThat(Repositories.<Long>get(repository, conn -> conn.size())).isEqualTo(1L);
  }

  @ParameterizedTest(name = "{0}, {2} on {1}")
  @MethodSource("updates")
  @DisplayName("the rejection inside a transaction rolls the whole transaction back")
  void updateInTransactionIsRejected(final String name, final Store kind, final Content content,
      final Function<Content, String> sparql) {
    open(kind);

    assertThatThrownBy(() -> new DatasetTransactorRdf4j(repository).inTransaction(tx -> {
      tx.update("INSERT DATA { GRAPH <" + EX + "g> { <" + EX + "earlier> <" + EX + "p> 1 } }");
      tx.update(sparql.apply(content));
      return null;
    })).isExactlyInstanceOf(SparqlEvaluationException.class).hasMessageContaining("RDF 1.2 " + content.kind);

    assertOnlyPresentContent();
  }

  static Stream<Arguments> loads() {
    return combined(Map.of("LOAD", "LOAD <%s> INTO GRAPH <" + EX + "g>", "LOAD SILENT",
        "LOAD SILENT <%s> INTO GRAPH <" + EX + "g>"));
  }

  @ParameterizedTest(name = "{0}, {2} on {1}")
  @MethodSource("loads")
  @DisplayName("LOAD of a document with the content is rejected as a whole; SILENT does not hide it")
  void loadIsRejected(final String name, final Store kind, final Content content, final String sparql)
      throws IOException {
    open(kind);

    assertRejected(sparql.formatted(document(content)), content);

    assertOnlyPresentContent();
  }

  @ParameterizedTest(name = "{0}, {2} on {1}")
  @MethodSource("copies")
  @DisplayName("copying content stored earlier into another graph is rejected; both graphs keep what they hold")
  void copyOfLegacyContentIsRejected(final String name, final Store kind, final Content content, final String sparql) {
    openWithLegacy(kind, content);
    final long legacy = count(LEGACY);

    assertRejected(sparql, content);

    assertOnlyPresentContent();
    assertThat(count(LEGACY)).isEqualTo(legacy).isPositive();
  }

  @ParameterizedTest(name = "{0}, {2} on {1}")
  @MethodSource("removals")
  @DisplayName("content stored earlier can still be removed")
  void legacyContentCanBeRemoved(final String name, final Store kind, final Content content,
      final Function<Content, String> sparql) {
    openWithLegacy(kind, content);

    update(sparql.apply(content));

    assertThat(count(LEGACY)).isZero();
    assertOnlyPresentContent();
  }

  static Stream<Arguments> repositoryWrites() {
    return Stream.of(Store.values())
        .flatMap(store -> Stream.of(Content.values()).map(content -> Arguments.of(store, content)));
  }

  @ParameterizedTest(name = "{1} on {0}")
  @MethodSource("repositoryWrites")
  @DisplayName("a write through the repository connection is rejected, one statement or many")
  void repositoryAddIsRejected(final Store kind, final Content content) {
    open(kind);
    final Statement statement = VALUES.createStatement(VALUES.createIRI(EX + "s"), VALUES.createIRI(EX + "p"),
        content.value, VALUES.createIRI(EX + "g"));

    try (RepositoryConnection conn = repository.getConnection()) {
      assertThatThrownBy(() -> conn.add(statement)).hasMessageContaining(content.kind);
      assertThatThrownBy(() -> conn.add(List.of(statement))).hasMessageContaining(content.kind);
    }

    assertOnlyPresentContent();
  }

  @ParameterizedTest(name = "{1} on {0}")
  @MethodSource("repositoryWrites")
  @DisplayName("a hosted dataset rejects the content")
  void hostedDatasetRejectsTheContent(final Store kind, final Content content) {
    lifecycle = new DatasetLifecycleRdf4j(new DatasetStoreConfig(kind.persistence), tmp.resolve("hosted"));
    try (DatasetHandle dataset = lifecycle.acquire(new DatasetId("d"))) {
      dataset.sparqlUpdate().update(PRESENT);

      assertThatThrownBy(
          () -> dataset.sparqlUpdate().update("INSERT DATA { GRAPH <" + EX + "g> { " + content.triples + " } }"))
          .isExactlyInstanceOf(SparqlEvaluationException.class)
          .hasMessageContaining(content.kind);

      assertThat(dataset.graphStore().snapshot(GRAPH).size()).isEqualTo(1L);
    }
  }

  @ParameterizedTest
  @EnumSource(Content.class)
  @DisplayName("a persistent dataset that already holds the content opens, exports it and can remove it")
  void persistentDatasetWithLegacyContent(final Content content) {
    final Path root = tmp.resolve("hosted");
    final DatasetId id = new DatasetId("d");
    final Repository earlier = new SailRepository(new NativeStore(new DatasetStorage(root).directoryOf(id)));
    Repositories.consume(earlier,
        conn -> conn.prepareUpdate("INSERT DATA { GRAPH <" + EX + "legacy> { " + content.triples + " } }").execute());
    earlier.shutDown();
    lifecycle = new DatasetLifecycleRdf4j(new DatasetStoreConfig(Persistence.PERSISTENT), root);

    try (DatasetHandle dataset = lifecycle.acquire(id)) {
      assertThat(exported(dataset.datasetExport())).contains(content == Content.DIRECTIONAL ? "@en--ltr" : "<<(");
      dataset.graphStore().clear(LEGACY);
      assertThat(dataset.graphStore().snapshot(LEGACY).isEmpty()).isTrue();
    }
  }

  @ParameterizedTest
  @EnumSource(Store.class)
  @DisplayName("a hosted dataset stores an ill-typed literal, which is RDF 1.1, and names it when read into a graph")
  void hostedDatasetTakesAnIllTypedLiteral(final Store kind) {
    lifecycle = new DatasetLifecycleRdf4j(new DatasetStoreConfig(kind.persistence), tmp.resolve("hosted"));
    try (DatasetHandle dataset = lifecycle.acquire(new DatasetId("d"))) {
      dataset.sparqlUpdate()
          .update("INSERT DATA { GRAPH <" + EX + "g> { <" + EX + "s> <" + EX
              + "p> \"abc\"^^<http://www.w3.org/2001/XMLSchema#integer> } }");

      assertThatThrownBy(() -> dataset.graphStore().snapshot(GRAPH)).isExactlyInstanceOf(IllegalStateException.class)
          .hasMessageContaining("\"abc\"^^");
      assertThat(dataset.sparqlQuery().select("SELECT ?o { GRAPH ?g { ?s ?p ?o } }")).hasSize(1);
    }
  }

  /** Language tags RDF4J's NativeStore reads back as a language and a base direction, on both stores. */
  static Stream<Arguments> suffixedTags() {
    return Stream.of(Store.values())
        .flatMap(store -> Stream.of("en--ltr", "en--rtl", "EN--ltr", "--ltr").map(tag -> Arguments.of(store, tag)));
  }

  /** Without the tag that is a direction alone, which a NativeStore stores but cannot read back. */
  static Stream<Arguments> readableSuffixedTags() {
    return suffixedTags().filter(arguments -> !"--ltr".equals(arguments.get()[1]));
  }

  private static String insertWithTag(final String tag, final String graph) {
    return "INSERT { GRAPH <" + EX + graph + "> { <" + EX + "s> <" + EX + "p> ?o } } WHERE { BIND(STRLANG(\"x\", \""
        + tag + "\") AS ?o) }";
  }

  @ParameterizedTest(name = "{1} on {0}")
  @MethodSource("suffixedTags")
  @DisplayName("a language tag that ends in a base direction is rejected like the directional language string it is read back as")
  void languageTagWithDirectionIsRejected(final Store kind, final String tag) {
    open(kind);

    assertThatThrownBy(() -> update(insertWithTag(tag, "g"))).isExactlyInstanceOf(SparqlEvaluationException.class)
        .hasMessageContaining("RDF 1.2 directional language string")
        .hasMessageContaining(tag);
    assertThatThrownBy(() -> new DatasetTransactorRdf4j(repository).inTransaction(tx -> {
      tx.update("INSERT DATA { GRAPH <" + EX + "g> { <" + EX + "earlier> <" + EX + "p> 1 } }");
      tx.update(insertWithTag(tag, "g"));
      return null;
    })).isExactlyInstanceOf(SparqlEvaluationException.class)
        .hasMessageContaining("RDF 1.2 directional language string");

    assertOnlyPresentContent();
  }

  @ParameterizedTest(name = "{1} on {0}")
  @MethodSource("suffixedTags")
  @DisplayName("a language tag that ends in a base direction is rejected through the repository connection")
  void repositoryAddOfLanguageTagWithDirectionIsRejected(final Store kind, final String tag) {
    open(kind);
    final Statement statement = VALUES.createStatement(VALUES.createIRI(EX + "s"), VALUES.createIRI(EX + "p"),
        VALUES.createLiteral("x", tag), VALUES.createIRI(EX + "g"));

    try (RepositoryConnection conn = repository.getConnection()) {
      assertThatThrownBy(() -> conn.add(statement)).hasMessageContaining("directional language string");
      assertThatThrownBy(() -> conn.add(List.of(statement))).hasMessageContaining("directional language string");
    }

    assertOnlyPresentContent();
  }

  @ParameterizedTest(name = "{1} on {0}")
  @MethodSource("readableSuffixedTags")
  @DisplayName("a language tag with a base direction stored earlier is not copied, and can be removed")
  void legacyLanguageTagWithDirection(final Store kind, final String tag) {
    open(kind);
    Repositories.consume(new SailRepository(store), conn -> conn.prepareUpdate(insertWithTag(tag, "legacy")).execute());

    assertThatThrownBy(() -> update("COPY SILENT <" + EX + "legacy> TO <" + EX + "g>"))
        .isExactlyInstanceOf(SparqlEvaluationException.class)
        .hasMessageContaining("directional language string");
    assertOnlyPresentContent();
    assertThat(count(LEGACY)).isEqualTo(1L);

    update("DELETE DATA { GRAPH <" + EX + "legacy> { <" + EX + "s> <" + EX + "p> \"x\"@" + tag + " } }");
    assertThat(count(LEGACY)).isEqualTo(1L);
    update("DELETE WHERE { GRAPH <" + EX + "legacy> { ?s ?p ?o } }");
    assertThat(count(LEGACY)).isZero();
  }

  @ParameterizedTest
  @EnumSource(Store.class)
  @DisplayName("a tag that is a base direction alone, stored earlier, goes when its graph is cleared")
  void legacyDirectionAloneIsCleared(final Store kind) {
    open(kind);
    Repositories.consume(new SailRepository(store),
        conn -> conn.prepareUpdate(insertWithTag("--ltr", "legacy")).execute());

    new GraphStoreRdf4j(repository).clear(LEGACY);

    assertThat(count(LEGACY)).isZero();
    assertOnlyPresentContent();
  }

  @ParameterizedTest(name = "{1} on {0}")
  @MethodSource("suffixedTags")
  @DisplayName("the graph operations of a hosted dataset refuse such a tag as an invalid one, before the store sees it")
  void graphOperationsRefuseLanguageTagWithDirection(final Store kind, final String tag) {
    lifecycle = new DatasetLifecycleRdf4j(new DatasetStoreConfig(kind.persistence), tmp.resolve("hosted"));
    final Graph graph = new SimpleGraph();
    graph.add(new SimpleRdf().createTriple(RDF4JIRI.of(EX + "s"), RDF4JIRI.of(EX + "p"),
        new SimpleRdf().createLiteral("x", tag)));
    try (DatasetHandle dataset = lifecycle.acquire(new DatasetId("d"))) {
      assertThatThrownBy(() -> dataset.graphStore().add(GRAPH, graph))
          .isExactlyInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> dataset.transactor().inTransaction(tx -> {
        tx.add(GRAPH, graph);
        return null;
      })).isExactlyInstanceOf(IllegalArgumentException.class);

      assertThat(dataset.graphStore().count()).isZero();
    }
  }

  @ParameterizedTest
  @EnumSource(Store.class)
  @DisplayName("an invalid language tag without a base direction is stored as it is: --LTR in capitals is none to RDF4J")
  void hostedDatasetTakesAnInvalidLanguageTag(final Store kind) {
    lifecycle = new DatasetLifecycleRdf4j(new DatasetStoreConfig(kind.persistence), tmp.resolve("hosted"));
    try (DatasetHandle dataset = lifecycle.acquire(new DatasetId("d"))) {
      dataset.sparqlUpdate().update(insertWithTag("en--LTR", "g"));

      assertThatThrownBy(() -> dataset.graphStore().snapshot(GRAPH)).isExactlyInstanceOf(IllegalStateException.class)
          .hasMessageContaining("en--LTR");
      assertThat(dataset.sparqlQuery().select("SELECT ?o { GRAPH ?g { ?s ?p ?o } }")).hasSize(1);
    }
  }

  private static String exported(final DatasetExport export) {
    final ByteArrayOutputStream out = new ByteArrayOutputStream();
    export.export(out, RdfFormat.NQUADS);
    return out.toString(StandardCharsets.UTF_8);
  }

  @ParameterizedTest
  @EnumSource(Store.class)
  @DisplayName("content within RDF 1.1 is stored as before, on every way in")
  void ordinaryContentIsStored(final Store kind) throws IOException {
    open(kind);
    final String document = Files.writeString(tmp.resolve("plain.ttl"), "<" + EX + "s> <" + EX + "p> \"x\"@en, _:b .")
        .toUri()
        .toString();

    update("INSERT DATA { GRAPH <" + EX + "g> { <" + EX + "s> <" + EX + "p> \"x\"@en, \"x\", 2.5, <" + EX + "o> } }");
    update("INSERT { GRAPH <" + EX + "h> { ?s ?p ?o } } WHERE { GRAPH <" + EX + "g> { ?s ?p ?o } }");
    update("LOAD <" + document + "> INTO GRAPH <" + EX + "l>");

    assertThat(count(GRAPH)).isEqualTo(5L);
    assertThat(count(RDF4JIRI.of(EX + "h"))).isEqualTo(5L);
    assertThat(count(RDF4JIRI.of(EX + "l"))).isEqualTo(2L);
    assertThat(exported(new DatasetExportRdf4j(repository))).contains("\"x\"@en");
  }

  @ParameterizedTest
  @EnumSource(Store.class)
  @DisplayName("the check takes no capability from the store beneath it")
  void capabilitiesOfTheStoreAreKept(final Store kind) {
    open(kind);
    final Sail guarded = ((SailRepository) repository).getSail();

    assertThat(guarded.getSupportedIsolationLevels()).isEqualTo(store.getSupportedIsolationLevels())
        .contains(IsolationLevels.SERIALIZABLE);
    assertThat(guarded.getDefaultIsolationLevel()).isEqualTo(store.getDefaultIsolationLevel());
    assertThat(((SailRepository) repository).getFederatedServiceResolver()).isNotNull();
    try (SailConnection bare = store.getConnection(); SailConnection wrapped = guarded.getConnection()) {
      assertThat(wrapped.supportsGraphAlgebra()).isEqualTo(bare.supportsGraphAlgebra()).isTrue();
      final var s = VALUES.createIRI(EX + "present");
      assertThat(wrapped.getSupportedOrders(s, null, null)).isEqualTo(bare.getSupportedOrders(s, null, null));
    }
  }
}
