// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.rdf4j;

import java.util.Objects;

import org.eclipse.rdf4j.model.Resource;
import org.eclipse.rdf4j.model.Value;

import io.kogn.rdf.rdf4j.internal.RDF4JConverters;
import io.kogn.rdf.terms.BlankNodeOrIRI;
import io.kogn.rdf.terms.IRI;
import io.kogn.rdf.terms.RDFTerm;
import io.kogn.rdf.terms.Triple;

/**
 * RDF4J-based implementation of Triple.
 *
 * <p>The port data model has no RDF 1.2 triple terms ({@code <<( s p o )>>}) and no directional
 * language strings ({@code "x"@en--ltr}). A store can still hold them, because a SPARQL update
 * accepts them; wrapping a statement whose object is one of them is rejected on creation with an
 * {@link IllegalStateException}, so the failure shows up when the triples are read, not on first
 * access to the object.</p>
 */
public final class RDF4JTriple implements Triple {

  private final Resource subject;
  private final org.eclipse.rdf4j.model.IRI predicate;
  private final Value object;

  /**
   * Creates a triple from RDF4J subject, predicate and object values.
   *
   * @param subject the RDF4J subject (IRI or blank node)
   * @param predicate the RDF4J predicate IRI
   * @param object the RDF4J object value
   * @throws IllegalStateException if {@code object} is an RDF 1.2 triple term or directional language
   *     string, which the port data model cannot represent
   */
  RDF4JTriple(Resource subject, org.eclipse.rdf4j.model.IRI predicate, Value object) {
    RDF4JConverters.requireRDF11Term(object, "object of " + predicate);
    this.subject = subject;
    this.predicate = predicate;
    this.object = object;
  }

  @Override
  public BlankNodeOrIRI getSubject() {
    if (subject instanceof org.eclipse.rdf4j.model.IRI) {
      return new RDF4JIRI((org.eclipse.rdf4j.model.IRI) subject);
    } else if (subject instanceof org.eclipse.rdf4j.model.BNode) {
      return new RDF4JBlankNode((org.eclipse.rdf4j.model.BNode) subject);
    }
    throw new IllegalStateException("Unknown subject type: " + subject.getClass());
  }

  @Override
  public IRI getPredicate() {
    return new RDF4JIRI(predicate);
  }

  @Override
  public RDFTerm getObject() {
    if (object instanceof org.eclipse.rdf4j.model.IRI) {
      return new RDF4JIRI((org.eclipse.rdf4j.model.IRI) object);
    } else if (object instanceof org.eclipse.rdf4j.model.Literal) {
      return new RDF4JLiteral((org.eclipse.rdf4j.model.Literal) object);
    } else if (object instanceof org.eclipse.rdf4j.model.BNode) {
      return new RDF4JBlankNode((org.eclipse.rdf4j.model.BNode) object);
    }
    throw new IllegalStateException("Unknown object type: " + object.getClass());
  }

  @Override
  public boolean equals(Object obj) {
    if (this == obj)
      return true;
    if (!(obj instanceof Triple other))
      return false;
    return getSubject().equals(other.getSubject()) && getPredicate().equals(other.getPredicate())
        && getObject().equals(other.getObject());
  }

  @Override
  public int hashCode() {
    return Objects.hash(getSubject(), getPredicate(), getObject());
  }

  @Override
  public String toString() {
    return subject + " " + predicate + " " + object + " .";
  }
}
