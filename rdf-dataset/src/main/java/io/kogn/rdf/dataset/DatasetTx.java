// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.dataset;

import io.kogn.rdf.terms.BlankNodeOrIRI;
import io.kogn.rdf.terms.IRI;
import io.kogn.rdf.terms.RDFTerm;
import io.kogn.rdf.terms.ReadableGraph;

/**
 * Dataset operations available within a {@link DatasetTransactor} transaction.
 *
 * <p>Composes {@link GraphStore}, {@link SparqlQuery} and {@link SparqlUpdate}
 * (ADR-0011): every operation those three ports declare participates in the
 * surrounding atomic unit-of-work when called through a {@code DatasetTx}, instead of
 * each being its own implicit, single-operation transaction the way it is when one of
 * those ports is used directly. Implementations must guarantee that either all
 * operations are committed together or none are (full rollback on any exception that leaves
 * {@link DatasetTransactor#inTransaction}; an exception the caller catches inside the
 * transaction does not roll back what earlier operations wrote). See
 * those interfaces for the documentation of the inherited operations. This interface
 * adds two pattern reads that have no non-transactional equivalent:
 * {@link #contains(IRI, BlankNodeOrIRI, IRI, RDFTerm) contains}, the guard read of
 * ADR-0008, and {@link #match(IRI, BlankNodeOrIRI, IRI, RDFTerm) match}, which returns the
 * matching triples and, unlike {@link #snapshot(IRI) snapshot}, observes only its pattern.</p>
 *
 * <p>Instances are created and managed by {@link DatasetTransactor#inTransaction}
 * and must not be used outside the scope of that call. An instance kept past the end of its
 * transaction — committed or rolled back — is dead: every operation, the SPARQL ones as well as
 * the graph ones, fails with an {@link IllegalStateException}. This is a programming error, not a
 * failure of the store, so it is deliberately neither a {@link SparqlEvaluationException} nor a
 * {@link DatasetStorageException}: a caller that retries on those types must not retry it.</p>
 *
 * <h2>Blank-node labels</h2>
 *
 * <p>This interface does not promise that a blank node read from the store keeps its label. A
 * caller that hands a {@link io.kogn.rdf.terms.BlankNode} obtained from {@link #match} or
 * {@link #snapshot(IRI) snapshot} back to a later pattern read, {@code add} or {@code remove} of the
 * same transaction relies on more than that: that the node still denotes the same node in the
 * store, and that two distinct nodes keep distinct labels. {@code rdf-versioning} does exactly
 * this (it reads a slice's blank nodes as subject and as object and removes them again by the
 * labels it read). The RDF4J implementation keeps that, a backend that renames blank nodes on
 * read does not and cannot host such a caller. Across transactions nothing is assumed: a label
 * read in one transaction means nothing in another.</p>
 */
public interface DatasetTx extends GraphStore, SparqlQuery, SparqlUpdate {

  /**
   * Checks whether the named graph contains a triple matching the given pattern,
   * without going through SPARQL.
   *
   * <p>Use {@code null} as a wildcard for any of subject, predicate and object,
   * following {@link ReadableGraph#stream(BlankNodeOrIRI, IRI, RDFTerm)}. {@code
   * contains(g, s, p, null)} therefore asks "does {@code s} already have any value for
   * {@code p} in {@code g}?".</p>
   *
   * <p><strong>Prefer this over {@link #ask(String)} for optimistic-concurrency
   * guards.</strong> Whether a guard read is protected by the transaction's isolation
   * level depends on how the backend evaluates it, and evaluating a query is the
   * longer path: it may rewrite the pattern's terms before matching them, which is
   * where a backend can lose the connection between the guard and the write it is
   * meant to guard — precisely in the "is this brand-new resource already taken?"
   * case. This method states the pattern directly, so an implementation can answer it
   * from the backend's own pattern lookup. For the RDF4J backend the difference is
   * measured and the cause identified; see the implementation notes on
   * {@link DatasetTransactor} for what its isolation guarantee does and does not
   * cover.</p>
   *
   * <p>Unlike the inherited {@link #snapshot(IRI) snapshot}, {@link #select select} and
   * {@link #construct construct}, which fail on an RDF 1.2 triple term or directional language
   * string (see {@link GraphStore} and {@link SparqlQuery}), this method returns only a boolean
   * and is unaffected by one, as by a stored term the backend rejects. A directional language string is a term of its own: a pattern
   * naming the literal with the same text and language tag does not match it.</p>
   *
   * @param namedGraph IRI identifying the named graph to search; must not be {@code null}
   * @param subject the subject to match, or {@code null} for any subject
   * @param predicate the predicate to match, or {@code null} for any predicate
   * @param object the object to match, or {@code null} for any object
   * @return {@code true} if the named graph contains at least one matching triple
   * @throws NullPointerException if {@code namedGraph} is {@code null}
   * @throws IllegalArgumentException if the backend rejects {@code namedGraph} or a term of
   *     the pattern (see {@link GraphStore})
   * @throws DatasetStorageException if the backend fails while carrying out the lookup
   * @throws IllegalStateException if the transaction has already ended
   */
  boolean contains(IRI namedGraph, BlankNodeOrIRI subject, IRI predicate, RDFTerm object);

