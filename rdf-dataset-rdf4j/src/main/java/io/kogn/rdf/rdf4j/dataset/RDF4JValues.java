// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.rdf4j.dataset;

import org.eclipse.rdf4j.model.Model;
import org.eclipse.rdf4j.model.Statement;
import org.eclipse.rdf4j.model.Value;

import io.kogn.rdf.rdf4j.RDF4JFactory;
import io.kogn.rdf.rdf4j.internal.RDF4JConverters;
import io.kogn.rdf.terms.BlankNodeOrIRI;
import io.kogn.rdf.terms.Graph;
import io.kogn.rdf.terms.IRI;
import io.kogn.rdf.terms.RDF;
import io.kogn.rdf.terms.RDFTerm;

/**
 * Turns RDF4J values and models into port data-model terms and graphs, through the RDF4J-free
 * {@link RDF4JFactory}.
 */
final class RDF4JValues {

  private static final RDF4JFactory FACTORY = new RDF4JFactory();

  private RDF4JValues() {
    // Utility class - no instantiation
  }

  /**
   * Converts an RDF4J value to a term.
   *
   * <p>A base direction of a literal is not carried over; the caller rejects such a literal
   * first, see {@link io.kogn.rdf.rdf4j.internal.RDF4JConverters#requireRDF11Term}.</p>
   *
   * @param value an RDF4J IRI, blank node or literal
   * @return the term
   * @throws IllegalArgumentException if the value is none of these
   */
  static RDFTerm toTerm(final org.eclipse.rdf4j.model.Value value) {
    return toTerm(value, FACTORY);
  }

  /**
   * Converts an RDF4J value to a term created by the given factory, under the same precondition
   * as {@link #toTerm(org.eclipse.rdf4j.model.Value)}.
   *
   * @param value an RDF4J IRI, blank node or literal
   * @param rdf the factory to create the term with
   * @return the term
   * @throws IllegalArgumentException if the value is none of these
   */
  static RDFTerm toTerm(final org.eclipse.rdf4j.model.Value value, final RDF rdf) {
    if (value instanceof org.eclipse.rdf4j.model.IRI iri) {
      return rdf.createIRI(iri.stringValue());
    }
    if (value instanceof org.eclipse.rdf4j.model.BNode bnode) {
      return rdf.createBlankNode(bnode.getID());
    }
    if (value instanceof org.eclipse.rdf4j.model.Literal literal) {
      return literal.getLanguage()
          .map(tag -> rdf.createLiteral(literal.getLabel(), tag))
          .orElseGet(() -> rdf.createLiteral(literal.getLabel(), rdf.createIRI(literal.getDatatype().stringValue())));
    }
    throw new IllegalArgumentException("Unknown RDF4J Value type: " + value.getClass());
  }

  /**
   * Copies a model into a graph.
   *
   * @param model the model; its statements must hold no RDF 1.2 term, see
   *     {@link io.kogn.rdf.rdf4j.internal.RDF4JConverters#requireRDF11Terms}
   * @return a graph holding the model's triples
   * @throws IllegalStateException if RDF4J rejects a term of the model. A SPARQL update stores
   *     terms, and a query computes them, without the checks {@code GraphStore#add} applies; what
   *     is wrong then is the content that was read, not the call
   */
  static Graph toGraph(final Model model) {
    final Graph graph = FACTORY.createGraph();
    for (final Statement statement : model) {
      try {
        graph.add((BlankNodeOrIRI) toTerm(statement.getSubject()), (IRI) toTerm(statement.getPredicate()),
            toTerm(statement.getObject()));
      } catch (final IllegalArgumentException e) {
        throw unreadable(statement, e);
      }
    }
    return graph;
  }

  /** Names the term RDF4J rejected; looked for only after a rejection, so a clean read pays nothing. */
  private static IllegalStateException unreadable(final Statement statement, final IllegalArgumentException rejection) {
    final Value term;
    final String position;
    if (isRejected(statement.getSubject())) {
      term = statement.getSubject();
      position = "subject of " + statement.getPredicate();
    } else if (isRejected(statement.getPredicate())) {
      term = statement.getPredicate();
      position = "predicate of " + statement.getSubject();
    } else {
      term = statement.getObject();
      position = "object of " + statement.getPredicate() + ", subject " + statement.getSubject();
    }
    return new IllegalStateException(
        "RDF4J rejects the term " + term + " that was read (" + position + "): " + rejection.getMessage(), rejection);
  }

  private static boolean isRejected(final Value value) {
    try {
      RDF4JConverters.toRDF4JValue(toTerm(value));
      return false;
    } catch (final IllegalArgumentException e) {
      return true;
    }
  }
}
