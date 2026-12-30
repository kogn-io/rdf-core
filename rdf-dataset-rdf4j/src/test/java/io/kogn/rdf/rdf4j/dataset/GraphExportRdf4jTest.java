// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.rdf4j.dataset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import org.assertj.core.api.AbstractThrowableAssert;
import org.eclipse.rdf4j.model.Model;
import org.eclipse.rdf4j.model.Resource;
import org.eclipse.rdf4j.model.Value;
import org.eclipse.rdf4j.model.ValueFactory;
import org.eclipse.rdf4j.model.impl.LinkedHashModel;
import org.eclipse.rdf4j.model.impl.SimpleValueFactory;
import org.eclipse.rdf4j.model.util.Models;
import org.eclipse.rdf4j.rio.Rio;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import io.kogn.rdf.dataset.RdfExportException;
import io.kogn.rdf.terms.BlankNode;
import io.kogn.rdf.terms.BlankNodeOrIRI;
import io.kogn.rdf.terms.Graph;
import io.kogn.rdf.terms.IRI;
import io.kogn.rdf.terms.Literal;
import io.kogn.rdf.terms.RDF;
import io.kogn.rdf.terms.RDFTerm;
import io.kogn.rdf.terms.SimpleRdf;
import io.kogn.rdf.terms.Triple;

/**
 * {@link GraphExportRdf4j#write} turns a graph into a document that reads back as an isomorphic
 * graph, in every format and with or without prefixes; it refuses a wrong argument before the
 * first byte and never closes the stream.
 */
class GraphExportRdf4jTest {

  private static final String TURTLE = "text/turtle";
  private static final String EX = "https://example.org/";
  private static final String XSD = "http://www.w3.org/2001/XMLSchema#";
  private static final Map<String, String> PREFIXES = Map.of("ex", EX, "", EX + "default#", "xsd", XSD, "a.b",
      EX + "dotted/");

  private static final RDF RDF_TERMS = new SimpleRdf();
  private static final IRI S = RDF_TERMS.createIRI(EX + "s");
  private static final IRI P = RDF_TERMS.createIRI(EX + "p");

  private final GraphExportRdf4j export = new GraphExportRdf4j();

  // --- round trip -----------------------------------------------------------------------------

  static Stream<Arguments> roundTrips() {
    return new GraphExportRdf4j().mediaTypes()
        .stream()
        .flatMap(mediaType -> Stream.of(Map.<String, String>of(), PREFIXES)
            .flatMap(prefixes -> graphs().entrySet()
                .stream()
                .map(graph -> Arguments.of(mediaType, prefixes, graph.getKey(), graph.getValue()))));
  }

  private static Map<String, Graph> graphs() {
    final BlankNode shared = blank("shared");
    final BlankNode nested = blank("nested");
    final BlankNode cycle = blank("cycle");
    final Graph many = RDF_TERMS.createGraph();
    for (int i = 0; i < 2500; i++) {
      many.add(RDF_TERMS.createIRI(EX + "s" + i % 700), P, i % 3 == 0 ? blank("n" + i % 50) : literal("" + i));
    }
    return Map
        .of("empty graph", graph(), "IRIs",
            graph(RDF_TERMS.createIRI(EX + "42"), RDF_TERMS.createIRI(EX), RDF_TERMS.createIRI(EX + "a%41b"),
                RDF_TERMS.createIRI(EX + "a..b:c"), RDF_TERMS.createIRI(EX + "a."),
                RDF_TERMS.createIRI(EX + "ü/\uD83D\uDE00x"), RDF_TERMS.createIRI(EX + "a/../b"),
                RDF_TERMS.createIRI(EX + "default#d"), RDF_TERMS.createIRI(EX + "dotted/d"),
                RDF_TERMS.createIRI("urn:isbn:123")),
            "literals",
            graph(literal("plain"), literal(""), RDF_TERMS.createLiteral("x", "en"),
                RDF_TERMS.createLiteral("x", "de-at"), typed("042", "integer"), typed("42", "integer"),
                typed("+1.50", "decimal"), typed("1e0", "double"), typed("1", "boolean"), typed("true", "boolean")),
            "escaped characters",
            graph(literal("a\"b\\c\nd\re\tf\r\n"), literal("\"\"\"\n\""), literal("\\"),
                literal("\b\f\u0000\u007F\uFEFF"), literal("ü \uD83D\uDE00 \uFFFF"),
                RDF_TERMS.createLiteral("\n\\", "en")),
            "shared, nested and cyclic blank nodes",
            graph(triple(S, shared), triple(P, shared), triple(shared, nested), triple(nested, literal("x")),
                triple(cycle, cycle), triple(nested, blank("cycle2")), triple(blank("cycle2"), nested)),
            "more triples than one buffer of the writer", many);
  }

