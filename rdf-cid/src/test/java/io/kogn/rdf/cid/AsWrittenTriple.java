// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.cid;

import java.util.Objects;

import io.kogn.rdf.terms.BlankNodeOrIRI;
import io.kogn.rdf.terms.IRI;
import io.kogn.rdf.terms.RDF;
import io.kogn.rdf.terms.RDFTerm;
import io.kogn.rdf.terms.SimpleRdf;
import io.kogn.rdf.terms.Triple;

/**
 * A triple that holds its components as they are given. {@link SimpleRdf} takes the components by value, as the
 * {@link RDF} contract asks, so only such a triple still carries a term of a foreign implementation, for instance an
 * {@link AsWrittenLiteral}, to rdf-cid.
 *
 * @param subject the subject
 * @param predicate the predicate
 * @param object the object
 */
public record AsWrittenTriple(BlankNodeOrIRI subject, IRI predicate, RDFTerm object) implements Triple {

  @Override
  public BlankNodeOrIRI getSubject() {
    return subject;
  }

  @Override
  public IRI getPredicate() {
    return predicate;
  }

  @Override
  public RDFTerm getObject() {
    return object;
  }

  @Override
  public boolean equals(Object obj) {
    return obj instanceof Triple other && subject.equals(other.getSubject()) && predicate.equals(other.getPredicate())
        && object.equals(other.getObject());
  }

  @Override
  public int hashCode() {
    return Objects.hash(subject, predicate, object);
  }
}
