// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.dataset;

import java.io.OutputStream;

import io.kogn.rdf.terms.IRI;

/**
 * Serialization port — writes a dataset, or one of its named graphs, to a byte stream.
 *
 * <p>Where {@link GraphStore#snapshot(IRI)} hands back an in-memory
 * {@link io.kogn.rdf.terms.ReadableGraph} of one named graph, this port produces the actual
 * document — Turtle, TriG, N-Triples or N-Quads (see {@link RdfFormat}) — that a dump, a backup
 * or an HTTP response body is made of.</p>
 *
 * <p><strong>Reading, not a unit of work.</strong> Export never mutates the dataset, and like
 * {@link SparqlQuery} it runs outside of any caller-visible transaction: each call is a
 * self-contained read against the current committed state of the store. It is deliberately not
 * part of {@link DatasetTx}, unlike the three ports that interface composes — a dump streams
 * for as long as the caller's sink takes to swallow it, and holding a transaction open for that
 * would make an unbounded, caller-paced I/O operation part of an atomic unit of work whose
 * conflict surface is the entire store. A caller who needs a serialized snapshot that is atomic
 * with its other work can take one inside a transaction with {@link DatasetTx#snapshot(IRI)} and
 * serialize the returned graph afterwards with {@link GraphExport}. See ADR-0013.</p>
 *
 * <p><strong>Literals stay as they are.</strong> In every format a literal keeps its lexical form
 * and its datatype: {@code "042"^^xsd:integer} is not written as {@code 42}, and two literals that
 * differ only in their lexical form stay two.</p>
 *
 * <p><strong>The stream belongs to the caller.</strong> Implementations write to it and flush
 * what they wrote before returning, but never close it — closing (and opening) is the caller's
 * business, since only the caller knows whether the stream is a file, a socket or a response
 * body that continues after the RDF. A failed export may leave a partial document behind: the
 * bytes already written are not taken back, so a caller retrying must discard them.</p>
 */
public interface DatasetExport {

  /**
   * Serializes the entire dataset — the union of all named graphs, every statement tagged
   * with the graph it belongs to — to {@code out}.
   *
   * <p>The format must be {@linkplain RdfFormat#isQuadCapable() quad-capable}: a
   * triple-only format has nowhere to put the graph name, so it would flatten distinct
   * named graphs into one document and silently lose which statement came from where.
   * Rejecting it is therefore a guard against silent data loss, not a formality — use
   * {@link #export(OutputStream, RdfFormat, IRI)} if a single graph is what you want in
   * Turtle or N-Triples.</p>
   *
   * <p><strong>The "every statement tagged" promise assumes the named-graphs-only model
   * is honoured.</strong> This port does not itself police that model — see
   * {@link SparqlUpdate} — so an {@code INSERT DATA} without a {@code GRAPH} clause can
   * leave statements in the store's default graph. Such statements are serialized
   * untagged (an unnamed block in TriG, no fourth term in N-Quads) and, once written,
   * are reachable only through this whole-dataset export: neither
   * {@link #export(OutputStream, RdfFormat, IRI)} nor {@link GraphStore#snapshot(IRI)} can
   * address a default graph, since both require a named-graph {@link IRI}.</p>
   *
   * <p>This port checks nothing against the RDF 1.1 data model (see {@link io.kogn.rdf.terms})
   * and writes the store's content as it is. The document is RDF 1.1 if that content is.
   * If the store holds an RDF 1.2 triple term or directional language string, which a SPARQL
   * update can store unless the store refuses it (see {@link SparqlUpdate}), the
   * document carries it in RDF 1.2 syntax, which an RDF 1.1-only reader does not understand;
   * unlike {@link GraphStore#snapshot(IRI)}, this port throws no {@link IllegalStateException} for
   * such content. Nor does it for a term {@link GraphStore#add} rejects and an update stored: the
   * document may then be invalid, or hold an IRI with its forbidden characters
   * replaced, which is another IRI.</p>
   *
   * <p>An empty dataset yields a document with no statements; depending on the format
   * that document may still carry a preamble such as namespace declarations.</p>
   *
   * @param out the stream to write to; must not be {@code null}. Written to and flushed,
   *     never closed
   * @param format the serialization format; must not be {@code null} and must be
   *     quad-capable
   * @throws NullPointerException if {@code out} or {@code format} is {@code null}
   * @throws IllegalArgumentException if {@code format} is not
   *     {@linkplain RdfFormat#isQuadCapable() quad-capable}
   * @throws RdfExportException if writing to {@code out} fails, or the open store fails while it
   *     is being read
   * @throws DatasetStorageException if the store cannot be opened — for instance because it is
   *     shut down —, in which case nothing was written to {@code out}, or cannot be closed after
   *     the complete document was written
   */
  void export(OutputStream out, RdfFormat format);

  /**
   * Serializes a single named graph to {@code out}.
   *
   * <p>Any {@link RdfFormat} is valid here, quad-capable or not: with only one graph in
   * play there is no graph name to lose. A quad-capable format still writes the graph name
   * it was given, so a TriG or N-Quads document produced this way round-trips back into the
   * same named graph.</p>
   *
   * <p>Writes a document with no statements if the named graph does not exist or is empty,
   * mirroring {@link GraphStore#snapshot(IRI)}, which returns an empty graph in the same
   * case — a dataset does not distinguish an absent named graph from an empty one.</p>
   *
   * @param out the stream to write to; must not be {@code null}. Written to and flushed,
   *     never closed
   * @param format the serialization format; must not be {@code null}
   * @param namedGraph IRI identifying the named graph to serialize; must not be
   *     {@code null}
   * @throws NullPointerException if {@code out}, {@code format} or {@code namedGraph} is
   *     {@code null}
   * @throws RdfExportException if writing to {@code out} fails, or the open store fails while it
   *     is being read
   * @throws DatasetStorageException if the store cannot be opened — for instance because it is
   *     shut down —, in which case nothing was written to {@code out}, or cannot be closed after
   *     the complete document was written
   */
  void export(OutputStream out, RdfFormat format, IRI namedGraph);
}
