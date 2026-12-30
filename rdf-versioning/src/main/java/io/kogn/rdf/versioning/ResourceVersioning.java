// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.versioning;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

import io.kogn.rdf.dataset.ConcurrencyConflictException;
import io.kogn.rdf.dataset.DatasetStorageException;
import io.kogn.rdf.dataset.DatasetTransactor;
import io.kogn.rdf.dataset.DatasetTx;
import io.kogn.rdf.terms.IRI;
import io.kogn.rdf.terms.ReadableGraph;

/**
 * Versioning of the RDF resources in one versioned dataset (ADR-0021, ADR-0022).
 *
 * <p>An instance is bound to the caller's <em>content graph</em> — the draft view, the
 * one graph of a versioned dataset the caller names. Every other graph the versioning
 * keeps has a fixed IRI of the library ({@link VersioningGraphs}), its terms are
 * {@link VocabVersioning}. A versioned dataset has exactly one content graph: the first
 * use records it in the {@link VersioningGraphs#CONFIG config graph}, every later use
 * checks it and rejects a different one (ADR-0023). Moving it to another IRI is
 * {@link VersioningMaintenance#moveContentGraph}.</p>
 *
 * <p><strong>Transactions.</strong> Every operation takes the caller's open
 * {@link DatasetTx} and never opens a transaction of its own, so several operations
 * commit together or not at all, and an aborted transaction leaves nothing of them
 * behind. A {@link ConcurrencyConflictException} the store raises on commit is
 * reported to the caller of {@link DatasetTransactor#inTransaction}; a stale
 * {@link RevisionToken} is reported as a {@link RevisionConflictException}, a subtype of
 * it, so one {@code catch} covers both lost races. Retrying is the caller's decision.
 * First-insert guards read with
 * {@link DatasetTx#contains(IRI, io.kogn.rdf.terms.BlankNodeOrIRI, IRI,
 * io.kogn.rdf.terms.RDFTerm) contains}, not {@code ASK} (ADR-0008).</p>
 *
 * <p><strong>Terms the backend rejects.</strong> A backend may refuse a term the data model
 * accepts (see {@link io.kogn.rdf.dataset.GraphStore#add GraphStore#add}): the RDF4J backend
 * rejects an IRI it cannot parse, such as one with a space or a second {@code #}, an ill-typed
 * literal, an invalid language tag and an invalid blank node identifier. For a term of the call,
 * the operations report that as an
 * {@link IllegalArgumentException} and raise it before their first write, so a caller that
 * catches it inside the transaction and commits still finds the dataset as it was (apart from
 * the binding of the content graph on first use): {@link #replaceDraft} hands the new triples
 * to the store before it removes the old draft, {@link #publish} and {@link #delete} write the
 * history entry, which carries the caller's creator, before anything else.</p>
 *
 * <p>A SPARQL update can store such a term past the library. An operation that reads it fails with
 * an {@link IllegalStateException} naming the term, as {@link DatasetTx#match} documents, and
 * one that reads an RDF 1.2 triple term or directional language string with the same type. Both
 * are raised before the first write, apart from the binding on first use.</p>
 *
 * <p><strong>Concurrency and cost.</strong> The sole implementation reads by statement
 * pattern ({@link DatasetTx#match}, {@link DatasetTx#contains}), every pattern bound to the
 * proxy IRI of the operation or to the CID, history entries, fragment IRIs and blank nodes
 * of its slice, plus the binding in the config graph; it never snapshots a whole graph. On a
 * backend that tracks what a transaction read, as the RDF4J backend does under
 * {@code SERIALIZABLE}, an operation conflicts exactly with concurrent changes to the
 * patterns it reads, and with a concurrent clear of a whole graph it reads where the
 * backend counts that as a change to every pattern in it (see {@link DatasetTx#match}): of
 * two transactions, the one committing second fails with
 * {@link ConcurrencyConflictException} if the other changed what it read. What an
 * operation reads:</p>
 * <ul>
 *   <li>every operation reads the binding in the config graph; the first operations on a
 *   dataset not yet bound find it absent and write it (see {@link #bindContentGraph});</li>
 *   <li>{@link #replaceDraft}, {@link #publish} and {@link #delete} read the revision
 *   counter of each proxy IRI they name. {@link #replaceDraft} always raises it;
 *   {@link #publish} and {@link #delete} raise it only where they write a history entry
 *   (see {@link VocabVersioning#REVISION}). An unchanged publish and a delete of a proxy
 *   IRI deleted already write nothing and act as reads: two of them on the same proxy IRI
 *   both commit;</li>
 *   <li>a slice is read in its graph subject by subject: every triple about the proxy IRI
 *   (for a version, the CID), about each of its fragment IRIs and, node by node, about each
 *   blank node it reaches. The fragment IRIs of the draft and of the published slice come
 *   from their fragment indexes in the history graph, the
 *   {@linkplain VocabVersioning#DRAFT_FRAGMENT draft fragment index} and the
 *   {@linkplain VocabVersioning#PUBLISHED_FRAGMENT published fragment index}; those of a
 *   version from the history entries naming its CID. The history entries of a proxy IRI
 *   are read as the triples linking it to its entries and every triple about each
 *   entry;</li>
 *   <li>{@link #readDraft} reads the revision counter, the draft fragment index and the
 *   draft slice;</li>
 *   <li>{@link #replaceDraft} reads the revision counter, the draft fragment index, and the
 *   draft slice over the indexed fragment IRIs and every fragment IRI the new triples
 *   name; then each blank node of the new triples and of that old slice, as subject and as
 *   object, in the content graph (the check for shared blank nodes). It reads no history
 *   entry, nothing of the published view and nothing of the content store;</li>
 *   <li>{@link #publish} reads, for each proxy IRI, the revision counter, the draft
 *   fragment index, the draft slice and the history entries; unless the draft is
 *   unchanged, also the published fragment index, the published slice over the indexed
 *   fragment IRIs and every fragment IRI the draft names, and whether the content store
 *   holds the version, by one pattern on the CID or one of its fragment IRIs
 *   (ADR-0023);</li>
 *   <li>{@link #readPublished} reads the published fragment index and the published
 *   slice;</li>
 *   <li>{@link #history} reads the history entries of the proxy IRI;</li>
 *   <li>{@link #publishState} reads the history entries of the proxy IRI and, unless it is
 *   never published or deleted, the draft fragment index and the draft slice; it does not
 *   read the revision counter;</li>
 *   <li>a read of a version by its CID reads every history entry naming that CID, of any
 *   proxy IRI (the triple naming it and the fragment IRIs the entry records), and the
 *   version in the content store; a read by sequence number first reads the history
 *   entries of the proxy IRI;</li>
 *   <li>{@link #delete} reads the revision counter, the draft fragment index, the draft
 *   slice, each blank node of the draft slice as subject and as object in the content
 *   graph, and the history entries; unless the proxy IRI is deleted already and holds no
 *   draft, also the published fragment index and the published slice.</li>
 * </ul>
 * <p>Which of two transactions fails depends on what each read and on the order of the
 * commits. Where each reads what the other writes, they conflict whichever commits first:
 * two writes of the same proxy IRI (a call that writes nothing, as above, is no write),
 * each reading the revision counter the other raises; two publishes that store the same
 * new version, each reading the content store where the other adds it; two of the first
 * operations on an unbound dataset, each reading the binding the other writes; and two
 * {@link #replaceDraft} calls on disjoint proxy IRIs whose triples carry the same blank
 * node, as a parser labelling each document from {@code _:b0} produces, each reading that
 * blank node in the content graph where the other adds it — one after the other, the
 * second fails with {@link AmbiguousBlankNodeException}, concurrently the second to commit
 * fails with {@link ConcurrencyConflictException}. Where only one of them reads what the
 * other writes, it fails if the other commits before it, and both commit if it commits
 * first: a {@link #readDraft} of a proxy IRI against a write of it; a version read against
 * a write of a history entry naming its CID, for any proxy IRI (a publish of a draft with
 * that CID, also when the version is stored already, or a {@link #delete} whose tombstone
 * names it as the last version), and a read by sequence number also against a publish or
 * {@link #delete} of its proxy IRI that writes an entry. A {@link #replaceDraft} of a
 * proxy IRI fails if a change past the library commits before it that touches a triple in
 * the content graph about that proxy IRI, about a fragment IRI the new triples name or
 * the draft fragment index records, or about a blank node of the new triples or the old
 * slice; committing first, it makes that other transaction fail only if the other read a
 * pattern the {@link #replaceDraft} changed. A {@link #readPublished}, a {@link #history}
 * or a version read of a proxy IRI, on the other hand, does not conflict with a
 * {@link #replaceDraft} of it, which changes none of what they read; operations on
 * disjoint proxy IRIs otherwise commit side by side. A
 * {@linkplain VersioningMaintenance#moveContentGraph move of the content graph} changes the
 * binding every operation reads, so every operation still open when it commits fails.
 * Consumers retry reads as well as writes.</p>
 * <p>The read cost of an
 * operation is O(size of the slice + number of history entries of the proxy IRI),
 * independent of the rest of the dataset, provided the backend has an index for each
 * pattern; a publish or a {@link #publishState} adds the derivation of the CID. A read of
 * a version, by its CID or by sequence number, also reads every history entry naming that
 * CID, of any proxy IRI, so its cost grows with the number of publishes and tombstones
 * that share the content. Most
 * patterns bind the subject. The check for shared blank nodes in {@link #replaceDraft} and
 * {@link #delete} also reads each blank node of the slice as object, with subject and
 * predicate unbound; that needs an index led by the object within the graph. The RDF4J
 * {@code MemoryStore} has one, and so does a {@code NativeStore} the hosting module creates
 * with its default index spec ({@code spoc,posc,cosp}); a {@code NativeStore} with the RDF4J default
 * {@code spoc,posc} has no index led by the object or by the graph, so it scans the
 * whole store for it, every graph of the dataset included (history and content store
 * too), once per blank node of the slice.</p>
 *
 * <p><strong>Union reads.</strong> On a versioned dataset a query without {@code FROM}
 * or {@code GRAPH} runs over the union of all named graphs and sees the library's
 * graphs as well; consumers name the graph they read.</p>
 */
