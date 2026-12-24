// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.rdf4j.shacl;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.kogn.rdf.shacl.ShaclValidationException;
import io.kogn.rdf.shacl.ValidationOptions;
import io.kogn.rdf.terms.Graph;
import io.kogn.rdf.terms.IRI;
import io.kogn.rdf.terms.Literal;
import io.kogn.rdf.terms.SimpleGraph;
import io.kogn.rdf.terms.SimpleIRI;

/**
 * A foreign literal with the RDF 1.2 datatype {@code rdf:dirLangString} and a language tag is
 * rejected in either graph, not validated as the literal without its direction. So is one a query in
 * the shapes graph computes for the report.
 */
class ShaclValidationRdf4jDirectionalLiteralTest {

  private final ShaclValidationRdf4j validation = new ShaclValidationRdf4j();

  private static Graph graphWithDirectionalLiteral() {
    final Graph graph = new SimpleGraph();
    graph.add(new SimpleIRI("https://example.org/s"), new SimpleIRI("https://example.org/p"), new Literal() {
      @Override
      public String getLexicalForm() {
        return "x";
      }

      @Override
      public IRI getDatatype() {
        return new SimpleIRI("http://www.w3.org/1999/02/22-rdf-syntax-ns#dirLangString");
      }

      @Override
      public Optional<String> getLanguageTag() {
        return Optional.of("en");
      }

      @Override
      public String ntriplesString() {
        return "\"x\"@en--ltr";
      }
    });
    return graph;
  }

  @Test
  @DisplayName("in the data graph")
  void inTheDataGraph() {
    assertThatThrownBy(
        () -> validation.validate(graphWithDirectionalLiteral(), new SimpleGraph(), ValidationOptions.defaults()))
        .isInstanceOf(ShaclValidationException.class)
        .hasMessageContaining("data graph")
        .hasMessageContaining("directional language string")
        .hasCauseInstanceOf(IllegalArgumentException.class);
  }

  @Test
  @DisplayName("in the shapes graph")
  void inTheShapesGraph() {
    assertThatThrownBy(
        () -> validation.validate(new SimpleGraph(), graphWithDirectionalLiteral(), ValidationOptions.defaults()))
        .isInstanceOf(ShaclValidationException.class)
        .hasMessageContaining("shapes graph")
        .hasMessageContaining("directional language string")
        .hasCauseInstanceOf(IllegalArgumentException.class);
  }

  /** The input graphs hold no directional literal, but a query in the shapes graph can compute one. */
  @Test
  void directionalFocusNodeComputedByAQueryIsRejected() {
    Graph shapes = TurtleGraphs.graph("""
        ex:S sh:nodeKind sh:IRI ; sh:target [ a sh:SPARQLTarget ;
          sh:select "SELECT ?this WHERE { ?s ?p ?o BIND(STRLANGDIR('x', 'en', 'ltr') AS ?this) }" ] .
        """);

    assertDirectionalLiteralIsRejected(shapes);
  }

  @Test
  void directionalMessageComputedByAQueryIsRejected() {
    Graph shapes = TurtleGraphs.graph("""
        ex:S sh:targetClass ex:Person ; sh:sparql [
          sh:select "SELECT $this ?message WHERE { $this ?p ?o BIND(STRLANGDIR('x', 'en', 'ltr') AS ?message) }" ] .
        """);

    assertDirectionalLiteralIsRejected(shapes);
  }

  private void assertDirectionalLiteralIsRejected(Graph shapes) {
    Graph data = TurtleGraphs.graph("ex:bob a ex:Person .");

    assertThatThrownBy(() -> validation.validate(data, shapes, ValidationOptions.defaults()))
        .isInstanceOf(ShaclValidationException.class)
        .hasMessageContaining("directional language string");
  }
}