  /**
   * Returns the triples of the named graph that match the given pattern, without going
   * through SPARQL.
   *
   * <p>Use {@code null} as a wildcard for any of subject, predicate and object, as in
   * {@link #contains(IRI, BlankNodeOrIRI, IRI, RDFTerm) contains}. {@code match(g, s, null,
   * null)} therefore reads everything {@code g} says about {@code s}; {@code match(g, null,
   * null, null)} reads the whole graph, like {@link #snapshot(IRI) snapshot}.</p>
   *
   * <p><strong>Observes only the pattern.</strong> Where the transaction's isolation
   * level tracks what a transaction read, this read counts as having read the pattern,
   * not the named graph: a concurrent commit of a triple outside the pattern does not make
   * this transaction lose its commit, a concurrent commit of a matching triple does. That
   * is the difference to {@link #snapshot(IRI) snapshot}, which observes the whole named graph
   * however little of it the caller goes on to use. A read that needs only some subjects
   * of a large, concurrently written graph should therefore state them as patterns here
   * rather than take a snapshot of the graph and filter. One exception depends on the backend: a
   * concurrent commit that clears or drops the whole named graph ({@link #clear(IRI) clear},
   * or a SPARQL {@code CLEAR}/{@code DROP} of it) may count as a change to every pattern read
   * in that graph, including one that matched nothing the clear removed. What the isolation
   * level guarantees, and what
   * it does not for a guard against IRIs the store does not hold yet, is the
   * {@link DatasetTransactor}'s; a first-insert guard reads through {@code contains}
   * (ADR-0008).</p>
   *
   * <p>Like {@link #snapshot(IRI) snapshot}, the result is a snapshot taken when the call
   * returns: later writes in this transaction do not change it, and the caller may keep
   * it. A matching triple whose object is an RDF 1.2 triple term or directional language
   * string, which the data model cannot represent but a store can hold, makes the call
   * fail, and so does one holding a term the backend rejects when it is added (see
   * {@link GraphStore}). Triples outside the pattern do not matter.</p>
   *
   * @param namedGraph IRI identifying the named graph to read; must not be {@code null}
   * @param subject the subject to match, or {@code null} for any subject
   * @param predicate the predicate to match, or {@code null} for any predicate
   * @param object the object to match, or {@code null} for any object
   * @return the matching triples, empty if there are none; never {@code null}
   * @throws NullPointerException if {@code namedGraph} is {@code null}
   * @throws IllegalArgumentException if the backend rejects {@code namedGraph} or a term of
   *     the pattern (see {@link GraphStore})
   * @throws DatasetStorageException if the backend fails while carrying out the read
   * @throws IllegalStateException if the transaction has already ended, or a matching
   *     triple holds an RDF 1.2 triple term or directional language string, or a term the
   *     backend rejects
   */
  ReadableGraph match(IRI namedGraph, BlankNodeOrIRI subject, IRI predicate, RDFTerm object);
}