public interface ResourceVersioning {

  /**
   * Returns the content graph this instance is bound to.
   *
   * @return the IRI of the caller's content graph; never {@code null}
   */
  IRI contentGraph();

  /**
   * Binds the dataset of {@code tx} to this instance's {@link #contentGraph() content
   * graph}, or checks an existing binding.
   *
   * <p>If the dataset has no content graph recorded yet, records this one in the
   * {@link VersioningGraphs#CONFIG config graph}, inside {@code tx}. If it has this one
   * recorded, changes nothing. If it has a different one recorded, changes nothing and
   * throws. Every operation of the port does this itself before it touches the
   * dataset; calling it directly switches versioning on for a dataset ahead of the
   * first write.</p>
   *
   * <p>Two transactions that bind the same unbound dataset concurrently are guarded by
   * the isolation promise of {@link DatasetTransactor}: at most one commits, whether they
   * name different content graphs or the same one, since both read the binding as absent
   * and write it. Every operation of the port binds first, so the first operations on a
   * fresh dataset exclude each other even for disjoint proxy IRIs; once the binding is
   * committed, binding only reads it.</p>
   *
   * @param tx the caller's open transaction; must not be {@code null}
   * @throws ContentGraphMismatchException if the dataset is bound to another content
   *     graph
   * @throws DatasetStorageException if the backend fails while reading or writing the
   *     config graph
   * @throws IllegalArgumentException if the backend rejects the content graph IRI; nothing
   *     is written then
   * @throws IllegalStateException if {@code tx} has already ended;
   *     also if it reads a stored term the backend rejects (see the class description)
   * @throws NullPointerException if {@code tx} is {@code null}
   */
  void bindContentGraph(DatasetTx tx);

