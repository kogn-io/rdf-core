// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.dataset;

import java.io.OutputStream;
import java.util.Map;
import java.util.Set;

import io.kogn.rdf.terms.ReadableGraph;

/**
 * Serialization port — writes an in-memory {@link ReadableGraph} as an RDF document to a byte
 * stream.
 *
 * <p>The way back from {@link GraphImport}: for a graph the caller already holds, such as a
 * {@linkplain GraphStore#snapshot(io.kogn.rdf.terms.IRI) snapshot}, the result of a SPARQL
 * {@code CONSTRUCT} or a slice of one resource. It touches no store; to dump graphs that are in
 * one, use {@link DatasetExport}, which streams them without holding them in memory.</p>
 *
 * <pre>{@code
 * export.write(out, graph, "text/turtle", Map.of("ex", "https://example.org/"));
 * }</pre>
 *
 * <p><strong>The format is a media type.</strong> {@link GraphImport} names its format in the
 * method, because what can be read differs per format in more than the syntax: a Turtle document
 * may need a base IRI from outside, a format with graph names needs a different result. Writing one graph takes the same
 * arguments whatever the format, so here it is a parameter, and a further format needs no new
 * operation. It is not an {@link RdfFormat}: that enum is the closed set of formats
 * {@link DatasetExport} promises, over which callers may switch exhaustively, while the formats
 * of this port may grow and differ between implementations. {@link #mediaTypes()} lists them;
 * every implementation writes {@code text/turtle}.</p>
 *
 * <p><strong>The document states the triples of the graph, unchanged.</strong> A literal keeps its
 * lexical form and datatype: {@code "042"^^xsd:integer} is not written as {@code 42}, and two
 * literals that differ only in their lexical form stay two. Distinct blank nodes stay distinct,
 * whatever their {@linkplain io.kogn.rdf.terms.BlankNode#uniqueReference() identifiers}; the
 * identifiers themselves are not preserved. Reading the document back therefore yields an
 * isomorphic graph. The order of the triples is not specified.</p>
 *
 * <p><strong>As strict as the store.</strong> An IRI or literal is accepted only if
 * {@link GraphStore#add(io.kogn.rdf.terms.IRI, ReadableGraph)} of the same implementation would
 * accept it, so an ill-typed literal such as {@code "abc"^^xsd:integer} is refused. So is
 * an IRI or literal holding an unpaired surrogate, which no encoding of the document can
 * represent. The identifier of a blank node is not checked, as it is not written.</p>
 *
 * <p><strong>Refused before the first byte, or failed on the way.</strong> Every argument,
 * including each term of the graph, is checked before anything is written, so a refused call
 * leaves the stream untouched. A failure while writing may leave a partial document behind: the
 * bytes already written are not taken back.</p>
 *
 * <p><strong>The stream belongs to the caller.</strong> Implementations write to it and flush
 * what they wrote before returning, but never close it, as for {@link DatasetExport}. Text
 * formats are encoded as UTF-8.</p>
 */
public interface GraphExport {

  /**
   * Returns the media types of the formats this implementation writes.
   *
   * @return an unmodifiable set, in lower case and without parameters; always contains
   *     {@code text/turtle}
   */
  Set<String> mediaTypes();

  /**
   * Writes a graph as a document in the given format.
   *
   * <p><strong>Prefixes.</strong> A graph carries no prefixes, so the caller passes the ones the
   * document is to declare, each mapped to its namespace IRI. They only shorten the document and
   * never change its triples. An IRI may be written in full although a prefix matches. If two
   * prefixes name the same namespace, either may be used and the other left out. A format without
   * prefixes checks them all the same, but does not write them.</p>
   *
   * <p>An empty graph yields a document without statements, which may still declare the
   * prefixes.</p>
   *
   * @param out the stream to write to; must not be {@code null}. Written to and flushed, never
   *     closed
   * @param graph the graph to write; must not be {@code null}. Read once, and not modified
   * @param mediaType the format, one of {@link #mediaTypes()}, compared case-insensitively and
   *     without parameters; must not be {@code null}
   * @param prefixes prefix names without the colon, mapped to absolute namespace IRIs; the empty
   *     prefix is allowed. Must not be {@code null} nor hold a {@code null}; an empty map for no
   *     prefixes
   * @throws NullPointerException if an argument, or a key or value of {@code prefixes}, is
   *     {@code null}, or the graph holds a {@code null} in place of a triple or term
   * @throws IllegalArgumentException if {@code mediaType} is not one of {@link #mediaTypes()}, a
   *     prefix name is not valid (production {@code PN_PREFIX} of Turtle), a namespace is not an
   *     absolute IRI, or the graph holds an IRI or literal the store would refuse, a literal with
   *     an unpaired surrogate, or a term the RDF 1.1 data model does not know. Nothing was written
   *     to {@code out} then
   * @throws RdfExportException if writing to {@code out} fails
   */
  void write(OutputStream out, ReadableGraph graph, String mediaType, Map<String, String> prefixes);
}
