// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.rdf4j.dataset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.entry;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import io.kogn.rdf.dataset.PrefixedGraph;
import io.kogn.rdf.dataset.PrefixedGraphImport;
import io.kogn.rdf.dataset.RDFImportException;
import io.kogn.rdf.terms.IRI;
import io.kogn.rdf.terms.RDF;
import io.kogn.rdf.terms.SimpleRdf;

/**
 * {@link GraphImportRdf4j#readTurtleWithPrefixes} returns the graph {@code readTurtle} returns,
 * together with the prefixes the document declares.
 */
class PrefixedGraphImportTest {

  private static final String EX = "https://example.org/";

  private final RDF rdf = new SimpleRdf();
  private final IRI base = rdf.createIRI(EX + "doc/");
  private final IRI p = rdf.createIRI(EX + "p");
  private final PrefixedGraphImport graphImport = new GraphImportRdf4j();

  private static InputStream turtle(final String document) {
    return new ByteArrayInputStream(document.getBytes(StandardCharsets.UTF_8));
  }

  @Test
  @DisplayName("both spellings, the empty prefix and unused prefixes are reported in document order")
  void reportsDeclarationsInOrder() {
    final PrefixedGraph document = graphImport.readTurtleWithPrefixes(turtle("""
        @prefix z: <https://example.org/z#> .
        PREFIX : <https://example.org/>
        :s :p :o .
        @prefix a.b: <https://example.org/unused#> .
        """));

    assertThat(document.prefixes()).containsExactly(entry("z", EX + "z#"), entry("", EX), entry("a.b", EX + "unused#"));
    assertThat(document.graph().size()).isEqualTo(1);
    assertThat(document.graph().contains(rdf.createTriple(rdf.createIRI(EX + "s"), p, rdf.createIRI(EX + "o"))))
        .isTrue();
  }

  @Test
  @DisplayName("a document without declarations has no prefixes, even if it uses one the parser knows")
  void reportsOnlyDeclaredPrefixes() {
    final PrefixedGraph document = graphImport
        .readTurtleWithPrefixes(turtle("<https://example.org/s> <https://example.org/p> \"1\"^^xsd:integer ."));

    assertThat(document.prefixes()).isEmpty();
    assertThat(document.graph().size()).isEqualTo(1);
  }

  @Test
  @DisplayName("of two declarations the last counts, while each name keeps the namespace in force where it stands")
  void lastDeclarationCounts() {
    final PrefixedGraph document = graphImport.readTurtleWithPrefixes(turtle("""
        @prefix ex: <https://example.org/one#> .
        @prefix other: <https://example.org/other#> .
        ex:s <https://example.org/p> 1 .
        @prefix ex: <https://example.org/two#> .
        ex:s <https://example.org/p> 2 .
        """));

    assertThat(document.prefixes()).containsExactly(entry("ex", EX + "two#"), entry("other", EX + "other#"));
    assertThat(document.graph().stream(rdf.createIRI(EX + "one#s"), p, null)).hasSize(1);
    assertThat(document.graph().stream(rdf.createIRI(EX + "two#s"), p, null)).hasSize(1);
  }

  @Test
  @DisplayName("a relative namespace is resolved against the base in force where it is declared")
  void resolvesRelativeNamespaces() {
    final PrefixedGraph document = graphImport.readTurtleWithPrefixes(turtle("""
        @prefix a: <#> .
        @base <https://example.org/other/> .
        @prefix b: <ns#> .
        """), base);

    assertThat(document.prefixes()).containsExactly(entry("a", EX + "doc/#"), entry("b", EX + "other/ns#"));
  }

  @Test
  @DisplayName("without a base, a relative namespace nothing resolves is rejected")
  void withoutBaseRelativeNamespaceIsRejected() {
    final InputStream in = turtle("@prefix a: <ns#> .");

    assertThatThrownBy(() -> graphImport.readTurtleWithPrefixes(in)).isInstanceOf(RDFImportException.class);
  }