  /**
   * Reads the draft slice of a proxy IRI together with its revision token.
   *
   * <p>The slice is every triple of the {@link #contentGraph() content graph} whose
   * subject is the proxy IRI or one of its {@code #fragment} IRIs, plus the blank nodes
   * reachable from them. Membership of an IRI subject is decided by comparing strings,
   * without normalization: it belongs if it equals the proxy IRI or starts with the
   * proxy IRI and {@code #}. A fragment subject needs no link from the proxy IRI. Blank
   * nodes are followed from the objects of slice triples, transitively; their labels are
   * the store's and not stable across reads.</p>
   *
   * <p><strong>Which fragment IRIs.</strong> A fragment IRI cannot be found by a statement
   * pattern, so the library records, in the history graph, the fragment subjects of the
   * triples each {@link #replaceDraft} wrote ({@link VocabVersioning#DRAFT_FRAGMENT}), and
   * reads the slice subject by subject. A fragment IRI belongs to the stored slice if the
   * last write through the library had it as a subject. A triple written to the content
   * graph past the library, on a fragment IRI that write did not have, is not part of the
   * slice: it is not read, and only a later write that names that fragment IRI as a subject
   * replaces it (see {@link #replaceDraft}). Triples on the proxy IRI itself,
   * on a recorded fragment IRI and on the blank nodes reachable from them are, whoever
   * wrote them. If such a triple outside the slice shares a blank node with the slice,
   * {@link #replaceDraft} and {@link #delete} reject the write with
   * {@link AmbiguousBlankNodeException}.</p>
   *
   * <p>A proxy IRI without a draft yields an empty slice and a valid token (revision
   * zero), so a first {@link #replaceDraft write} needs no special case. An empty slice
   * is not a deletion.</p>
   *
   * <p><strong>The token</strong> is a revision counter per proxy IRI. It sees writes
   * made through this library only; triples written to the content graph past the slice
   * operations do not change it. Reading the slice may bind the dataset to the content
   * graph, see {@link #bindContentGraph(DatasetTx)}.</p>
   *
   * @param tx the caller's open transaction; must not be {@code null}
   * @param proxyIRI the proxy IRI; must not be {@code null} and must not contain a
   *     {@code #}
   * @return the slice and its token; never {@code null}
   * @throws ContentGraphMismatchException if the dataset is bound to another content
   *     graph
   * @throws IllegalArgumentException if {@code proxyIRI} contains a {@code #} or the
   *     backend rejects it
   * @throws IllegalStateException if {@code tx} has already ended, or the revision
   *     counter or the fragment index in the history graph is malformed;
   *     also if it reads a stored term the backend rejects (see the class description)
   * @throws DatasetStorageException if the backend fails
   * @throws NullPointerException if an argument is {@code null}
   */
  DraftSlice readDraft(DatasetTx tx, IRI proxyIRI);

