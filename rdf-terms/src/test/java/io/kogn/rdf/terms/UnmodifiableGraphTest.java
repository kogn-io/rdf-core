// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.terms;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class UnmodifiableGraphTest {

  private static final RDF RDF_FACTORY = new SimpleRdf();
  private static final Triple FIRST = RDF_FACTORY.createTriple(iri("s"), iri("p"), iri("o1"));
  private static final Triple SECOND = RDF_FACTORY.createTriple(iri("s"), iri("p"), iri("o2"));

  @Test
  void ofRejectsNullGraphAtTheCaller() {
    assertThatThrownBy(() -> UnmodifiableGraph.of(null)).isInstanceOf(NullPointerException.class)
        .hasMessageContaining("graph");
  }

  @Test
  void ofReturnsAnAlreadyUnmodifiableGraphAsIs() {
    final ReadableGraph view = UnmodifiableGraph.of(new SimpleGraph());

    assertThat(UnmodifiableGraph.of(view)).isSameAs(view);
  }

  @Test
  void readsAnswerLikeTheWrappedGraph() {
    final Graph graph = new SimpleGraph();
    graph.add(FIRST);
    graph.add(SECOND);

    final ReadableGraph view = UnmodifiableGraph.of(graph);

    assertThat(view.size()).isEqualTo(2);
    assertThat(view.isEmpty()).isFalse();
    assertThat(view.contains(FIRST)).isTrue();
    assertThat(view.contains(RDF_FACTORY.createTriple(iri("s"), iri("p"), iri("other")))).isFalse();
    assertThat(view.stream()).containsExactly(FIRST, SECOND);
    assertThat(view.stream(null, null, SECOND.getObject())).containsExactly(SECOND);
  }

  @Test
  void isAViewThatFollowsChangesOfTheWrappedGraph() {
    final Graph graph = new SimpleGraph();
    final ReadableGraph view = UnmodifiableGraph.of(graph);
    assertThat(view.isEmpty()).isTrue();

    graph.add(FIRST);

    assertThat(view.contains(FIRST)).isTrue();
    assertThat(view.size()).isEqualTo(1);
  }

  @Test
  void cannotBeCastBackToAMutableGraph() {
    assertThat(UnmodifiableGraph.of(new SimpleGraph())).isNotInstanceOf(Graph.class);
  }

  private static IRI iri(final String local) {
    return RDF_FACTORY.createIRI("http://example.org/" + local);
  }
}
