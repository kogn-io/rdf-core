// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.rdf4j;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.stream.Stream;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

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
 * Pins the rule of {@link RDF} for a term of another implementation handed to a factory method: every
 * factory takes it by value, under the rules of its own {@code create*} methods. What one factory
 * accepts or rejects, the other does too.
 */
class RDFFactoryForeignTermsCrossBackendTest {

  private static final String XSD = "http://www.w3.org/2001/XMLSchema#";
  private static final String RDF_NS = "http://www.w3.org/1999/02/22-rdf-syntax-ns#";
  private static final IRI S = new ForeignIRI("http://example.org/s");
  private static final IRI P = new ForeignIRI("http://example.org/p");

  /** Positions a term can be handed to a factory in; each returns the term as the factory took it. */
  private static final List<Position> TERM_POSITIONS = List.of(
      new Position("object", (rdf, term) -> rdf.createTriple(S, P, term).getObject()),
      new Position("list item", (rdf, term) -> firstItem(rdf.createRDFList(List.of(term)).graph().stream())));
  private static final Position SUBJECT = new Position("subject",
      (rdf, term) -> rdf.createTriple((BlankNodeOrIRI) term, P, S).getSubject());
  private static final Position PREDICATE = new Position("predicate",
      (rdf, term) -> rdf.createTriple(S, (IRI) term, S).getPredicate());
  private static final Position DATATYPE = new Position("datatype",
      (rdf, term) -> rdf.createLiteral("x", (IRI) term).getDatatype());

  static Stream<Arguments> malformedTerms() {
    final List<RDFTerm> iris = List.of(new ForeignIRI(""), new ForeignIRI("no-colon"));
    final List<RDFTerm> blankNodes = List.of(new ForeignBlankNode(""));
    final List<RDFTerm> others = List.of(new ForeignLiteral("x", new ForeignIRI(RDF_NS + "langString"), null),
        new ForeignLiteral("x", new ForeignIRI(RDF_NS + "dirLangString"), null),
        new ForeignLiteral("x", new ForeignIRI(RDF_NS + "dirLangString"), "en"),
        new ForeignLiteral("x", new ForeignIRI("no-colon"), null),
        new ForeignLiteral("x", new ForeignIRI(RDF_NS + "langString"), ""), new UnknownTerm());
    return combine(iris, blankNodes, others);
  }

  static Stream<Arguments> termsWithoutAValue() {
    return combine(List.of(new ForeignIRI(null)), List.of(new ForeignBlankNode(null)),
        List.of(new ForeignLiteral(null, new ForeignIRI(XSD + "string"), null)));
  }

  static Stream<Arguments> acceptedTerms() {
    final List<RDFTerm> iris = List.of(new ForeignIRI("http://example.org/a"), new ForeignIRI("http://a b"),
        new ForeignIRI("http://example.org/a#b#c"), new ForeignIRI(":"));
    final List<RDFTerm> blankNodes = List.of(new ForeignBlankNode("b1"), new ForeignBlankNode("a b"),
        new ForeignBlankNode("-x"));
    final List<RDFTerm> literals = List.of(new ForeignLiteral("x", new ForeignIRI(XSD + "string"), null),
        new ForeignLiteral("abc", new ForeignIRI(XSD + "integer"), null),
        new ForeignLiteral("x", new ForeignIRI("http://a b"), null),
        new ForeignLiteral("x", new ForeignIRI(RDF_NS + "langString"), "EN-gb"),
        new ForeignLiteral("x", new ForeignIRI(RDF_NS + "langString"), "e n"));
    return combine(iris, blankNodes, literals);
  }

  @ParameterizedTest(name = "{0}: {2} as {1}")
  @MethodSource("malformedTerms")
  void aMalformedForeignTermIsAnIllegalArgument(final RDF rdf, final Position position, final RDFTerm term) {
    assertThatThrownBy(() -> position.hand().apply(rdf, term)).isInstanceOf(IllegalArgumentException.class);
  }

