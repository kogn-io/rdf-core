// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.versioning;

import java.util.List;
import java.util.Objects;

import io.kogn.rdf.dataset.DatasetTx;
import io.kogn.rdf.terms.IRI;
import io.kogn.rdf.terms.RDFTerm;
import io.kogn.rdf.terms.ReadableGraph;

/**
 * The implementation of {@link VersioningMaintenance} for a dataset kept by
 * {@link ResourceVersioningNamedGraphs}: plain logic over a {@link DatasetTx}.
 *
 * <p>Stateless and safe for concurrent use; concurrency control is the transaction's.</p>
 */
public final class VersioningMaintenanceNamedGraphs implements VersioningMaintenance {

  /** Creates the maintenance; nothing is read or written here. */
  public VersioningMaintenanceNamedGraphs() {
  }

  @Override
  public void moveContentGraph(final DatasetTx tx, final IRI from, final IRI to) {
    Objects.requireNonNull(tx, "tx");
    Objects.requireNonNull(from, "from");
    Objects.requireNonNull(to, "to");
    ContentGraphBinding.requireNotReserved(from);
    ContentGraphBinding.requireNotReserved(to);
    if (from.equals(to)) {
      throw new IllegalArgumentException("content graph is to be moved onto itself: " + from.ntriplesString());
    }
    final List<RDFTerm> recorded = ContentGraphBinding.recorded(tx);
    if (recorded.isEmpty()) {
      throw new IllegalStateException(
          "dataset records no content graph, so there is none to move from " + from.ntriplesString());
    }
    if (!ContentGraphBinding.isExactly(recorded, from)) {
      throw new ContentGraphMismatchException(from, recorded);
    }
    if (tx.contains(to, null, null, null)) {
      throw new IllegalStateException("target of the move already holds triples: " + to.ntriplesString());
    }
    // The snapshot, unlike a pattern read, observes the whole graph on purpose: a draft written
    // concurrently must make the move fail, not stay behind in the old graph.
    final ReadableGraph content = tx.snapshot(from);
    if (!content.isEmpty()) {
      tx.add(to, content);
      tx.clear(from);
    }
    ContentGraphBinding.replace(tx, from, to);
  }
}
