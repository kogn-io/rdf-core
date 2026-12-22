// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.rdf4j;

import java.util.List;
import java.util.Objects;

import org.eclipse.rdf4j.model.BNode;
import org.eclipse.rdf4j.model.Model;
import org.eclipse.rdf4j.model.Resource;
import org.eclipse.rdf4j.model.Value;
import org.eclipse.rdf4j.model.ValueFactory;
import org.eclipse.rdf4j.model.impl.LinkedHashModel;
import org.eclipse.rdf4j.model.impl.SimpleValueFactory;

import io.kogn.rdf.rdf4j.internal.RDF4JConverters;
import io.kogn.rdf.terms.BlankNode;
import io.kogn.rdf.terms.BlankNodeOrIRI;
import io.kogn.rdf.terms.Graph;
import io.kogn.rdf.terms.IRI;
import io.kogn.rdf.terms.Literal;
import io.kogn.rdf.terms.RDF;
import io.kogn.rdf.terms.RDFList;
import io.kogn.rdf.terms.RDFTerm;
import io.kogn.rdf.terms.Triple;

/**
 * RDF4J-based implementation of the RDF factory.
 *
 * <p>It checks what the {@link RDF} contract names and no more. RDF4J's further checks (an IRI it
 * cannot parse, an ill-typed literal, an invalid language tag, an invalid blank node identifier) apply
 * when a term is added to a graph of {@link #createGraph()} or handed to a store.</p>
 */
public final class RDF4JFactory implements RDF {

  /** Checks nothing beyond the {@link RDF} contract, unlike the factory behind RDF4J's {@code Values}. */
  private static final ValueFactory VALUES = SimpleValueFactory.getInstance();

  /** Creates a factory using RDF4J's default {@link SimpleValueFactory}. */
  public RDF4JFactory() {
  }

  @Override
  public IRI createIRI(String iri) {
    return new RDF4JIRI(VALUES.createIRI(iri));
  }

  @Override
  public Literal createLiteral(String lexicalForm) {
    return new RDF4JLiteral(VALUES.createLiteral(lexicalForm));
  }

  @Override
  public Literal createLiteral(String lexicalForm, String languageTag) {
    return new RDF4JLiteral(VALUES.createLiteral(lexicalForm, languageTag));
  }

  @Override
  public Literal createLiteral(String lexicalForm, IRI datatype) {
    Objects.requireNonNull(datatype, "datatype must not be null");
    return new RDF4JLiteral(VALUES.createLiteral(lexicalForm, toValue(datatype)));
  }

  @Override
  public BlankNode createBlankNode() {
    return new RDF4JBlankNode(VALUES.createBNode());
  }

  @Override
  public BlankNode createBlankNode(String identifier) {
    Objects.requireNonNull(identifier, "identifier must not be null");
    if (identifier.isEmpty()) {
      throw new IllegalArgumentException("BlankNode identifier must not be empty");
    }
    return new RDF4JBlankNode(VALUES.createBNode(identifier));
  }

  @Override
  public Triple createTriple(BlankNodeOrIRI subject, IRI predicate, RDFTerm object) {
    Objects.requireNonNull(subject, "subject must not be null");
    Objects.requireNonNull(predicate, "predicate must not be null");
    Objects.requireNonNull(object, "object must not be null");
    return new RDF4JTriple((Resource) toValue(subject), toValue(predicate), toValue(object));
  }

  @Override
  public Graph createGraph() {
    return new RDF4JGraph();
  }

  @Override
  public RDFList createRDFList(List<RDFTerm> items) {
    if (items == null || items.isEmpty()) {
      return RDFList.empty();
    }

    // Build the bare rdf:first/rdf:rest chain ourselves: RDFCollections.asRDF would add an
    // rdf:type rdf:List triple on the head, which SimpleRdf does not emit.
    Model model = new LinkedHashModel();
    BNode listHead = VALUES.createBNode();
    BNode node = listHead;
    for (int i = 0; i < items.size(); i++) {
      model.add(node, org.eclipse.rdf4j.model.vocabulary.RDF.FIRST, toValue(items.get(i)));
      boolean last = i == items.size() - 1;
      Resource rest = last ? org.eclipse.rdf4j.model.vocabulary.RDF.NIL : VALUES.createBNode();
      model.add(node, org.eclipse.rdf4j.model.vocabulary.RDF.REST, rest);
      if (!last) {
        node = (BNode) rest;
      }
    }

    Graph listGraph = new RDF4JGraph(model);
    BlankNode head = new RDF4JBlankNode(listHead);

    return new RDFList(head, listGraph);
  }

  /** Takes a term by value, whatever its implementation, under the rules of the {@code create*} methods. */
  static Value toValue(final RDFTerm term) {
    return RDF4JConverters.toRDF4JValue(term, VALUES);
  }

  /** As {@link #toValue(RDFTerm)}, for an IRI. */
  static org.eclipse.rdf4j.model.IRI toValue(final IRI iri) {
    Objects.requireNonNull(iri, "iri must not be null");
    return (org.eclipse.rdf4j.model.IRI) RDF4JConverters.toRDF4JValue(iri, VALUES);
  }
}