  @ParameterizedTest(name = "{0}: {2} as {1}")
  @MethodSource("termsWithoutAValue")
  void aForeignTermReturningNullIsANullPointerException(final RDF rdf, final Position position, final RDFTerm term) {
    assertThatThrownBy(() -> position.hand().apply(rdf, term)).isInstanceOf(NullPointerException.class);
  }

  @ParameterizedTest(name = "{0}: {2} as {1}")
  @MethodSource("acceptedTerms")
  void aForeignTermIsTakenByValue(final RDF rdf, final Position position, final RDFTerm term) {
    final RDFTerm taken = position.hand().apply(rdf, term);

    final RDFTerm own = createdFromTheValueOf(rdf, term);
    assertThat(taken).isEqualTo(own).hasSameHashCodeAs(own).isExactlyInstanceOf(own.getClass());
  }

  @ParameterizedTest(name = "{0}: {2} as {1}")
  @MethodSource("acceptedTerms")
  void aTermOfTheFactoryItselfIsAcceptedInEveryPosition(final RDF rdf, final Position position, final RDFTerm term) {
    final RDFTerm own = createdFromTheValueOf(rdf, term);

    assertThat(position.hand().apply(rdf, own)).isEqualTo(own);
  }

  static Stream<RDF> factories() {
    return Stream.of(new SimpleRdf(), new RDF4JFactory());
  }

  @ParameterizedTest
  @MethodSource("factories")
  void aNullListItemIsANullPointerException(final RDF rdf) {
    final List<RDFTerm> items = new ArrayList<>();
    items.add(null);

    assertThatThrownBy(() -> rdf.createRDFList(items)).isInstanceOf(NullPointerException.class);
  }

  @ParameterizedTest
  @MethodSource("factories")
  void aForeignLiteralWithoutADatatypeIsAnXsdString(final RDF rdf) {
    final RDFTerm taken = rdf.createTriple(S, P, new ForeignLiteral("x", null, null)).getObject();

    assertThat(taken).isEqualTo(rdf.createLiteral("x"));
  }

  @ParameterizedTest
  @MethodSource("factories")
  void aLanguageTagDecidesOverTheDatatypeBesideIt(final RDF rdf) {
    for (final String datatype : List.of(XSD + "integer", "no-colon")) {
      final RDFTerm taken = rdf.createTriple(S, P, new ForeignLiteral("x", new ForeignIRI(datatype), "en")).getObject();

      assertThat(taken).isEqualTo(rdf.createLiteral("x", "en"));
    }
  }

  /** Terms and triples that follow the {@code hashCode} contract mix with those of either factory. */
  @ParameterizedTest
  @MethodSource("factories")
  void anImplementationWithTheDocumentedHashCodeIsInterchangeable(final RDF rdf) {
    final List<Literal> literals = List.of(new ForeignLiteral("x", new ForeignIRI(XSD + "string"), null),
        new ForeignLiteral("x", new ForeignIRI(RDF_NS + "langString"), "en-gb"));
    for (final Literal literal : literals) {
      final Triple foreign = new ForeignTriple(S, P, literal);
      final Triple own = rdf.createTriple(S, P, literal);
      final Graph graph = rdf.createGraph();
      graph.add(foreign);
      graph.add(own);

      assertThat(own.getObject()).isEqualTo(literal).hasSameHashCodeAs(literal);
      assertThat(literal).isEqualTo(own.getObject());
      assertThat(own).isEqualTo(foreign).hasSameHashCodeAs(foreign);
      assertThat(foreign).isEqualTo(own);
      assertThat(graph.size()).isEqualTo(1);
      assertThat(graph.contains(own)).isTrue();
      assertThat(graph.contains(foreign)).isTrue();
      assertThat(graph.stream(S, P, own.getObject())).hasSize(1);
      graph.remove(own);
      assertThat(graph.isEmpty()).isTrue();
    }
  }

