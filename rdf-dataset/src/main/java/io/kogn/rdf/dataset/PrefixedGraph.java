// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.dataset;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

import io.kogn.rdf.terms.Graph;

/**
 * A graph together with the prefixes of the document it was read from, as
 * {@link PrefixedGraphImport} returns it.
 *
 * <p>The prefixes are not part of the graph: they say how the author of the document shortened its
 * IRIs, and the triples are the same without them. They have the form
 * {@link GraphExport#write(java.io.OutputStream, io.kogn.rdf.terms.ReadableGraph, String, Map)}
 * takes.</p>
 *
 * @param graph the graph; not copied, so it stays as modifiable as it was handed in
 * @param prefixes prefix names without the colon, mapped to namespace IRIs; the empty string is the
 *     empty prefix. Copied, unmodifiable, and iterated in the order of the map handed in
 */
public record PrefixedGraph(Graph graph, Map<String, String> prefixes) {

  /**
   * Creates the pair, copying the prefixes. Their names and namespaces are not checked.
   *
   * @throws NullPointerException if an argument, or a key or value of {@code prefixes}, is
   *     {@code null}
   */
  public PrefixedGraph {
    Objects.requireNonNull(graph, "graph must not be null");
    Objects.requireNonNull(prefixes, "prefixes must not be null");
    // not Map.copyOf, which does not keep the order
    final Map<String, String> copy = new LinkedHashMap<>();
    prefixes.forEach((prefix, namespace) -> copy.put(Objects.requireNonNull(prefix, "a prefix must not be null"),
        Objects.requireNonNull(namespace, () -> "the namespace of prefix '" + prefix + "' must not be null")));
    prefixes = Collections.unmodifiableMap(copy);
  }
}
