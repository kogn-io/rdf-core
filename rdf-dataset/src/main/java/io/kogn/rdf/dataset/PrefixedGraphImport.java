// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.dataset;

import java.io.InputStream;

import io.kogn.rdf.terms.IRI;

/**
 * Parsing port — reads an RDF document from a byte stream into a graph, and keeps the prefixes the
 * document declares.
 *
 * <p>A graph has no place for prefixes, so {@link GraphImport} drops them. This port is for the
 * caller that needs them as well, for example to show IRIs in the short form the author of the
 * document chose, or to write the graph back with the author's prefixes:</p>
 *
 * <pre>{@code
 * PrefixedGraph document = graphImport.readTurtleWithPrefixes(in, base);
 * export.write(out, document.graph(), "text/turtle", document.prefixes());
 * }</pre>
 *
 * <p>Both are read in one pass, since a stream can be read only once. It is a port beside
 * {@link GraphImport} rather than an operation of it, so an implementation of that port does not
 * have to provide it.</p>
 *
 * <p><strong>The graph</strong> is the one {@link GraphImport} of the same implementation returns
 * for the document, and everything that port states holds here too: the stream is decoded as strict
 * UTF-8 and never closed, blank nodes are scoped to the call, the result is the complete document or
 * nothing, and the same content is rejected for the same reasons.</p>
 *
 * <p><strong>The prefixes</strong> are the declarations of the document, {@code @prefix} and
 * {@code PREFIX} alike, whether used or not:</p>
 *
 * <ul>
 *   <li><strong>Declared twice, the last one counts.</strong> Turtle lets a document declare a
 *       prefix again, with effect from that point on. The result holds one namespace per prefix,
 *       the one in force at the end of the document. The triples are not affected: each name was
 *       expanded with the namespace in force where it stands.</li>
 *   <li><strong>Namespaces are absolute.</strong> A relative one is resolved against the base in
 *       force where it is declared, as every other relative reference.</li>
 *   <li><strong>Only what the document declares.</strong> A prefix the implementation knows on its
 *       own is never reported.</li>
 *   <li><strong>In the order of the document</strong>, a prefix declared again keeping its first
 *       place.</li>
 *   <li><strong>Accepted by {@link GraphExport}</strong> of the same implementation. A declaration
 *       that port would refuse, such as one whose prefix name Turtle does not allow
 *       ({@code @prefix 1a: <…>}), fails the import, even where {@link GraphImport} tolerates
 *       it. Of two prefixes for one namespace the import reports both, while the export may write
 *       only one of them.</li>
 * </ul>
 */
public interface PrefixedGraphImport {

  /**
   * Reads a Turtle document into a new graph, together with its prefixes.
   *
   * @param in the stream to read the document from; must not be {@code null}. Read up to the end
   *     of the document or the failure, never closed
   * @param base the absolute IRI to resolve relative IRI references against, as for
   *     {@link GraphImport#readTurtle(InputStream, IRI)}; must not be {@code null}
   * @return a new, modifiable graph holding the document's triples, owned by the caller, and the
   *     prefixes the document declares
   * @throws NullPointerException if {@code in} or {@code base} is {@code null}
   * @throws IllegalArgumentException if {@code base} is not an absolute IRI
   * @throws RDFImportException if the document declares a prefix {@link GraphExport} would refuse,
   *     or for any reason {@link GraphImport#readTurtle(InputStream, IRI)} names
   */
  PrefixedGraph readTurtleWithPrefixes(InputStream in, IRI base);

  /**
   * Reads a Turtle document that needs no base IRI from outside into a new graph, together with
   * its prefixes.
   *
   * <p>No base is assumed, as for {@link GraphImport#readTurtle(InputStream)}: a relative
   * reference, a namespace included, that no absolute {@code @base} of the document resolves fails
   * the import.</p>
   *
   * @param in the stream to read the document from; must not be {@code null}. Read up to the end
   *     of the document or the failure, never closed
   * @return a new, modifiable graph holding the document's triples, owned by the caller, and the
   *     prefixes the document declares
   * @throws NullPointerException if {@code in} is {@code null}
   * @throws RDFImportException if the document declares a prefix {@link GraphExport} would refuse,
   *     or for any reason {@link GraphImport#readTurtle(InputStream)} names
   */
  PrefixedGraph readTurtleWithPrefixes(InputStream in);
}