  /**
   * Replaces the draft slice of a proxy IRI by {@code triples} and raises its revision
   * counter, if {@code expected} is still current.
   *
   * <p>Everything in the slice of the proxy IRI is removed and {@code triples} is
   * written in its place; triples of other proxy IRIs are untouched. A fragment IRI that
   * {@code triples} has as a subject is replaced as a whole, triples written on it past the
   * library included, so the slice read afterwards is exactly {@code triples}. Every triple of
   * {@code triples} must belong to the slice (see {@link #readDraft}): an IRI subject
   * that is neither the proxy IRI nor one of its fragment IRIs, or a blank-node subject
   * not reachable from such a subject, is rejected. The proxy IRI is never inferred from
   * the triples.</p>
   *
   * <p>An empty {@code triples} empties the draft but is not a deletion: the proxy IRI
   * stays known and the counter rises like for any write. {@code expected} is checked
   * first; if it is stale, no triple is changed.</p>
   *
   * <p>Blank-node identity is the label. A parser that numbers its labels per document
   * ({@code _:b0}, {@code _:b1}, ...) reuses them across documents, so slices parsed
   * from separate documents collide in the content graph and the second write is
   * rejected with {@link AmbiguousBlankNodeException}. Use labels that are unique across
   * the content graph, or write back the nodes {@link #readDraft} returned.</p>
   *
   * <p>The write runs in {@code tx}, opens no transaction and, if {@code tx} aborts,
   * leaves neither triples nor a new counter behind. A stale token is reported, never
   * retried. The first counter of a proxy IRI is looked up with {@link DatasetTx#contains} (ADR-0008). The token
   * sees writes made through the library only.</p>
   *
   * @param tx the caller's open transaction; must not be {@code null}
   * @param proxyIRI the proxy IRI; must not be {@code null} and must not contain a
   *     {@code #}
   * @param triples the new slice; must not be {@code null}
   * @param expected the token from the last read or write of this proxy IRI; must not
   *     be {@code null}
   * @return the token for the next write of this proxy IRI
   * @throws RevisionConflictException if {@code expected} is not the current revision
   * @throws AmbiguousBlankNodeException if a blank node of {@code triples} or of the
   *     slice it replaces is also used by a triple of the content graph outside this
   *     slice
   * @throws ContentGraphMismatchException if the dataset is bound to another content
   *     graph
   * @throws IllegalArgumentException if {@code triples} holds a triple outside the slice,
   *     if {@code proxyIRI} contains a {@code #}, if {@code expected} belongs to another
   *     proxy IRI, or if the backend rejects a term of {@code triples} or {@code proxyIRI};
   *     the draft and the counter are then unchanged
   * @throws IllegalStateException if {@code tx} has already ended, or the revision
   *     counter or the fragment index in the history graph is malformed;
   *     also if it reads a stored term the backend rejects (see the class description)
   * @throws DatasetStorageException if the backend fails
   * @throws NullPointerException if an argument is {@code null}
   */
  RevisionToken replaceDraft(DatasetTx tx, IRI proxyIRI, ReadableGraph triples, RevisionToken expected);

