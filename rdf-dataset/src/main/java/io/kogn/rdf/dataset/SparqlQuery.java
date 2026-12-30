// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.dataset;

import java.util.Map;
import java.util.stream.Stream;

import io.kogn.rdf.terms.RDFTerm;
import io.kogn.rdf.terms.ReadableGraph;

/**
 * SPARQL read port — non-transactional query access to a dataset.
 *
 * <p>Covers three of the four SPARQL 1.1 query forms that read data: {@code SELECT},
 * {@code CONSTRUCT} and {@code ASK} ({@code DESCRIBE} is not supported). Each
 * operation reads a consistent snapshot
 * of the dataset and never mutates it; for write operations see
 * {@link SparqlUpdate}, and for queries that must participate in an atomic
 * unit-of-work alongside writes see {@link DatasetTx}.</p>
 *
 * <p>Operations run outside of any caller-visible transaction: each call is a
 * self-contained read against the current committed state of the store.</p>
 *
 * <p>Every query form has a bindings overload (see {@link #select(String, Map)},
 * {@link #construct(String, Map)}, {@link #ask(String, Map)}): each entry substitutes a
 * pre-bound {@link RDFTerm} value for the matching {@code ?variable} before the query
 * runs, the way {@code PreparedStatement} parameters substitute for {@code ?} in JDBC.
 * A term embedded this way is never parsed as SPARQL syntax, so a caller assembling a
 * query around a value it does not fully control — an IRI or a literal from outside the
 * program — should bind it rather than concatenate it into the query string, which
 * avoids both SPARQL injection and having to hand-escape the term's lexical form. The
 * bindings map itself must not be {@code null}, and none of its values may be
 * {@code null} either — there is no such thing as binding a variable to "no value".</p>
 *
 * <p>A {@code null} argument — the query string, the bindings map, a name or a value in it — is
 * a {@link NullPointerException}, and an empty or blank query string an
 * {@link IllegalArgumentException}; both are raised before the store is touched and are never
 * reported as {@link MalformedSparqlException} or {@link SparqlEvaluationException}, which
 * describe the query and the store, not a defect of the call.</p>
 *
 * <p>A valid query of another form than the operation runs — an {@code ASK} handed to
 * {@link #select}, say — is a defect of the call as well and an {@link IllegalArgumentException},
 * raised before anything is evaluated, provided the backend parses the query on this side. A
 * backend that only passes the string on to a remote endpoint learns of a wrong form, as of a
 * syntax error, from the endpoint's answer, and may report either as a
 * {@link SparqlEvaluationException}; its implementation says so. An update handed to a query
 * operation is no query at all and a {@link MalformedSparqlException}. {@code DESCRIBE} is not
 * supported; {@link #select} and {@link #ask} reject it as another form, while a backend that
 * treats it as a query for a graph may evaluate one handed to {@link #construct}.</p>
 *
 * <p>A store that cannot be opened for the call — shut down, locked, on a broken medium — is a
 * {@link DatasetStorageException}, as on every other port of this package: no query has run. A
 * failure after that, while the query is evaluated or its result read, is a
 * {@link SparqlEvaluationException}, a storage failure included.</p>
 *
 * <p><strong>Content outside the RDF 1.1 data model.</strong> A store can hold an RDF 1.2
 * triple term or directional language string (see {@link io.kogn.rdf.terms}; a SPARQL update
 * can store either unless the store refuses it, see {@link SparqlUpdate}), and a query can
 * compute one. {@link #select} and {@link #construct}
 * fail with an {@link IllegalStateException} if a result holds one, rather than hand out a
 * literal without its direction; {@link #ask} returns only a boolean and is unaffected.</p>
 *
 * <p><strong>Terms the backend rejects on write.</strong> An update can store, and a query can
 * compute, a term {@link GraphStore#add} rejects, such as an ill-typed literal
 * ({@code "abc"^^xsd:integer}) or an IRI with a space. {@link #construct} fails with an
 * {@link IllegalStateException} that names the term if its result holds one. {@link #select}
 * returns the term as it is, since the data model accepts it, which makes it the way to find one;
 * handing it back to the store, in
 * {@code bindings} or in a graph to add, is the {@link IllegalArgumentException} described at
 * {@link GraphStore}.</p>
 */
