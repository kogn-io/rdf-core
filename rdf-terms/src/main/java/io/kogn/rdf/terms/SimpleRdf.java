// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.terms;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import io.kogn.rdf.terms.vocab.VocabRdf;

/**
 * Default library-free {@link RDF} factory backed by value-based term records.
 *
 * <p>Creates {@link SimpleIRI} IRIs, in-memory {@link SimpleGraph}s and the
 * pure-Java term implementations ({@code SimpleBlankNode}, {@code SimpleLiteral},
 * {@code SimpleTriple}) without depending on any RDF backend. This is the
 * reference implementation used when no backend-specific {@link RDF} is wired in.</p>
 */
public class SimpleRdf implements RDF {

  private static final String XSD_STRING = "http://www.w3.org/2001/XMLSchema#string";
  private static final String LANG_STRING = "http://www.w3.org/1999/02/22-rdf-syntax-ns#langString";
  private static final String DIR_LANG_STRING = "http://www.w3.org/1999/02/22-rdf-syntax-ns#dirLangString";

  private static final IRI XSD_STRING_IRI = new SimpleIRI(XSD_STRING);
  private static final IRI LANG_STRING_IRI = new SimpleIRI(LANG_STRING);

  /** Creates a new {@code SimpleRdf} factory. */
  public SimpleRdf() {
  }

  @Override
  public IRI createIRI(String iri) {
    return new SimpleIRI(iri);
  }

  @Override
  public Literal createLiteral(String lexicalForm) {
    return new SimpleLiteral(lexicalForm, XSD_STRING_IRI, null);
  }

  @Override
  public Literal createLiteral(String lexicalForm, String languageTag) {
    Objects.requireNonNull(languageTag, "languageTag must not be null");
    return new SimpleLiteral(lexicalForm, LANG_STRING_IRI, languageTag);
  }

  @Override
  public Literal createLiteral(String lexicalForm, IRI datatype) {
    Objects.requireNonNull(datatype, "datatype must not be null");
    return new SimpleLiteral(lexicalForm, own(datatype), null);
  }

  @Override
  public BlankNode createBlankNode() {
    return new SimpleBlankNode(UUID.randomUUID().toString());
  }

  @Override
  public BlankNode createBlankNode(String identifier) {
    return new SimpleBlankNode(identifier);
  }

  @Override
  public Triple createTriple(BlankNodeOrIRI subject, IRI predicate, RDFTerm object) {
    Objects.requireNonNull(subject, "subject must not be null");
    Objects.requireNonNull(predicate, "predicate must not be null");
    Objects.requireNonNull(object, "object must not be null");
    return new SimpleTriple((BlankNodeOrIRI) own(subject), own(predicate), own(object));
  }

  @Override
  public Graph createGraph() {
    return new SimpleGraph();
  }

  @Override
  public RDFList createRDFList(List<RDFTerm> items) {
    if (items == null || items.isEmpty()) {
      return RDFList.empty();
    }

    Graph graph = createGraph();
    BlankNode head = createBlankNode();
    BlankNode node = head;
    for (int i = 0; i < items.size(); i++) {
      graph.add(node, VocabRdf.FIRST, own(items.get(i)));
      boolean last = i == items.size() - 1;
      RDFTerm rest = last ? VocabRdf.NIL : createBlankNode();
      graph.add(node, VocabRdf.REST, rest);
      if (!last) {
        node = (BlankNode) rest;
      }
    }
    return new RDFList(head, graph);
  }

  private static IRI own(final IRI iri) {
    return iri instanceof SimpleIRI ? iri : new SimpleIRI(iri.getIRIString());
  }

  /** Takes a term by value: a term of another implementation is re-created under the rules of this factory. */
  private static RDFTerm own(final RDFTerm term) {
    Objects.requireNonNull(term, "term must not be null");
    return switch (term) {
    case SimpleIRI iri -> iri;
    case SimpleBlankNode blankNode -> blankNode;
    case SimpleLiteral literal -> literal;
    case IRI iri -> own(iri);
    case BlankNode blankNode -> new SimpleBlankNode(blankNode.uniqueReference());
    case Literal literal -> own(literal);
    default -> throw new IllegalArgumentException("Unsupported RDFTerm type: " + term.getClass());
    };
  }