  /**
   * Publishes the drafts of one or more proxy IRIs: each becomes an immutable version
   * under its CID, the published view shows it, and the history gets an entry.
   *
   * <p>For each proxy IRI the CID of its {@link #readDraft draft slice} is derived with
   * the {@code rdf-cid} generator, the slice renamed from the proxy IRI to the CID is
   * written to the {@link VersioningGraphs#CONTENT_STORE content store} unless that CID
   * is already there (ADR-0023 looks it up by the CID as subject; the implementation
   * probes the first IRI subject of the renamed version, which may be {@code cid#fragment},
   * equivalent because the same CID means the same fragment set; blank nodes stay blank
   * nodes, with fresh labels), the proxy IRI's
   * slice in the {@link VersioningGraphs#PUBLISHED published view} is replaced by the
   * draft, and a history entry is written (ADR-0022, ADR-0023). The draft stays. The
   * entry has a random {@code urn:uuid:} IRI, the next sequence number of the proxy IRI
   * (from 1, gapless), the CID, the {@code procedureTag()} of the generator, the fragment
   * IRIs of the version ({@link VocabVersioning#VERSION_FRAGMENT}, also when the CID was
   * stored already), and
   * {@code dcterms:created} from the implementation's clock, plus creator and comment
   * from {@code details} if given. The revision counter of the proxy IRI is raised.</p>
   *
   * <p><strong>Unchanged drafts.</strong> A draft whose CID equals the CID of the proxy
   * IRI's latest entry, derived by the same procedure, is not published again: no entry
   * is created, nothing is written and the counter stays; the result names that latest
   * entry and returns the token that was passed in. So a repeated publish is idempotent.
   * A draft that changes and returns (A, B, A) creates three entries; the third names
   * the CID of the first, whose content is stored once. If the latest entry was derived
   * by another procedure than the generator's, for now a differing procedure counts as a
   * change on its own, so the draft is published again; once a second procedure exists, the stored version
   * is derived again under the current procedure and that is compared, and a change of
   * procedure alone creates no version (ADR-0022).</p>
   *
   * <p><strong>All or nothing.</strong> Everything is read before the first triple is
   * written (apart from the binding of the content graph on first use): every token is
   * checked, every CID derived, and the published view, its fragment index and the content
   * store are looked up for every proxy IRI, so a failure for any proxy IRI leaves the
   * transaction as it was. The first write is a history entry, the only write carrying
   * terms of the caller (creator, comment), so a backend rejecting one of them changes
   * nothing either; if {@code tx} aborts, published view, content store, history
   * and counters are unchanged. A stale token is reported, never retried. The first
   * sequence number and the first copy of a CID are looked up with
   * {@link DatasetTx#contains} (ADR-0008). Reading the draft may bind the dataset to the
   * content graph, see {@link #bindContentGraph(DatasetTx)}.</p>
   *
   * @param tx the caller's open transaction; must not be {@code null}
   * @param expected the token of each proxy IRI to publish, from its last read or write;
   *     must not be {@code null}, hold no {@code null}, and at most one token per proxy
   *     IRI; may be empty, which publishes nothing
   * @param details creator and comment for the entries created; must not be {@code null}
   * @return per proxy IRI the entry naming its current version, and its next token; never
   *     {@code null}
   * @throws RevisionConflictException if a token is not the current revision of its proxy
   *     IRI
   * @throws IllegalArgumentException if two tokens belong to the same proxy IRI, or the
   *     CID of a draft cannot be derived because it violates a precondition of
   *     {@code ContentAddressedIRIGenerator#generateIRI}: an empty draft, a reserved
   *     IRI, a term outside RDF 1.1; or the backend rejects the creator of {@code details},
   *     before anything is written
   * @throws io.kogn.rdf.cid.CanonicalizationResourceLimitExceededException if a draft
   *     exceeds the cost limit of ni-rdf/1
   * @throws io.kogn.rdf.cid.ContentAddressingException if the identifier of a draft
   *     cannot be derived for another reason
   * @throws ContentGraphMismatchException if the dataset is bound to another content
   *     graph
   * @throws IllegalStateException if {@code tx} has already ended, or the history graph
   *     is malformed: a revision counter, a latest entry or a fragment index of a proxy
   *     IRI that does not read back;
   *     also if it reads a stored term the backend rejects (see the class description)
   * @throws DatasetStorageException if the backend fails
   * @throws NullPointerException if an argument is {@code null} or {@code expected} holds
   *     {@code null}; checked before the dataset is touched
   */
  PublishResult publish(DatasetTx tx, Collection<RevisionToken> expected, EntryDetails details);

