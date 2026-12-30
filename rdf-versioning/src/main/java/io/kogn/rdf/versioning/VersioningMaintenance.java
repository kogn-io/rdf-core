// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.versioning;

import io.kogn.rdf.dataset.ConcurrencyConflictException;
import io.kogn.rdf.dataset.DatasetStorageException;
import io.kogn.rdf.dataset.DatasetTransactor;
import io.kogn.rdf.dataset.DatasetTx;
import io.kogn.rdf.terms.IRI;

/**
 * Maintenance of a versioned dataset as a whole, beside the work with its resources, which is
 * {@link ResourceVersioning} (ADR-0032).
 *
 * <p>An instance is bound to no content graph: the operation names the graphs it works on. Like
 * {@link ResourceVersioning} it takes the caller's open {@link DatasetTx}, never opens a
 * transaction of its own and never retries.</p>
 */
public interface VersioningMaintenance {

  /**
   * Moves the content graph of a versioned dataset from one IRI to another: every triple of
   * {@code from} is in {@code to} afterwards, {@code from} is empty, and the
   * {@link VersioningGraphs#CONFIG config graph} records {@code to}.
   *
   * <p>The whole graph moves, triples written past the library included, or none of it: a triple
   * the data model cannot represent or the backend rejects on reading, as a SPARQL update can
   * store it, makes the move fail before the first write. Proxy IRIs, blank nodes, published
   * view, versions, history and revision counters stay as they are, so a {@link RevisionToken}
   * from before the move stays valid. The IRI of the graph is not rewritten where it occurs as a
   * term in a triple.</p>
   *
   * <p><strong>Instances bound to the old IRI.</strong> From the commit on, every operation of a
   * {@link ResourceVersioning} created for {@code from} fails with
   * {@link ContentGraphMismatchException}; create one for {@code to}. Queries and writes of the
   * application that name the old graph are not checked by anything: they find it empty, or
   * fill it again.</p>
   *
   * <p><strong>Preconditions.</strong> {@code from} must be the content graph the dataset records.
   * A repeated move therefore fails, with {@code to} as the
   * {@linkplain ContentGraphMismatchException#recorded() recorded} graph. {@code to} must hold no
   * triple: merging would turn what it holds into drafts, and nothing could separate the two
   * again. All of this is checked before the first write, so a caller that catches the failure
   * inside the transaction and commits finds the dataset as it was.</p>
   *
   * <p><strong>Concurrency and cost.</strong> The move reads the binding, all of {@code from} and
   * whether {@code to} holds a triple. On a backend that tracks what a transaction read, as the
   * RDF4J backend does under {@code SERIALIZABLE}, it fails with
   * {@link ConcurrencyConflictException} if a transaction that changed the content graph or wrote
   * to {@code to} commits before it. Every operation of {@link ResourceVersioning} reads the
   * binding, so one that is still open when the move commits fails the same way and has written
   * nothing to the old graph. A write past the library that does not read the binding is not
   * protected. If it commits after the move, whatever it adds to or clears in either graph takes
   * effect on the moved dataset: triples added to {@code from} stay behind there, triples added to
   * {@code to} join the content graph, and a clear of {@code to} removes the content just moved. Run
   * the move while no other writer is active. The content graph is held in memory during the move,
   * and the cost grows with its size.</p>
   *
   * @param tx the caller's open transaction; must not be {@code null}
   * @param from the content graph the dataset is bound to; must not be {@code null} and its IRI
   *     must not start with {@link VersioningGraphs#PREFIX}
   * @param to the new content graph; must not be {@code null} or equal to {@code from}, and its
   *     IRI must not start with {@link VersioningGraphs#PREFIX}
   * @throws ContentGraphMismatchException if the dataset records another content graph than
   *     {@code from}, or, written past the library, more than one value
   * @throws IllegalArgumentException if {@code from} equals {@code to}, if one of them is under
   *     {@link VersioningGraphs#PREFIX}, or if the backend rejects {@code to} or a term stored
   *     in {@code from}, such as an ill-typed literal
   * @throws IllegalStateException if {@code tx} has already ended, the dataset records no content
   *     graph, {@code to} holds a triple, or {@code from} holds an RDF 1.2 triple term or
   *     directional language string (see {@link DatasetTx#snapshot(IRI)})
   * @throws DatasetStorageException if the backend fails; the transaction must then be rolled
   *     back, which {@link DatasetTransactor#inTransaction} does if the exception leaves it
   * @throws NullPointerException if an argument is {@code null}
   */
  void moveContentGraph(DatasetTx tx, IRI from, IRI to);
}