  private static Literal own(final Literal literal) {
    final IRI datatype = literal.getDatatype() == null ? XSD_STRING_IRI : literal.getDatatype();
    final Optional<String> languageTag = literal.getLanguageTag();
    if (languageTag.isEmpty()) {
      return new SimpleLiteral(literal.getLexicalForm(), own(datatype), null);
    }
    if (DIR_LANG_STRING.equals(datatype.getIRIString())) {
      throw new IllegalArgumentException(
          "a directional language string (rdf:dirLangString) is RDF 1.2 and has no representation in this data model");
    }
    return new SimpleLiteral(literal.getLexicalForm(), LANG_STRING_IRI, languageTag.get());
  }

  record SimpleBlankNode(String identifier) implements BlankNode {

    SimpleBlankNode {
      Objects.requireNonNull(identifier, "blank node identifier must not be null");
      if (identifier.isEmpty()) {
        throw new IllegalArgumentException("BlankNode identifier must not be empty");
      }
    }

    @Override
    public String uniqueReference() {
      return identifier;
    }

    @Override
    public String ntriplesString() {
      return NTriples.blankNode(identifier);
    }

    @Override
    public boolean equals(Object obj) {
      if (this == obj)
        return true;
      if (!(obj instanceof BlankNode other))
        return false;
      return identifier.equals(other.uniqueReference());
    }

    @Override
    public int hashCode() {
      return identifier.hashCode();
    }

    @Override
    public String toString() {
      return "_:" + identifier;
    }
  }

  record SimpleLiteral(String lexicalForm, IRI datatype, String langTag) implements Literal {

    SimpleLiteral {
      Objects.requireNonNull(lexicalForm, "lexicalForm must not be null");
      langTag = langTag == null ? null : langTag.toLowerCase(Locale.ROOT);
      Objects.requireNonNull(datatype, "datatype must not be null");
      if (langTag != null && langTag.isEmpty()) {
        throw new IllegalArgumentException("Language tag must not be empty");
      }
      if (langTag == null && requiresLanguageTag(datatype)) {
        throw new IllegalArgumentException("Datatype " + datatype.getIRIString() + " requires a language tag");
      }
    }

    private static boolean requiresLanguageTag(final IRI datatype) {
      return LANG_STRING.equals(datatype.getIRIString()) || DIR_LANG_STRING.equals(datatype.getIRIString());
    }

    @Override
    public String getLexicalForm() {
      return lexicalForm;
    }

    @Override
    public IRI getDatatype() {
      return datatype;
    }

    @Override
    public Optional<String> getLanguageTag() {
      return Optional.ofNullable(langTag);
    }

    @Override
    public String ntriplesString() {
      return NTriples.literal(lexicalForm, datatype.getIRIString(), langTag);
    }

    @Override
    public boolean equals(Object obj) {
      if (this == obj)
        return true;
      if (!(obj instanceof Literal other))
        return false;
      return lexicalForm.equals(other.getLexicalForm()) && datatype.equals(other.getDatatype())
          && getLanguageTag().equals(other.getLanguageTag());
    }

    @Override
    public int hashCode() {
      return Objects.hash(getLexicalForm(), getDatatype(), getLanguageTag());
    }

    @Override
    public String toString() {
      try {
        return ntriplesString();
      } catch (IllegalArgumentException e) {
        return "\"" + lexicalForm + "\"" + (langTag == null ? "^^" + datatype : "@" + langTag);
      }
    }
  }

  record SimpleTriple(BlankNodeOrIRI subject, IRI predicate, RDFTerm object) implements Triple {

    SimpleTriple {
      Objects.requireNonNull(subject, "subject must not be null");
      Objects.requireNonNull(predicate, "predicate must not be null");
      Objects.requireNonNull(object, "object must not be null");
    }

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
      if (this == obj)
        return true;
      if (!(obj instanceof Triple other))
        return false;
      return subject.equals(other.getSubject()) && predicate.equals(other.getPredicate())
          && object.equals(other.getObject());
    }

    @Override
    public int hashCode() {
      return Objects.hash(subject, predicate, object);
    }

    @Override
    public String toString() {
      return subject + " " + predicate + " " + object + " .";
    }
  }
}
