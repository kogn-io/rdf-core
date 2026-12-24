// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.rdf4j.internal;

import java.util.List;
import java.util.Objects;

import org.eclipse.rdf4j.model.Statement;
import org.eclipse.rdf4j.model.Value;
import org.eclipse.rdf4j.model.ValueFactory;
import org.eclipse.rdf4j.model.impl.SimpleValueFactory;
import org.eclipse.rdf4j.model.util.Values;
import org.eclipse.rdf4j.model.vocabulary.RDF;

import io.kogn.rdf.terms.BlankNode;
import io.kogn.rdf.terms.BlankNodeOrIRI;
import io.kogn.rdf.terms.IRI;
import io.kogn.rdf.terms.Literal;
import io.kogn.rdf.terms.RDFTerm;
import io.kogn.rdf.terms.ReadableGraph;

/**
 * Internal adapter glue: converts between the {@code io.kogn.rdf.terms} API types and the RDF4J
 * value model. <strong>Not public API</strong> — this class lives in an {@code internal} package
 * and may change or move without notice; consumers must not depend on it.
 *
 * <p>The static conversion methods accept any implementation of the term interfaces, native or
 * foreign, and re-create every term from its lexical form; no term is unwrapped (ADR-0026).</p>
 */
public final class RDF4JConverters {

  private RDF4JConverters() {
    // Utility class - no instantiation
  }

  /**
   * Converts an IRI from our API to RDF4J IRI.
   * Re-creates the IRI from its lexical form, whatever its implementation.
   *
   * @param iri the IRI to convert; must not be {@code null}
   * @return RDF4J IRI
   * @throws NullPointerException if {@code iri} is {@code null} — checked explicitly so the
   *     failure names the violated precondition, rather than surfacing as a bare NPE out of
   *     {@code iri.getIRIString()} below
   */
  public static org.eclipse.rdf4j.model.IRI toRDF4JIRI(IRI iri) {
    Objects.requireNonNull(iri, "iri must not be null");
    return Values.iri(iri.getIRIString());
  }

  /**
   * Converts a BlankNodeOrIRI from our API to RDF4J Resource.
   * Re-creates the term from its lexical form, whatever its implementation.
   *
   * @param resource the resource to convert; must not be {@code null}
   * @return RDF4J Resource
   * @throws NullPointerException if {@code resource} is {@code null} — checked explicitly so the
   *     failure names the violated precondition, rather than surfacing as a bare NPE out of
   *     {@code resource.getClass()} on the unreachable fallback below
   */
  public static org.eclipse.rdf4j.model.Resource toRDF4JResource(BlankNodeOrIRI resource) {
    Objects.requireNonNull(resource, "resource must not be null");
    if (resource instanceof IRI) {
      return Values.iri(((IRI) resource).getIRIString());
    }
    if (resource instanceof BlankNode) {
      return Values.bnode(((BlankNode) resource).uniqueReference());
    }
    throw new IllegalArgumentException("Unsupported BlankNodeOrIRI type: " + resource.getClass());
  }

  /**
   * Converts an RDFTerm from our API to RDF4J Value.
   * Re-creates the term from its lexical form, whatever its implementation.
   *
   * @param term the term to convert; must not be {@code null}
   * @return RDF4J Value
   * @throws NullPointerException if {@code term} is {@code null} — checked explicitly so the
   *     failure names the violated precondition, rather than surfacing as a bare NPE out of
   *     {@code term.getClass()} on the unreachable fallback below
   * @throws IllegalArgumentException if RDF4J rejects the term, or a foreign literal carries the
   *     datatype {@code rdf:dirLangString}, with or without a language tag: its direction is not
   *     part of the term interface and would be lost
   */
  public static Value toRDF4JValue(RDFTerm term) {
    return toRDF4JValue(term, Values.getValueFactory());
  }