  /**
   * Deletes a proxy IRI: removes its draft slice and its slice in the
   * {@link VersioningGraphs#PUBLISHED published view}, and records a tombstone in the
   * history (ADR-0022).
   *
   * <p>The tombstone is a history entry of its own with an {@code urn:uuid:} IRI, the next
   * sequence number of the proxy IRI (gapless) and {@code dcterms:created}, creator and
   * comment from {@code details} if given, typed {@link EntryKind#TOMBSTONE}. It names the
   * CID, the procedure and the fragment IRIs of the last version of the proxy IRI, or none
   * of them if the proxy IRI was never published. The revision counter is raised.</p>
   *
   * <p><strong>History and versions stay.</strong> Every earlier entry and every version in
   * the {@link VersioningGraphs#CONTENT_STORE content store} remains, so
   * {@link #readVersionByCID(DatasetTx, IRI)} still finds the last version by its CID;
   * {@link #readVersion(DatasetTx, IRI, long)} of the tombstone's own sequence number is
   * empty, as a tombstone is no version. {@link #readPublished} is empty from now on and
   * {@link #publishState} is {@link PublishState#DELETED}. Publishing a draft written
   * later makes a publish entry again, even if its CID equals the deleted version's.
   * Forgetting a version is not offered.</p>
   *
   * <p><strong>Deleting twice.</strong> A proxy IRI whose latest entry is a tombstone and
   * whose draft is empty is deleted already: nothing is written, the counter stays, and
   * the result names that tombstone and returns the token passed in. A proxy IRI that was
   * never known gets a tombstone with neither CID nor procedure.</p>
   *
   * @param tx the caller's open transaction; must not be {@code null}
   * @param proxyIRI the proxy IRI; must not be {@code null} and must not contain a
   *     {@code #}
   * @param expected the token from the last read or write of this proxy IRI; must not
   *     be {@code null}
   * @param details creator and comment for the tombstone; must not be {@code null}
   * @return the tombstone entry and the next token; never {@code null}
   * @throws RevisionConflictException if {@code expected} is not the current revision
   * @throws AmbiguousBlankNodeException if a blank node of the draft slice is also used by
   *     a triple of the content graph outside this slice
   * @throws ContentGraphMismatchException if the dataset is bound to another content
   *     graph
   * @throws IllegalArgumentException if {@code proxyIRI} contains a {@code #},
   *     {@code expected} belongs to another proxy IRI, or the backend rejects
   *     {@code proxyIRI} or the creator of {@code details}, before anything is written
   * @throws IllegalStateException if {@code tx} has already ended, or the history graph
   *     is malformed: a revision counter, an entry or a fragment index of the proxy IRI
   *     that does not read back;
   *     also if it reads a stored term the backend rejects (see the class description)
   * @throws DatasetStorageException if the backend fails
   * @throws NullPointerException if an argument is {@code null}
   */
  DeleteResult delete(DatasetTx tx, IRI proxyIRI, RevisionToken expected, EntryDetails details);

  /**
   * Reads the published state of a proxy IRI: the copy of its current version in the
   * {@link VersioningGraphs#PUBLISHED published view}, under the proxy IRI.
   *
   * <p>The slice is cut like the draft's (see {@link #readDraft}), with the fragment IRIs
   * the publish recorded ({@link VocabVersioning#PUBLISHED_FRAGMENT}). It is empty if the
   * proxy IRI was never published or was deleted since. Blank-node labels are the store's and not stable
   * across reads, nor equal to those of the draft or of the stored version (ADR-0023),
   * so compare by CID, not by triple. A reference to a proxy IRI inside the slice stays
   * a reference to the proxy IRI and meets the target's current state when read later
   * (ADR-0022); that includes a reference of the slice to its own proxy IRI, which stays
   * as it is here, unlike in the stored version (see {@link #readVersionByCID(DatasetTx, IRI)}). Reading may bind the dataset to the content graph, see
   * {@link #bindContentGraph(DatasetTx)}.</p>
   *
   * @param tx the caller's open transaction; must not be {@code null}
   * @param proxyIRI the proxy IRI; must not be {@code null} and must not contain a
   *     {@code #}
   * @return the published slice, a copy the caller may keep; empty after a
   *     {@link #delete delete}; never {@code null}
   * @throws ContentGraphMismatchException if the dataset is bound to another content
   *     graph
   * @throws IllegalArgumentException if {@code proxyIRI} contains a {@code #} or the backend
   *     rejects it
   * @throws IllegalStateException if {@code tx} has already ended, or the fragment index
   *     of the proxy IRI in the history graph is malformed;
   *     also if it reads a stored term the backend rejects (see the class description)
   * @throws DatasetStorageException if the backend fails
   * @throws NullPointerException if an argument is {@code null}
   */
  ReadableGraph readPublished(DatasetTx tx, IRI proxyIRI);

