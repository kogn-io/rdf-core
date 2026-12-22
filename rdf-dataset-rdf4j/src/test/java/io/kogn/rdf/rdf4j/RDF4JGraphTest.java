// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.rdf4j;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.eclipse.rdf4j.model.Model;
import org.eclipse.rdf4j.model.ValueFactory;
import org.eclipse.rdf4j.model.impl.LinkedHashModel;
import org.eclipse.rdf4j.model.impl.SimpleValueFactory;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.kogn.rdf.terms.BlankNodeOrIRI;
import io.kogn.rdf.terms.IRI;
import io.kogn.rdf.terms.RDFTerm;
import io.kogn.rdf.terms.ReadableGraph;
import io.kogn.rdf.terms.Triple;
import io.kogn.rdf.terms.vocab.VocabXsd;

/**
 * Unit tests for {@link RDF4JGraph}: a null subject fails with a named {@link NullPointerException}
 * (issue #85), and triples are matched regardless of the statement context a snapshot keeps
 * (issue #152 R1-1).
 */
class RDF4JGraphTest {

  private static final ValueFactory VF = SimpleValueFactory.getInstance();
  private static final IRI SUBJECT = RDF4JIRI.of("https://example.org/subject");
  private static final IRI GRAPH = RDF4JIRI.of("https://example.org/graph");
  private static final IRI PREDICATE = RDF4JIRI.of("https://example.org/predicate");
  private static final IRI OBJECT = RDF4JIRI.of("https://example.org/object");

  @Test
  @DisplayName("add with a null subject fails with a clear NullPointerException, not a bare NPE"
      + " out of Object#getClass on the unsupported-type fallback (issue #85)")
  void add_withNullSubject_throwsNullPointerExceptionWithMessage() {
    // given
    final RDF4JGraph graph = new RDF4JGraph();

    // when, then — the failure must name the violated precondition rather than surface as an
    // unqualified NullPointerException out of resource.getClass() on RDF4JConverters'
    // unsupported-type fallback.
    assertThatThrownBy(() -> graph.add(null, PREDICATE, OBJECT)).isInstanceOf(NullPointerException.class)
        .hasMessage("resource must not be null");
  }

  /** A graph over a model whose statement keeps its named-graph context. */
  private static RDF4JGraph graphWithContextualStatement() {
    final Model model = new LinkedHashModel();
    model.add(VF.createIRI(SUBJECT.getIRIString()), VF.createIRI(PREDICATE.getIRIString()),
        VF.createIRI(OBJECT.getIRIString()), VF.createIRI(GRAPH.getIRIString()));
    return new RDF4JGraph(model);
  }

  private static Triple triple() {
    return new RDF4JTriple(VF.createIRI(SUBJECT.getIRIString()), VF.createIRI(PREDICATE.getIRIString()),
        VF.createIRI(OBJECT.getIRIString()));
  }

  @Test
  @DisplayName("contains finds a triple whose statement carries a context (issue #152 R1-1)")
  void contains_ignoresStatementContext() {
    final RDF4JGraph graph = graphWithContextualStatement();

    assertThat(graph.contains(triple())).isTrue();
  }

  @Test
  @DisplayName("add of a triple already present under a context does not grow the graph (issue #152 R1-1)")
  void add_ofTripleAlreadyPresentUnderContext_doesNotDuplicate() {
    final RDF4JGraph graph = graphWithContextualStatement();

    graph.add(triple());
    graph.add(triple().getSubject(), triple().getPredicate(), triple().getObject());

    assertThat(graph.size()).isEqualTo(1);
  }

  @Test
  @DisplayName("remove deletes a triple that carries a context (issue #152 R1-1)")
  void remove_ignoresStatementContext() {
    final RDF4JGraph graph = graphWithContextualStatement();

    graph.remove(triple());

    assertThat(graph.isEmpty()).isTrue();
  }

  @Test
  @DisplayName("add rejects a blank node identifier the factory accepts, a lookup or removal does not")
  void invalidBlankNodeIdentifier_isRejectedByAddOnly() {
    final RDF4JFactory rdf = new RDF4JFactory();
    for (final String identifier : List.of("a b", "-x", "a.", "a.b", "a:b")) {
      final Triple triple = rdf.createTriple(rdf.createBlankNode(identifier), PREDICATE, rdf.createLiteral("x"));
      final RDF4JGraph graph = new RDF4JGraph();

      assertThatThrownBy(() -> graph.add(triple)).isInstanceOf(IllegalArgumentException.class);
      assertThat(graph.contains(triple)).isFalse();
      graph.remove(triple);
    }
  }

  @Test
  @DisplayName("add rejects an ill-typed literal the factory accepts, a lookup or removal does not")
  void illTypedLiteral_isRejectedByAddOnly() {
    final RDF4JFactory rdf = new RDF4JFactory();
    final Triple illTyped = rdf.createTriple(SUBJECT, PREDICATE, rdf.createLiteral("abc", VocabXsd.INTEGER));
    final RDF4JGraph graph = new RDF4JGraph();
    graph.add(triple());

    assertThatThrownBy(() -> graph.add(illTyped)).isInstanceOf(IllegalArgumentException.class);
    assertThat(graph.contains(illTyped)).isFalse();
    assertThat(graph.stream(null, null, illTyped.getObject())).isEmpty();
    graph.remove(illTyped);
    assertThat(graph.size()).isEqualTo(1);
  }

  @Test
  @DisplayName("the graph of a list finds its own triples, whatever the items are")
  void listGraph_containsItsOwnTriples() {
    final RDF4JFactory rdf = new RDF4JFactory();
    final ReadableGraph list = rdf
        .createRDFList(List.of(rdf.createLiteral("abc", VocabXsd.INTEGER), rdf.createIRI("http://a b"),
            rdf.createLiteral("x", "e n")))
        .graph();

    assertThat(list.stream()).hasSize(6).allMatch(list::contains);
    assertThat(list.toString()).contains("abc");
  }

  @Test
  @DisplayName("a lookup or removal names a missing predicate and rejects a term the factory would not create")
  void lookup_rejectsABrokenForeignTriple() {
    final RDF4JGraph graph = graphWithContextualStatement();
    final Triple withoutPredicate = foreignTriple(null);
    final Triple relativePredicate = foreignTriple(new IRI() {
      @Override
      public String getIRIString() {
        return "no-colon";
      }

      @Override
      public String ntriplesString() {
        return "<no-colon>";
      }
    });

    assertThatThrownBy(() -> graph.contains(withoutPredicate)).isInstanceOf(NullPointerException.class)
        .hasMessage("iri must not be null");
    assertThatThrownBy(() -> graph.remove(withoutPredicate)).isInstanceOf(NullPointerException.class)
        .hasMessage("iri must not be null");
    assertThatThrownBy(() -> graph.contains(relativePredicate)).isInstanceOf(IllegalArgumentException.class);
  }

  private static Triple foreignTriple(final IRI predicate) {
    return new Triple() {
      @Override
      public BlankNodeOrIRI getSubject() {
        return SUBJECT;
      }

      @Override
      public IRI getPredicate() {
        return predicate;
      }

      @Override
      public RDFTerm getObject() {
        return OBJECT;
      }
    };
  }
}
