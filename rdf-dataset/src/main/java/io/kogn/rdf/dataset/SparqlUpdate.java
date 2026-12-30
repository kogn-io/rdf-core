// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.dataset;

import java.util.Map;

import io.kogn.rdf.terms.RDFTerm;

/**
 * SPARQL write port.
 *
 * <p>Covers write operations via the SPARQL 1.1 Update language. This port does
 * not read data; for {@code SELECT}, {@code CONSTRUCT} and {@code ASK} queries
 * see {@link SparqlQuery}, and for writes that participate in an atomic
 * unit-of-work see {@link DatasetTx}.</p>
 *
 * <p>{@link #update(String, Map)} pre-binds variables the way
 * {@link SparqlQuery#select(String, Map) SparqlQuery}'s bindings overloads do — see
 * that class's Javadoc for why binding a value is preferable to concatenating it into
 * the update string.</p>
 *
 * <p>A {@code null} argument — the update string, the bindings map, a name or a value in it — is
 * a {@link NullPointerException}, and an empty or blank update string an
 * {@link IllegalArgumentException}; both are raised before the store is touched and are never
 * reported as {@link MalformedSparqlException} or {@link SparqlEvaluationException}. An empty
 * string is a valid SPARQL 1.1 update that does nothing; this port rejects it all the same, as a
 * call that most likely lost its update on the way.</p>
 *
 * <p>A store that cannot be opened for the call is a {@link DatasetStorageException}, as on every
 * other port of this package. The same type reports that the update succeeded and only closing the
 * connection failed after it; its message says so, and running the update again would apply it
 * twice. A query handed to {@link #update(String)} is no update and a
 * {@link MalformedSparqlException}.</p>
 *
 * <p><strong>Caller must address named graphs explicitly.</strong> The dataset model has
 * no default graph (see the package documentation), but this port does not parse or
 * police the SPARQL text it is given: an {@code INSERT DATA} (or {@code DELETE DATA},
 * {@code INSERT/DELETE WHERE}) without a {@code GRAPH} clause or {@code WITH} still
 * executes, and lands its statements in the underlying store's default graph — a
 * location none of the other dataset ports can read back. Every update must therefore
 * name its target graph explicitly.</p>
 *
 * <p><strong>The delete side is wider than the insert side.</strong> A {@code DELETE DATA},
 * a {@code DELETE WHERE} or a {@code DELETE {...} WHERE {...}} template (also combined with
 * {@code INSERT}) without a {@code GRAPH} clause or {@code WITH} is not confined to the default
 * graph: it removes every matching triple from <em>each</em> named graph that holds it (and
 * from the default graph), following the union-default-graph semantics of the RDF4J
 * backend. A graph-less delete aimed at one named graph therefore silently removes the same
 * triple from all the others.</p>
 *
 * <p><strong>Content outside the RDF 1.1 data model.</strong> Whether an update can store an
 * RDF 1.2 triple term or directional language string (see {@link io.kogn.rdf.terms}) depends on
 * the store. One that this library's hosting adapter builds ({@code rdf-dataset-hosting-rdf4j})
 * refuses it: the update fails with a {@link SparqlEvaluationException}, even where it is marked
 * {@code SILENT}. A store the caller supplies is not checked, and keeping it within the data model
 * is the caller's responsibility. Reading such content back through
 * {@link GraphStore#snapshot(io.kogn.rdf.terms.IRI)}, {@link DatasetTx#match} or
 * {@link SparqlQuery} fails with an {@link IllegalStateException};
 * {@link DatasetExport} writes it out as it is. An update can also remove it again, by naming it
 * ({@code DELETE DATA}) or by a pattern that matches it ({@code DELETE WHERE}).</p>
 *
 * <p><strong>A language tag that ends in a base direction.</strong>
 * {@code STRLANG("x", "en--ltr")} creates a literal without a base direction whose language tag ends
 * in {@code --ltr} (or {@code --rtl}). A hosted store refuses it like a directional language string.
 * In a store the caller supplies, or one that already holds it, what a read returns depends on the
 * store: RDF4J's {@code NativeStore} returns a directional language string, which the reads above
 * reject, its {@code MemoryStore} the invalid language tag, to which the next paragraph applies.
 * {@code DELETE DATA} does not match such a literal and leaves it in place without an error;
 * {@code DELETE WHERE} with a variable for it removes it. If the tag is the ending alone
 * ({@code "--ltr"}), a {@code NativeStore} cannot read the literal at all, and only clearing the
 * graph removes it.</p>
 *
 * <p><strong>Terms the backend rejects on write.</strong> An update is not held to the checks of
 * {@link GraphStore#add}. On the RDF4J backend, in a hosted store too, it stores an ill-typed
 * literal, an invalid language tag (other than the one above) or an IRI with a space.
 * {@link GraphStore#snapshot}, {@link DatasetTx#match} and {@link SparqlQuery#construct} then fail
 * with an {@link IllegalStateException} that names the term, while {@link SparqlQuery#select} returns it.
 * A {@code DELETE WHERE} whose pattern matches the triple removes it; {@code DELETE DATA} cannot
 * name every such term, an IRI with a space for one.</p>
 *
 * <p>An update can also create a named graph whose IRI the backend rejects. Naming that graph in
 * a call of another port is an {@link IllegalArgumentException}; a query or update with a variable
 * for the graph still reaches it.</p>
 */
public interface SparqlUpdate {

  /**
   * Executes a SPARQL 1.1 Update operation against the dataset.
   *
   * <p>Typical operations include {@code INSERT DATA}, {@code DELETE DATA},
   * {@code INSERT/DELETE WHERE}, and {@code CLEAR}. The operation is executed
   * atomically if the underlying store supports it.</p>
   *
   * @param sparql the SPARQL Update string; must not be {@code null}, empty or blank
   * @throws NullPointerException if {@code sparql} is {@code null}
   * @throws IllegalArgumentException if {@code sparql} is empty or blank
   * @throws MalformedSparqlException if the SPARQL string is syntactically invalid
   * @throws SparqlEvaluationException if the SPARQL string is well-formed but the backend fails
   *     while evaluating it
   * @throws DatasetStorageException if the store cannot be opened, in which case nothing was
   *     executed, or cannot be closed after the update succeeded, in which case the update has
   *     been applied
   */
  void update(String sparql);

  /**
   * Executes a SPARQL 1.1 Update operation with pre-bound variables against the
   * dataset.
   *
   * <p>Equivalent to {@link #update(String)}, except that each entry of
   * {@code bindings} substitutes its value for the same-named {@code ?variable} in
   * {@code sparql} before execution.</p>
   *
   * @param sparql the SPARQL Update string; must not be {@code null}, empty or blank
   * @param bindings variable name (without the leading {@code ?}) to value; must not be
   *     {@code null}; no entry's value may be {@code null} either; an empty map behaves like
   *     {@link #update(String)}
   * @throws NullPointerException if {@code sparql} or {@code bindings} is {@code null}, or
   *     {@code bindings} holds a {@code null} name or value
   * @throws IllegalArgumentException if {@code sparql} is empty or blank, or the backend
   *     rejects a term of {@code bindings} (see {@link GraphStore})
   * @throws MalformedSparqlException if the SPARQL string is syntactically invalid
   * @throws SparqlEvaluationException if the SPARQL string is well-formed but the backend fails
   *     while evaluating it
   * @throws DatasetStorageException if the store cannot be opened, in which case nothing was
   *     executed, or cannot be closed after the update succeeded, in which case the update has
   *     been applied
   */
  void update(String sparql, Map<String, RDFTerm> bindings);
}
