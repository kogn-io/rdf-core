// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.rdf4j.shacl;

import java.io.IOException;
import java.io.StringReader;
import java.io.UncheckedIOException;

import org.eclipse.rdf4j.model.BNode;
import org.eclipse.rdf4j.model.Model;
import org.eclipse.rdf4j.model.Statement;
import org.eclipse.rdf4j.model.Value;
import org.eclipse.rdf4j.rio.RDFFormat;
import org.eclipse.rdf4j.rio.Rio;

import io.kogn.rdf.terms.BlankNodeOrIRI;
import io.kogn.rdf.terms.Graph;
import io.kogn.rdf.terms.IRI;
import io.kogn.rdf.terms.RDFTerm;
import io.kogn.rdf.terms.SimpleRdf;

/** Reads the graphs of a test from Turtle, with the prefixes the SHACL tests share. */
final class TurtleGraphs {

  static final String EX = "https://example.org/";

  private static final String PREFIXES = """
      @prefix ex: <https://example.org/> .
      @prefix sh: <http://www.w3.org/ns/shacl#> .
      @prefix dash: <http://datashapes.org/dash#> .
      @prefix rsx: <http://rdf4j.org/shacl-extensions#> .
      @prefix rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#> .
      @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
      @prefix owl: <http://www.w3.org/2002/07/owl#> .
      @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
      """;

  private static final SimpleRdf TERMS = new SimpleRdf();

  private TurtleGraphs() {
  }

  static Graph graph(final String turtle) {
    try {
      return toGraph(Rio.parse(new StringReader(PREFIXES + turtle), "", RDFFormat.TURTLE));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  static Graph toGraph(final Model model) {
    final Graph graph = TERMS.createGraph();
    for (Statement statement : model) {
      graph.add((BlankNodeOrIRI) toTerm(statement.getSubject()), (IRI) toTerm(statement.getPredicate()),
          toTerm(statement.getObject()));
    }
    return graph;
  }

  private static RDFTerm toTerm(final Value value) {
    if (value instanceof org.eclipse.rdf4j.model.IRI iri) {
      return TERMS.createIRI(iri.stringValue());
    }
    if (value instanceof BNode node) {
      return TERMS.createBlankNode(node.getID());
    }
    final org.eclipse.rdf4j.model.Literal literal = (org.eclipse.rdf4j.model.Literal) value;
    return literal.getLanguage()
        .map(tag -> TERMS.createLiteral(literal.getLabel(), tag))
        .orElseGet(() -> TERMS.createLiteral(literal.getLabel(), TERMS.createIRI(literal.getDatatype().stringValue())));
  }
}