  /**
   * Reads a version by its CID from the local {@link VersioningGraphs#CONTENT_STORE
   * content store}.
   *
   * <p>The version is delivered with the CID as subject, as stored, and never differs
   * between reads except in blank-node labels, which are the store's and not stable
   * (ADR-0023). The CID must be in the canonical form {@code ni:///sha3-256;...}
   * (ADR-0019); another spelling of the same name is not normalized and is not found.
   * Stored references are not translated: a reference to <em>another</em> proxy IRI
   * inside the version keeps naming that proxy IRI and meets the target's current state
   * when read later (ADR-0022). The version's own proxy IRI and its {@code #fragment}
   * IRIs, in any position, are the CID and its fragments in the version, so that the
   * version verifies against its own name: a self-reference is a reference to the CID.
   * The library does not resolve a CID it does not hold, and offers no read from a CID
   * back to a proxy IRI: two proxy IRIs with identical content share one version
   * (ADR-0022). Reading may bind the dataset to the content graph, see
   * {@link #bindContentGraph(DatasetTx)}.</p>
   *
   * @param tx the caller's open transaction; must not be {@code null}
   * @param cid the CID of the version, an {@code ni:} IRI; must not be {@code null} and
   *     must not contain a {@code #}
   * @return the version, a copy the caller may keep, or empty if the content store holds
   *     none under {@code cid}
   * @throws ContentGraphMismatchException if the dataset is bound to another content
   *     graph
   * @throws IllegalArgumentException if {@code cid} is not an {@code ni:} IRI (a proxy
   *     IRI passed by mistake fails here instead of finding nothing), contains a
   *     {@code #}, or the backend rejects it
   * @throws IllegalStateException if {@code tx} has already ended, a subject of a
   *     {@code versioning:cid} triple naming the CID in the history is not an IRI, or
   *     a history entry naming the CID, of any proxy IRI, records malformed fragment IRIs;
   *     also if it reads a stored term the backend rejects (see the class description)
   * @throws DatasetStorageException if the backend fails
   * @throws NullPointerException if an argument is {@code null}
   */
  Optional<ReadableGraph> readVersionByCID(DatasetTx tx, IRI cid);

  /**
   * Reads version <em>n</em> of a proxy IRI: the content its history entry with sequence
   * number {@code sequence} names.
   *
   * <p>A join of the history and the content store, so that no consumer writes it. The
   * result is what {@link #readVersionByCID(DatasetTx, IRI)} returns for the CID the entry
   * names, with the CID as subject. A tombstone is no version: the result is empty for its
   * sequence number. A version
   * whose content was removed from the store has an entry but no content: the result is
   * empty then, as for an {@code sequence} the proxy IRI never reached. Reading may bind
   * the dataset to the content graph, see {@link #bindContentGraph(DatasetTx)}.</p>
   *
   * <p>Stored references are not translated: a reference to <em>another</em> proxy IRI
   * inside the version keeps naming that proxy IRI and meets the target's current state
   * when read later (ADR-0022). The version's own proxy IRI and its {@code #fragment}
   * IRIs, in any position, are the CID and its fragments in the version, so that the
   * version verifies against its own name: a self-reference is a reference to the CID.</p>
   *
   * @param tx the caller's open transaction; must not be {@code null}
   * @param proxyIRI the proxy IRI; must not be {@code null} and must not contain a
   *     {@code #}
   * @param sequence the sequence number of the entry, counted from 1; must be at least 1
   * @return the version, a copy the caller may keep, or empty if there is no such entry,
   *     it is a tombstone, or the store holds no content for it
   * @throws ContentGraphMismatchException if the dataset is bound to another content
   *     graph
   * @throws IllegalArgumentException if {@code proxyIRI} contains a {@code #} or the backend
   *     rejects it, or {@code sequence} is less than 1
   * @throws IllegalStateException if {@code tx} has already ended, the history of the
   *     proxy IRI is malformed or not gapless, a subject of a {@code versioning:cid}
   *     triple naming the CID of the entry is not an IRI, or a history entry naming that
   *     CID, of any proxy IRI, records malformed fragment IRIs;
   *     also if it reads a stored term the backend rejects (see the class description)
   * @throws DatasetStorageException if the backend fails
   * @throws NullPointerException if an argument is {@code null}
   */
  Optional<ReadableGraph> readVersion(DatasetTx tx, IRI proxyIRI, long sequence);