  @ParameterizedTest
  @ValueSource(strings = {"1a", "a.", "_", "-a", "a/b"})
  @DisplayName("a prefix name Turtle does not allow is rejected with its line")
  void invalidPrefixNameIsRejected(final String prefix) {
    final InputStream in = turtle("\n@prefix " + prefix + ": <https://example.org/> .");

    assertThatThrownBy(() -> graphImport.readTurtleWithPrefixes(in)).isInstanceOf(RDFImportException.class)
        .hasMessageContaining("'" + prefix + "'")
        .hasMessageContaining("line 2");
  }

  @ParameterizedTest
  @ValueSource(strings = {"https://example.org/a b#", "https://example.org/\\u0020#", "https://example.org/\\uD800#",
      "https://example.org/%zz#", "https://[bad/"})
  @DisplayName("a namespace that is not an IRI is rejected")
  void invalidNamespaceIsRejected(final String namespace) {
    final InputStream in = turtle("@prefix ex: <" + namespace + "> .");

    assertThatThrownBy(() -> graphImport.readTurtleWithPrefixes(in)).isInstanceOf(RDFImportException.class);
  }

  @ParameterizedTest
  @ValueSource(strings = {"urn:", "x:", "https://example.org/\u00fc#"})
  @DisplayName("an unusual but absolute namespace is reported as written, and the export accepts it")
  void unusualNamespaceIsExportable(final String namespace) {
    final PrefixedGraph document = graphImport.readTurtleWithPrefixes(turtle("@prefix ex: <" + namespace + "> ."));
    final ByteArrayOutputStream out = new ByteArrayOutputStream();

    new GraphExportRdf4j().write(out, document.graph(), "text/turtle", document.prefixes());

    assertThat(document.prefixes()).containsExactly(entry("ex", namespace));
    assertThat(out.toString(StandardCharsets.UTF_8)).contains("<" + namespace + ">");
  }

  @Test
  @DisplayName("graph and prefixes survive a round trip through the export")
  void roundTrip() {
    final PrefixedGraph document = graphImport.readTurtleWithPrefixes(turtle("""
        @prefix ex: <https://example.org/> .
        @prefix a.b: <https://example.org/ab#> .
        ex:s ex:p a.b:o, "042"^^<http://www.w3.org/2001/XMLSchema#integer> .
        """));
    final ByteArrayOutputStream out = new ByteArrayOutputStream();

    new GraphExportRdf4j().write(out, document.graph(), "text/turtle", document.prefixes());
    final PrefixedGraph reread = graphImport.readTurtleWithPrefixes(new ByteArrayInputStream(out.toByteArray()));

    assertThat(reread.prefixes()).isEqualTo(document.prefixes());
    assertThat(reread.graph().stream()).containsExactlyInAnyOrderElementsOf(document.graph().stream().toList());
  }

  @Test
  @DisplayName("content readTurtle rejects is rejected, and so is a base that is not absolute")
  void rejectsWhatReadTurtleRejects() {
    final InputStream illTyped = turtle(
        "<https://example.org/s> <https://example.org/p> \"abc\"^^<http://www.w3.org/2001/XMLSchema#integer> .");
    final InputStream unread = turtle("");
    // holds a ':' so that createIRI accepts it, yet is not an absolute IRI
    final IRI relative = rdf.createIRI("relative/path:x");

    assertThatThrownBy(() -> graphImport.readTurtleWithPrefixes(illTyped)).isInstanceOf(RDFImportException.class);
    assertThatThrownBy(() -> graphImport.readTurtleWithPrefixes(unread, relative))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  @DisplayName("the graph is the caller's to modify and the stream is left open")
  void graphIsModifiableAndStreamStaysOpen() {
    final AtomicBoolean closed = new AtomicBoolean();
    final InputStream in = new FilterInputStream(turtle("@prefix ex: <https://example.org/> .")) {
      @Override
      public void close() {
        closed.set(true);
      }
    };

    final PrefixedGraph document = graphImport.readTurtleWithPrefixes(in);
    document.graph().add(p, p, p);

    assertThat(document.graph().size()).isEqualTo(1);
    assertThat(closed).isFalse();
  }
}