  @ParameterizedTest(name = "{0}, prefixes {1}: {2}")
  @MethodSource("roundTrips")
  @DisplayName("a document reads back as an isomorphic graph")
  void readsBackIsomorphic(final String mediaType, final Map<String, String> prefixes, final String description,
      final Graph graph) throws IOException {
    final Model readBack = read(write(graph, mediaType, prefixes), mediaType);

    assertThat(Models.isomorphic(readBack, toModel(graph))).as(description).isTrue();
    assertThat(readBack).hasSize((int) graph.size());
  }

  @Test
  @DisplayName("GraphImport reads what GraphExport writes")
  void importReadsExport() {
    final Graph graph = graph(typed("042", "integer"), RDF_TERMS.createLiteral("x", "en"), RDF_TERMS.createIRI(EX));

    final Graph readBack = new GraphImportRdf4j()
        .readTurtle(new ByteArrayInputStream(write(graph, TURTLE, PREFIXES).getBytes(StandardCharsets.UTF_8)));

    assertThat(readBack.stream()).containsExactlyInAnyOrderElementsOf(graph.stream().toList());
  }

  static Stream<Arguments> collidingIdentifiers() {
    return new GraphExportRdf4j().mediaTypes()
        .stream()
        .flatMap(type -> Stream.of(Arguments.of(type, "a b", "a20b"), Arguments.of(type, "", "b0"),
            Arguments.of(type, "b1", "b0"), Arguments.of(type, "\uD800", "?")));
  }

  @ParameterizedTest
  @MethodSource("collidingIdentifiers")
  @DisplayName("distinct blank nodes stay distinct, whatever their identifiers")
  void blankNodesStayDistinct(final String mediaType, final String first, final String second) throws IOException {
    final Graph graph = RDF_TERMS.createGraph();
    graph.add(new ForeignBlankNode(first), P, literal("1"));
    graph.add(new ForeignBlankNode(second), P, literal("2"));
    graph.add(S, P, new ForeignBlankNode(first));

    final Model readBack = read(write(graph, mediaType, Map.of()), mediaType);

    assertThat(readBack.subjects()).hasSize(3);
    assertThat(readBack).hasSize(3);
  }

  // --- media types ----------------------------------------------------------------------------

  @Test
  @DisplayName("the media types are a fixed, unmodifiable set")
  void mediaTypes() {
    assertThat(export.mediaTypes()).containsExactly(TURTLE, "application/n-triples").isUnmodifiable();
  }