  /**
   * As {@link #toRDF4JValue(RDFTerm)}, with the checks of the given factory instead of RDF4J's
   * validating one. An empty blank node identifier is rejected whatever the factory accepts.
   *
   * @param term the term to convert; must not be {@code null}
   * @param values the factory that creates the value, and by that decides how strict the conversion is
   * @return RDF4J Value, an IRI for an IRI and a resource for a blank node or IRI
   */
  public static Value toRDF4JValue(RDFTerm term, ValueFactory values) {
    Objects.requireNonNull(term, "term must not be null");
    if (term instanceof IRI iri) {
      return Values.iri(values, iri.getIRIString());
    }
    if (term instanceof Literal lit) {
      rejectDirLangString(lit);
      if (lit.getLanguageTag().isPresent()) {
        return Values.literal(values, lit.getLexicalForm(), lit.getLanguageTag().get());
      }
      if (lit.getDatatype() != null) {
        return Values.literal(values, lit.getLexicalForm(), Values.iri(values, lit.getDatatype().getIRIString()));
      }
      return Values.literal(values, lit.getLexicalForm());
    }
    if (term instanceof BlankNode blankNode) {
      if ("".equals(blankNode.uniqueReference())) {
        throw new IllegalArgumentException("BlankNode identifier must not be empty");
      }
      return Values.bnode(values, blankNode.uniqueReference());
    }
    throw new IllegalArgumentException("Unsupported RDFTerm type: " + term.getClass());
  }

  private static void rejectDirLangString(Literal literal) {
    if (literal.getDatatype() != null && RDF.DIRLANGSTRING.stringValue().equals(literal.getDatatype().getIRIString())) {
      throw new IllegalArgumentException(
          "RDF 1.2 directional language string is not supported by the port data model (" + RDF.DIRLANGSTRING + ")");
    }
  }

  /**
   * Rejects an RDF 1.2 term — a triple term or a directional language string — which the port data
   * model cannot represent but an RDF4J store accepts.
   *
   * @param value the RDF4J value read from the store, or about to be added to it; may be {@code null}
   * @param position where the value was found, for the message (e.g. {@code "object of <p>"})
   * @throws IllegalStateException if {@code value} is a triple term or a literal with a base
   *     direction
   */
  public static void requireRDF11Term(Value value, String position) {
    if (value instanceof org.eclipse.rdf4j.model.TripleTerm) {
      throw unsupported("triple term", position);
    }
    if (value instanceof org.eclipse.rdf4j.model.Literal literal
        && literal.getBaseDirection() != org.eclipse.rdf4j.model.Literal.BaseDirection.NONE) {
      throw unsupported("directional language string", position);
    }
  }

  private static IllegalStateException unsupported(String kind, String position) {
    return new IllegalStateException("RDF 1.2 " + kind + " is not supported by the port data model (" + position + ")");
  }

  /**
   * Rejects every statement whose object is an RDF 1.2 term, see
   * {@link #requireRDF11Term(Value, String)}.
   *
   * @param statements the statements read from the store
   * @throws IllegalStateException if one of them has a triple term or a directional language string
   *     as object
   */
  public static void requireRDF11Terms(Iterable<org.eclipse.rdf4j.model.Statement> statements) {
    for (final org.eclipse.rdf4j.model.Statement statement : statements) {
      requireRDF11Term(statement.getObject(), "object of " + statement.getPredicate());
    }
  }

  /**
   * Converts the triples of a port graph to RDF4J statements (without a context). Callers run
   * this before touching the backend, so that reading the caller's graph and converting its
   * terms stay outside the storage-exception translation.
   *
   * @param triples the caller's triples
   * @return the statements, in the graph's stream order
   */
  public static List<Statement> toStatements(final ReadableGraph triples) {
    final SimpleValueFactory values = SimpleValueFactory.getInstance();
    return triples.stream()
        .map(triple -> values.createStatement(toRDF4JResource(triple.getSubject()), toRDF4JIRI(triple.getPredicate()),
            toRDF4JValue(triple.getObject())))
        .toList();
  }
}
