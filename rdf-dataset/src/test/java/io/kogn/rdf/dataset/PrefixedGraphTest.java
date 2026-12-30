// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.dataset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.kogn.rdf.terms.Graph;
import io.kogn.rdf.terms.SimpleRdf;

/** {@link PrefixedGraph} keeps its own ordered, unmodifiable copy of the prefixes. */
class PrefixedGraphTest {

  private final Graph graph = new SimpleRdf().createGraph();

  @Test
  @DisplayName("the prefixes are an unmodifiable copy in the order handed in")
  void copiesPrefixesInOrder() {
    final Map<String, String> prefixes = new LinkedHashMap<>();
    prefixes.put("z", "https://example.org/z#");
    prefixes.put("", "https://example.org/");
    prefixes.put("a", "https://example.org/a#");

    final PrefixedGraph prefixed = new PrefixedGraph(graph, prefixes);
    prefixes.clear();

    assertThat(prefixed.graph()).isSameAs(graph);
    assertThat(prefixed.prefixes().keySet()).containsExactly("z", "", "a");
    assertThatThrownBy(() -> prefixed.prefixes().put("b", "https://example.org/b#"))
        .isInstanceOf(UnsupportedOperationException.class);
  }

  @Test
  @DisplayName("a null argument, prefix or namespace is a NullPointerException")
  void rejectsNull() {
    final Map<String, String> none = Map.of();
    final Map<String, String> nullPrefix = Collections.singletonMap(null, "https://example.org/");
    final Map<String, String> nullNamespace = Collections.singletonMap("ex", null);

    assertThatThrownBy(() -> new PrefixedGraph(null, none)).isExactlyInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> new PrefixedGraph(graph, null)).isExactlyInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> new PrefixedGraph(graph, nullPrefix)).isExactlyInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> new PrefixedGraph(graph, nullNamespace)).isExactlyInstanceOf(NullPointerException.class);
  }
}