  /**
   * Reads the history of one proxy IRI: its publishes and tombstones, oldest first.
   *
   * <p>The list is empty for a proxy IRI that was neither published nor deleted. The
   * sequence numbers run from 1 without gaps; tombstones of {@link #delete} are entries
   * of {@link EntryKind#TOMBSTONE}. The last entry names the current version if it is a
   * publish; if it is a tombstone, the proxy IRI is deleted and the entry names the version
   * that was current before. The history of
   * several proxy IRIs in one call is not offered. Reading may bind the dataset to the
   * content graph, see {@link #bindContentGraph(DatasetTx)}.</p>
   *
   * @param tx the caller's open transaction; must not be {@code null}
   * @param proxyIRI the proxy IRI; must not be {@code null} and must not contain a
   *     {@code #}
   * @return the entries by ascending sequence number; never {@code null}
   * @throws ContentGraphMismatchException if the dataset is bound to another content
   *     graph
   * @throws IllegalArgumentException if {@code proxyIRI} contains a {@code #} or the backend
   *     rejects it
   * @throws IllegalStateException if {@code tx} has already ended, or the history of the
   *     proxy IRI is malformed or not gapless;
   *     also if it reads a stored term the backend rejects (see the class description)
   * @throws DatasetStorageException if the backend fails
   * @throws NullPointerException if an argument is {@code null}
   */
  List<HistoryEntry> history(DatasetTx tx, IRI proxyIRI);

  /**
   * Tells whether the draft of a proxy IRI was published and whether it differs from the
   * latest version.
   *
   * <p>Decided by comparing the CID of the draft slice with the CID of the latest history
   * entry, never triple by triple: blank-node labels may differ for equal content
   * (ADR-0022). A proxy IRI without history is {@link PublishState#NEVER_PUBLISHED},
   * whatever its draft holds, and no CID is derived. A proxy IRI whose latest entry is a
   * tombstone is {@link PublishState#DELETED}, also without a derivation. An <em>empty</em> draft of a
   * published proxy IRI cannot equal a version (an empty draft is not publishable) and
   * is {@link PublishState#PUBLISHED_WITH_UNPUBLISHED_CHANGES} without a derivation. If
   * the latest entry was derived by another procedure than the one in use, for now a differing
   * procedure counts as a change on its own and the answer is {@code PUBLISHED_WITH_UNPUBLISHED_CHANGES},
   * as a publish would publish again; once a second procedure exists, the stored version
   * is derived again under the current procedure and compared (ADR-0022). Writes past this library are seen here, by content,
   * though the revision token does not see them, as far as they fall into the slice: on
   * the proxy IRI itself, on a fragment IRI the last draft write through the library had
   * as a subject, and on the blank nodes reachable from them (see {@link #readDraft}).
   * A triple on any other fragment IRI is not seen, including one written past the library
   * on a fragment IRI the last draft write left out. Reading may bind the dataset to the
   * content graph, see {@link #bindContentGraph(DatasetTx)}.</p>
   *
   * @param tx the caller's open transaction; must not be {@code null}
   * @param proxyIRI the proxy IRI; must not be {@code null} and must not contain a
   *     {@code #}
   * @return the state; never {@code null}
   * @throws IllegalArgumentException if {@code proxyIRI} contains a {@code #} or the
   *     backend rejects it, or the CID of the draft cannot be derived because it
   *     violates a precondition of {@code ContentAddressedIRIGenerator#generateIRI}: a
   *     reserved IRI, a term outside RDF 1.1
   * @throws io.kogn.rdf.cid.CanonicalizationResourceLimitExceededException if the draft
   *     exceeds the cost limit of ni-rdf/1
   * @throws io.kogn.rdf.cid.ContentAddressingException if the identifier of the draft
   *     cannot be derived for another reason
   * @throws ContentGraphMismatchException if the dataset is bound to another content
   *     graph
   * @throws IllegalStateException if {@code tx} has already ended, the history of the
   *     proxy IRI is malformed or not gapless, or its fragment index is malformed;
   *     also if it reads a stored term the backend rejects (see the class description)
   * @throws DatasetStorageException if the backend fails
   * @throws NullPointerException if an argument is {@code null}
   */
  PublishState publishState(DatasetTx tx, IRI proxyIRI);
}