  private static Stream<Arguments> combine(final List<RDFTerm> iris, final List<RDFTerm> blankNodes,
      final List<RDFTerm> literals) {
    return factories().flatMap(rdf -> {
      final List<Arguments> cases = new ArrayList<>();
      for (final Position position : TERM_POSITIONS) {
        Stream.of(iris, blankNodes, literals)
            .flatMap(List::stream)
            .forEach(term -> cases.add(Arguments.of(rdf, position, term)));
      }
      Stream.of(iris, blankNodes).flatMap(List::stream).forEach(term -> cases.add(Arguments.of(rdf, SUBJECT, term)));
      iris.forEach(term -> cases.add(Arguments.of(rdf, PREDICATE, term)));
      iris.forEach(term -> cases.add(Arguments.of(rdf, DATATYPE, term)));
      return cases.stream();
    });
  }

  private static RDFTerm createdFromTheValueOf(final RDF rdf, final RDFTerm term) {
    return switch (term) {
    case ForeignIRI iri -> rdf.createIRI(iri.getIRIString());
    case ForeignBlankNode blankNode -> rdf.createBlankNode(blankNode.uniqueReference());
    case ForeignLiteral literal when literal.tag() != null -> rdf.createLiteral(literal.lexicalForm(), literal.tag());
    case ForeignLiteral literal ->
      rdf.createLiteral(literal.lexicalForm(), rdf.createIRI(literal.datatype().getIRIString()));
    default -> throw new IllegalStateException("no value to create from: " + term);
    };
  }

  private static RDFTerm firstItem(final Stream<Triple> chain) {
    return chain.filter(triple -> triple.getPredicate().getIRIString().equals(RDF_NS + "first"))
        .findFirst()
        .orElseThrow()
        .getObject();
  }

  private record Position(String name, BiFunction<RDF, RDFTerm, RDFTerm> hand) {

    @Override
    public String toString() {
      return name;
    }
  }

  private record ForeignIRI(String iri) implements IRI {

    @Override
    public String getIRIString() {
      return iri;
    }

    @Override
    public String ntriplesString() {
      return "<" + iri + ">";
    }

    @Override
    public boolean equals(final Object obj) {
      return obj instanceof IRI other && Objects.equals(iri, other.getIRIString());
    }

    @Override
    public int hashCode() {
      return iri.hashCode();
    }
  }

  private record ForeignBlankNode(String label) implements BlankNode {

    @Override
    public String uniqueReference() {
      return label;
    }

    @Override
    public String ntriplesString() {
      return "_:" + label;
    }
  }

  private record ForeignLiteral(String lexicalForm, IRI datatype, String tag) implements Literal {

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
      return Optional.ofNullable(tag);
    }

    @Override
    public String ntriplesString() {
      return "\"" + lexicalForm + "\"";
    }

    @Override
    public boolean equals(final Object obj) {
      return obj instanceof Literal other && lexicalForm.equals(other.getLexicalForm())
          && datatype.equals(other.getDatatype()) && getLanguageTag().equals(other.getLanguageTag());
    }

    @Override
    public int hashCode() {
      return Objects.hash(getLexicalForm(), getDatatype(), getLanguageTag());
    }
  }

  private record ForeignTriple(BlankNodeOrIRI subject, IRI predicate, RDFTerm object) implements Triple {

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
    public boolean equals(final Object obj) {
      return obj instanceof Triple other && subject.equals(other.getSubject()) && predicate.equals(other.getPredicate())
          && object.equals(other.getObject());
    }

    @Override
    public int hashCode() {
      return Objects.hash(getSubject(), getPredicate(), getObject());
    }
  }

  /** A term that is neither an IRI, nor a blank node, nor a literal. */
  private record UnknownTerm() implements RDFTerm {

    @Override
    public String ntriplesString() {
      return "?";
    }
  }
}