public interface SparqlQuery {

  /**
   * Executes a SPARQL SELECT query and returns a stream of binding sets.
   *
   * <p>Each element of the stream represents one row of the SELECT result, with
   * variable names mapped to {@link io.kogn.rdf.terms.RDFTerm} values via
   * {@link BindingSet}. The returned stream is fully materialised and may be
   * consumed after this method returns; no store resources are held open.</p>
   *
   * @param sparql the SPARQL SELECT query string; must not be {@code null}, empty or blank
   * @return a stream of binding sets; never {@code null}
   * @throws NullPointerException if {@code sparql} is {@code null}
   * @throws IllegalArgumentException if {@code sparql} is empty or blank, or is a valid query but
   *     not a {@code SELECT}
   * @throws IllegalStateException if a result row binds an RDF 1.2 triple term or directional
   *     language string
   * @throws MalformedSparqlException if the SPARQL string is syntactically invalid
   * @throws SparqlEvaluationException if the SPARQL string is well-formed but the backend fails
   *     while evaluating it
   * @throws DatasetStorageException if the store cannot be opened, or cannot be closed after the
   *     query succeeded
   */
  Stream<BindingSet> select(String sparql);

  /**
   * Executes a SPARQL SELECT query with pre-bound variables and returns a stream of
   * binding sets.
   *
   * <p>Equivalent to {@link #select(String)}, except that each entry of
   * {@code bindings} substitutes its value for the same-named {@code ?variable} in
   * {@code sparql} before evaluation — see the class-level Javadoc for why this is
   * preferable to concatenating the value into the query string.</p>
   *
   * @param sparql the SPARQL SELECT query string; must not be {@code null}, empty or blank
   * @param bindings variable name (without the leading {@code ?}) to value; must not be
   *     {@code null}; no entry's value may be {@code null} either; an empty map behaves like
   *     {@link #select(String)}
   * @return a stream of binding sets; never {@code null}
   * @throws NullPointerException if {@code sparql} or {@code bindings} is {@code null}, or
   *     {@code bindings} holds a {@code null} name or value
   * @throws IllegalArgumentException if {@code sparql} is empty or blank, or is a valid query but
   *     not a {@code SELECT}, or the backend rejects a term of {@code bindings} (see
   *     {@link GraphStore})
   * @throws IllegalStateException if a result row binds an RDF 1.2 triple term or directional
   *     language string
   * @throws MalformedSparqlException if the SPARQL string is syntactically invalid
   * @throws SparqlEvaluationException if the SPARQL string is well-formed but the backend fails
   *     while evaluating it
   * @throws DatasetStorageException if the store cannot be opened, or cannot be closed after the
   *     query succeeded
   */
  Stream<BindingSet> select(String sparql, Map<String, RDFTerm> bindings);

  /**
   * Executes a SPARQL CONSTRUCT query and returns the resulting graph.
   *
   * <p>The graph contains the triples produced by the CONSTRUCT template and
   * pattern matching against the current committed state of the dataset.</p>
   *
   * @param sparql the SPARQL CONSTRUCT query string; must not be {@code null}, empty or blank
   * @return the constructed graph; never {@code null}
   * @throws NullPointerException if {@code sparql} is {@code null}
   * @throws IllegalArgumentException if {@code sparql} is empty or blank, or is a valid query but
   *     not a {@code CONSTRUCT}
   * @throws IllegalStateException if the result holds an RDF 1.2 triple term or directional
   *     language string, or a term the backend rejects
   * @throws MalformedSparqlException if the SPARQL string is syntactically invalid
   * @throws SparqlEvaluationException if the SPARQL string is well-formed but the backend fails
   *     while evaluating it
   * @throws DatasetStorageException if the store cannot be opened, or cannot be closed after the
   *     query succeeded
   */
  ReadableGraph construct(String sparql);

