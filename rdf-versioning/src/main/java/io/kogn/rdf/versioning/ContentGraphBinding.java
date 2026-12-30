// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.versioning;

import java.util.List;

import io.kogn.rdf.dataset.DatasetTx;
import io.kogn.rdf.terms.Graph;
import io.kogn.rdf.terms.IRI;
import io.kogn.rdf.terms.RDFTerm;
import io.kogn.rdf.terms.SimpleGraph;
import io.kogn.rdf.terms.Triple;

/**
 * The record of a versioned dataset's content graph in the {@link VersioningGraphs#CONFIG config
 * graph} (ADR-0023): one triple, read by every operation, written on first use and by a move.
 */
final class ContentGraphBinding {

  private ContentGraphBinding() {
  }

  /** Rejects a content graph in the namespace reserved for the graphs of the library. */
  static void requireNotReserved(final IRI contentGraph) {
    if (contentGraph.getIRIString().startsWith(VersioningGraphs.PREFIX)) {
      throw new IllegalArgumentException("content graph must not be under " + VersioningGraphs.PREFIX
          + ", which is reserved for the graphs of the library: " + contentGraph.ntriplesString());
    }
  }

  /**
   * The recorded values, empty if the dataset is not bound. Anything but a single IRI was written
   * past the library.
   */
  static List<RDFTerm> recorded(final DatasetTx tx) {
    final IRI config = VersioningGraphs.CONFIG;
    // First-insert guard through contains, not ASK (ADR-0008, ADR-0022): with a fixed
    // subject and predicate the backend answers it from its own pattern lookup.
    if (!tx.contains(config, config, VocabVersioning.CONTENT_GRAPH, null)) {
      return List.of();
    }
    return tx.match(config, config, VocabVersioning.CONTENT_GRAPH, null).stream().map(Triple::getObject).toList();
  }

  /** Whether {@code recorded} is exactly {@code contentGraph}. */
  static boolean isExactly(final List<RDFTerm> recorded, final IRI contentGraph) {
    return recorded.size() == 1 && contentGraph.equals(recorded.getFirst());
  }

  /** Records {@code contentGraph}; the caller has checked that nothing is recorded. */
  static void write(final DatasetTx tx, final IRI contentGraph) {
    tx.add(VersioningGraphs.CONFIG, triple(contentGraph));
  }

  /** Replaces the recorded {@code from} by {@code to}. */
  static void replace(final DatasetTx tx, final IRI from, final IRI to) {
    tx.remove(VersioningGraphs.CONFIG, triple(from));
    write(tx, to);
  }

  private static Graph triple(final IRI contentGraph) {
    final Graph binding = new SimpleGraph();
    binding.add(VersioningGraphs.CONFIG, VocabVersioning.CONTENT_GRAPH, contentGraph);
    return binding;
  }
}