  @Test
  @DisplayName("a media type is compared case-insensitively")
  void mediaTypeIgnoresCase() {
    assertThat(write(graph(literal("x")), "Application/N-Triples", Map.of()))
        .isEqualTo("<https://example.org/s> <https://example.org/p> \"x\" .\n");
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "text/html", "text/turtle; charset=utf-8", " text/turtle", "application/trig"})
  @DisplayName("an unknown media type is refused, naming the available ones")
  void refusesUnknownMediaType(final String mediaType) {
    assertRefused(graph(), mediaType, Map.of()).hasMessageContaining("text/turtle, application/n-triples");
  }

  // --- prefixes -------------------------------------------------------------------------------

  @Test
  @DisplayName("Turtle declares the prefixes and uses them")
  void turtleUsesPrefixes() {
    final Graph graph = RDF_TERMS.createGraph();
    graph.add(RDF_TERMS.createIRI(EX + "42"), RDF_TERMS.createIRI(EX + "title"),
        RDF_TERMS.createLiteral("Paint the fence", "en"));

    assertThat(write(graph, TURTLE, Map.of("ex", EX))).isEqualToNormalizingNewlines("""
        @prefix ex: <https://example.org/> .


        ex:42 ex:title "Paint the fence"@en .
        """);
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "a.b", "a-b", "a..b", "é", "a·", "\uD800\uDC00", "a\uD800\uDC00b", "x1"})
  @DisplayName("every prefix name Turtle allows is declared and used as it is")
  void validPrefixNames(final String prefix) throws IOException {
    final Graph graph = graph(literal("x"));

    final String document = write(graph, TURTLE, Map.of(prefix, EX));

    assertThat(document).contains("@prefix " + prefix + ": <" + EX + "> .").contains(prefix + ":s " + prefix + ":p");
    assertThat(Models.isomorphic(read(document, TURTLE), toModel(graph))).isTrue();
  }

  static Stream<Arguments> invalidPrefixNames() {
    return new GraphExportRdf4j().mediaTypes()
        .stream()
        .flatMap(
            type -> Stream.of("1x", "_", "_a", "a.", ".a", "-a", "a b", "a:", "ex:", "a\n", "%41", "\uD800", "a\uDC00")
                .map(prefix -> Arguments.of(type, prefix)));
  }

  @ParameterizedTest
  @MethodSource("invalidPrefixNames")
  @DisplayName("an invalid prefix name is refused, also by a format without prefixes")
  void refusesInvalidPrefixName(final String mediaType, final String prefix) {
    assertRefused(graph(), mediaType, Map.of(prefix, EX)).hasMessageContaining("prefix");
  }

  static Stream<Arguments> invalidNamespaces() {
    return new GraphExportRdf4j().mediaTypes()
        .stream()
        .flatMap(type -> Stream
            .of("", "relative/", "#", "/a:b", "//example.org/", "https://example.org/a b", EX + ">", EX + "\uD800")
            .map(namespace -> Arguments.of(type, namespace)));
  }

  @ParameterizedTest
  @MethodSource("invalidNamespaces")
  @DisplayName("a namespace that is not an absolute IRI is refused, also by a format without prefixes")
  void refusesInvalidNamespace(final String mediaType, final String namespace) {
    assertRefused(graph(), mediaType, Map.of("ex", namespace)).hasMessageContaining("prefix 'ex'");
  }

  @Test
  @DisplayName("two prefixes for one namespace leave a readable document")
  void twoPrefixesForOneNamespace() throws IOException {
    final Graph graph = graph(literal("x"));

    final String document = write(graph, TURTLE, Map.of("a", EX, "b", EX));

    assertThat(Models.isomorphic(read(document, TURTLE), toModel(graph))).isTrue();
  }

  // --- refused terms --------------------------------------------------------------------------

  static Stream<Arguments> refusedTerms() {
    return new GraphExportRdf4j().mediaTypes()
        .stream()
        .flatMap(type -> Stream
            .of(typed("abc", "integer"), typed("2026-13-45", "date"), literal("a\uD800b"), literal("\uDC00"),
                literal("a\uD83D"), new ForeignLiteral("x", XSD + "string", "abcdefghi"),
                new ForeignLiteral("x", XSD + "string", "en--ltr"),
                new ForeignLiteral("x", "http://www.w3.org/1999/02/22-rdf-syntax-ns#dirLangString", null),
                new ForeignLiteral("x", "http://www.w3.org/1999/02/22-rdf-syntax-ns#langString", null),
                new ForeignLiteral("x", "relative", null), new ForeignIRI("relative"), new ForeignIRI("/a:b"),
                new ForeignIRI(EX + "a b"), new ForeignIRI(EX + "\uD800"), new ForeignTerm())
            .map(term -> Arguments.of(type, term)));
  }

  @ParameterizedTest
  @MethodSource("refusedTerms")
  @DisplayName("a term the store would refuse, or with an unpaired surrogate, is refused before the first byte")
  void refusesTerm(final String mediaType, final RDFTerm term) {
    final Graph graph = RDF_TERMS.createGraph();
    graph.add(S, P, literal("fine"));
    graph.add(S, P, term);

    assertRefused(graph, mediaType, PREFIXES);
  }

  @Test
  @DisplayName("null is a NullPointerException before the first byte")
  void refusesNull() {
    final RecordingStream out = new RecordingStream();
    final Graph graph = graph(literal("x"));
    final Map<String, String> nullPrefix = new HashMap<>();
    nullPrefix.put(null, EX);
    final Map<String, String> nullNamespace = new HashMap<>();
    nullNamespace.put("ex", null);

    assertThatThrownBy(() -> export.write(null, graph, TURTLE, Map.of())).isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> export.write(out, null, TURTLE, Map.of())).isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> export.write(out, graph, null, Map.of())).isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> export.write(out, graph, TURTLE, null)).isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> export.write(out, graph, TURTLE, nullPrefix)).isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> export.write(out, graph, TURTLE, nullNamespace)).isInstanceOf(NullPointerException.class);
    assertThat(out.size()).isZero();
  }

  static Stream<Arguments> brokenTerms() {
    return new GraphExportRdf4j().mediaTypes()
        .stream()
        .flatMap(type -> Stream
            .of(new ForeignBlankNode(null), new ForeignIRI(null), new ForeignLiteral(null, XSD + "string", null))
            .map(term -> Arguments.of(type, term)));
  }

  @ParameterizedTest
  @MethodSource("brokenTerms")
  @DisplayName("a null inside a term of the graph is a NullPointerException before the first byte")
  void refusesNullInsideTheGraph(final String mediaType, final RDFTerm term) {
    final RecordingStream out = new RecordingStream();
    final Graph graph = graph(literal("fine"), term);

    assertThatThrownBy(() -> export.write(out, graph, mediaType, Map.of())).isInstanceOf(NullPointerException.class);
    assertThat(out.size()).isZero();
  }

  // --- the stream -----------------------------------------------------------------------------

  static Stream<String> allMediaTypes() {
    return new GraphExportRdf4j().mediaTypes().stream();
  }

  @ParameterizedTest
  @MethodSource("allMediaTypes")
  @DisplayName("the stream is flushed, not closed")
  void flushesAndLeavesOpen(final String mediaType) {
    final RecordingStream out = new RecordingStream();

    export.write(out, graph(literal("ü")), mediaType, Map.of());

    assertThat(out.flushed).isTrue();
    assertThat(out.closed).isFalse();
    assertThat(out.size()).isPositive();
  }

  @ParameterizedTest
  @MethodSource("allMediaTypes")
  @DisplayName("a broken stream is an RdfExportException, and is not closed")
  void brokenStream(final String mediaType) {
    final IOException failure = new IOException("disk full");
    final RecordingStream out = new RecordingStream() {
      @Override
      public void write(final byte[] bytes, final int off, final int len) throws IOException {
        throw failure;
      }
    };

    assertThatThrownBy(() -> export.write(out, graph(literal("x")), mediaType, Map.of()))
        .isInstanceOf(RdfExportException.class)
        .hasRootCause(failure);
    assertThat(out.closed).isFalse();
  }

  // --- helpers --------------------------------------------------------------------------------

  private AbstractThrowableAssert<?, ? extends Throwable> assertRefused(final Graph graph, final String mediaType,
      final Map<String, String> prefixes) {
    final RecordingStream out = new RecordingStream();
    final var refusal = assertThatThrownBy(() -> export.write(out, graph, mediaType, prefixes))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(out.size()).as("bytes written").isZero();
    assertThat(out.closed).isFalse();
    return refusal;
  }

  private String write(final Graph graph, final String mediaType, final Map<String, String> prefixes) {
    final ByteArrayOutputStream out = new ByteArrayOutputStream();
    export.write(out, graph, mediaType, prefixes);
    return out.toString(StandardCharsets.UTF_8);
  }

  private static Model read(final String document, final String mediaType) throws IOException {
    return Rio.parse(new ByteArrayInputStream(document.getBytes(StandardCharsets.UTF_8)),
        Rio.getParserFormatForMIMEType(mediaType).orElseThrow());
  }

  /** The expected triples, converted here so that the test does not rely on the code under test. */
  private static Model toModel(final Graph graph) {
    final Model model = new LinkedHashModel();
    graph.stream()
        .forEach(t -> model.add((Resource) toValue(t.getSubject()),
            (org.eclipse.rdf4j.model.IRI) toValue(t.getPredicate()), toValue(t.getObject())));
    return model;
  }

  private static Value toValue(final RDFTerm term) {
    final ValueFactory values = SimpleValueFactory.getInstance();
    return switch (term) {
    case IRI iri -> values.createIRI(iri.getIRIString());
    case BlankNode node -> values.createBNode(node.uniqueReference());
    case Literal literal when literal.getLanguageTag().isPresent() ->
      values.createLiteral(literal.getLexicalForm(), literal.getLanguageTag().get());
    case Literal literal ->
      values.createLiteral(literal.getLexicalForm(), values.createIRI(literal.getDatatype().getIRIString()));
    default -> throw new IllegalArgumentException(term.toString());
    };
  }

  private static Graph graph(final RDFTerm... objects) {
    final Graph graph = RDF_TERMS.createGraph();
    List.of(objects).forEach(object -> graph.add(S, P, object));
    return graph;
  }

  private static Graph graph(final Triple... triples) {
    final Graph graph = RDF_TERMS.createGraph();
    List.of(triples).forEach(graph::add);
    return graph;
  }

  private static Graph graph() {
    return RDF_TERMS.createGraph();
  }

  private static Triple triple(final BlankNodeOrIRI subject, final RDFTerm object) {
    return RDF_TERMS.createTriple(subject, P, object);
  }

  private static BlankNode blank(final String identifier) {
    return RDF_TERMS.createBlankNode(identifier);
  }

  private static Literal literal(final String lexicalForm) {
    return RDF_TERMS.createLiteral(lexicalForm);
  }

  private static Literal typed(final String lexicalForm, final String xsdType) {
    return RDF_TERMS.createLiteral(lexicalForm, RDF_TERMS.createIRI(XSD + xsdType));
  }

  private static class RecordingStream extends FilterOutputStream {

    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();

    private boolean flushed;
    private boolean closed;

    RecordingStream() {
      super(OutputStream.nullOutputStream());
    }

    int size() {
      return bytes.size();
    }

    @Override
    public void write(final int b) {
      bytes.write(b);
    }

    @Override
    public void write(final byte[] source, final int off, final int len) throws IOException {
      bytes.write(source, off, len);
    }

    @Override
    public void flush() {
      flushed = true;
    }

    @Override
    public void close() {
      closed = true;
    }
  }

  private record ForeignBlankNode(String uniqueReference) implements BlankNode {

    @Override
    public String ntriplesString() {
      throw new UnsupportedOperationException();
    }
  }

  private record ForeignIRI(String getIRIString) implements IRI {

    @Override
    public String ntriplesString() {
      throw new UnsupportedOperationException();
    }
  }

  private record ForeignLiteral(String getLexicalForm, String datatype, String tag) implements Literal {

    @Override
    public IRI getDatatype() {
      return new ForeignIRI(datatype);
    }

    @Override
    public Optional<String> getLanguageTag() {
      return Optional.ofNullable(tag);
    }

    @Override
    public String ntriplesString() {
      throw new UnsupportedOperationException();
    }
  }

  private record ForeignTerm() implements RDFTerm {

    @Override
    public String ntriplesString() {
      throw new UnsupportedOperationException();
    }
  }
}