  /**
   * Executes a SPARQL CONSTRUCT query with pre-bound variables and returns the
   * resulting graph.
   *
   * <p>Equivalent to {@link #construct(String)}, except that each entry of
   * {@code bindings} substitutes its value for the same-named {@code ?variable} in
   * {@code sparql} before evaluation — see the class-level Javadoc for why this is
   * preferable to concatenating the value into the query string.</p>
   *
   * @param sparql the SPARQL CONSTRUCT query string; must not be {@code null}, empty or blank
   * @param bindings variable name (without the leading {@code ?}) to value; must not be
   *     {@code null}; no entry's value may be {@code null} either; an empty map behaves like
   *     {@link #construct(String)}
   * @return the constructed graph; never {@code null}
   * @throws NullPointerException if {@code sparql} or {@code bindings} is {@code null}, or
   *     {@code bindings} holds a {@code null} name or value
   * @throws IllegalArgumentException if {@code sparql} is empty or blank, or is a valid query but
   *     not a {@code CONSTRUCT}, or the backend rejects a term of {@code bindings} (see
   *     {@link GraphStore})
   * @throws IllegalStateException if the result holds an RDF 1.2 triple term or directional
   *     language string, or a term the backend rejects
   * @throws MalformedSparqlException if the SPARQL string is syntactically invalid
   * @throws SparqlEvaluationException if the SPARQL string is well-formed but the backend fails
   *     while evaluating it
   * @throws DatasetStorageException if the store cannot be opened, or cannot be closed after the
   *     query succeeded
   */
  ReadableGraph construct(String sparql, Map<String, RDFTerm> bindings);

  /**
   * Executes a SPARQL ASK query and returns its boolean result.
   *
   * <p>Returns {@code true} if the query pattern matches at least one solution in
   * the dataset, {@code false} otherwise.</p>
   *
   * @param sparql the SPARQL ASK query string; must not be {@code null}, empty or blank
   * @return {@code true} if the pattern has at least one match
   * @throws NullPointerException if {@code sparql} is {@code null}
   * @throws IllegalArgumentException if {@code sparql} is empty or blank, or is a valid query but
   *     not an {@code ASK}
   * @throws MalformedSparqlException if the SPARQL string is syntactically invalid
   * @throws SparqlEvaluationException if the SPARQL string is well-formed but the backend fails
   *     while evaluating it
   * @throws DatasetStorageException if the store cannot be opened, or cannot be closed after the
   *     query succeeded
   */
  boolean ask(String sparql);

  /**
   * Executes a SPARQL ASK query with pre-bound variables and returns its boolean
   * result.
   *
   * <p>Equivalent to {@link #ask(String)}, except that each entry of {@code bindings}
   * substitutes its value for the same-named {@code ?variable} in {@code sparql}
   * before evaluation — see the class-level Javadoc for why this is preferable to
   * concatenating the value into the query string.</p>
   *
   * @param sparql the SPARQL ASK query string; must not be {@code null}, empty or blank
   * @param bindings variable name (without the leading {@code ?}) to value; must not be
   *     {@code null}; no entry's value may be {@code null} either; an empty map behaves like
   *     {@link #ask(String)}
   * @return {@code true} if the pattern has at least one match
   * @throws NullPointerException if {@code sparql} or {@code bindings} is {@code null}, or
   *     {@code bindings} holds a {@code null} name or value
   * @throws IllegalArgumentException if {@code sparql} is empty or blank, or is a valid query but
   *     not an {@code ASK}, or the backend rejects a term of {@code bindings} (see
   *     {@link GraphStore})
   * @throws MalformedSparqlException if the SPARQL string is syntactically invalid
   * @throws SparqlEvaluationException if the SPARQL string is well-formed but the backend fails
   *     while evaluating it
   * @throws DatasetStorageException if the store cannot be opened, or cannot be closed after the
   *     query succeeded
   */
  boolean ask(String sparql, Map<String, RDFTerm> bindings);
}
