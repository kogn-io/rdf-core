// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.versioning;

import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import io.kogn.rdf.cid.ContentAddressedIRIGenerator;
import io.kogn.rdf.cid.sexpr.BaseRebaser;
import io.kogn.rdf.cid.sexpr.ContentAddressedIRIGeneratorSexpr;
import io.kogn.rdf.dataset.DatasetTx;
import io.kogn.rdf.terms.BlankNode;
import io.kogn.rdf.terms.BlankNodeOrIRI;
import io.kogn.rdf.terms.Graph;
import io.kogn.rdf.terms.IRI;
import io.kogn.rdf.terms.Literal;
import io.kogn.rdf.terms.RDFTerm;
import io.kogn.rdf.terms.ReadableGraph;
import io.kogn.rdf.terms.SimpleGraph;
import io.kogn.rdf.terms.SimpleIRI;
import io.kogn.rdf.terms.SimpleRdf;
import io.kogn.rdf.terms.Triple;
import io.kogn.rdf.terms.vocab.VocabDct;
import io.kogn.rdf.terms.vocab.VocabRdf;
import io.kogn.rdf.terms.vocab.VocabXsd;

/**
 * The implementation of {@link ResourceVersioning}: plain logic over a {@link DatasetTx},
 * keeping a versioned dataset in the fixed named graphs of {@link VersioningGraphs}
 * (ADR-0023).
 *
 * <p>Stateless apart from the content graph it is bound to, and safe for concurrent use;
 * concurrency control is the transaction's.</p>
 *
 * <p>Every read goes through {@link DatasetTx#match} or {@link DatasetTx#contains} with a
 * bound subject or object, never through {@link DatasetTx#snapshot}, so an operation observes
 * the patterns of its own proxy IRI (or CID) and the content-graph binding, and nothing
 * else of the graphs it reads. Until the binding is committed, the first operations on a
 * dataset all read it as absent and write it, so they conflict with each other. A
 * slice is read subject by subject: the proxy IRI, each of its fragment IRIs, then the
 * blank-node closure node by node. A fragment IRI cannot be found by a statement pattern,
 * so the library records the fragment subjects of every slice it writes in the history
 * graph: those of the draft and of the published copy beside the revision counter
 * ({@link VocabVersioning#DRAFT_FRAGMENT}, {@link VocabVersioning#PUBLISHED_FRAGMENT}), those
 * of a version on every history entry that names its CID
 * ({@link VocabVersioning#VERSION_FRAGMENT}).</p>
 */
public final class ResourceVersioningNamedGraphs implements ResourceVersioning {

  private static final char FRAGMENT_SEPARATOR = '#';

  private static final String ENTRY_IRI_PREFIX = "urn:uuid:";
  private static final String CID_SCHEME = "ni:";

  private final IRI contentGraph;
  private final ContentAddressedIRIGenerator generator;
  private final Clock clock;
  private final BaseRebaser rebaser = new BaseRebaser(new SimpleRdf());

  /**
   * Creates the versioning of the dataset whose content graph is {@code contentGraph},
   * with the {@code ni-rdf/1} generator and the system clock.
   *
   * <p>Nothing is read or written here; the binding is recorded or checked by the first
   * operation (see {@link #bindContentGraph(DatasetTx)}).</p>
   *
   * @param contentGraph the caller's content graph, the draft view; must not be
   *     {@code null} and its IRI must not start with {@link VersioningGraphs#PREFIX}, the
   *     namespace reserved for the graphs of the library
   * @throws NullPointerException if {@code contentGraph} is {@code null}
   * @throws IllegalArgumentException if the IRI of {@code contentGraph} starts with
   *     {@link VersioningGraphs#PREFIX}
   */
  public ResourceVersioningNamedGraphs(final IRI contentGraph) {
    this(contentGraph, new ContentAddressedIRIGeneratorSexpr(), Clock.systemUTC());
  }

  /**
   * Creates the versioning of the dataset whose content graph is {@code contentGraph},
   * deriving CIDs with {@code generator} and stamping history entries from {@code clock}.
   *
   * <p>Nothing is read or written here. All instances working on one dataset must use the
   * same procedure: the CIDs of its versions are compared with each other.</p>
   *
   * @param contentGraph the caller's content graph, the draft view; must not be
   *     {@code null} and its IRI must not start with {@link VersioningGraphs#PREFIX}, the
   *     namespace reserved for the graphs of the library
   * @param generator derives the CID of a draft; must not be {@code null}
   * @param clock the source of {@code dcterms:created}; must not be {@code null}
   * @throws NullPointerException if an argument is {@code null}
   * @throws IllegalArgumentException if the IRI of {@code contentGraph} starts with
   *     {@link VersioningGraphs#PREFIX}
   */
  public ResourceVersioningNamedGraphs(final IRI contentGraph, final ContentAddressedIRIGenerator generator,
      final Clock clock) {
    Objects.requireNonNull(contentGraph, "contentGraph");
    this.generator = Objects.requireNonNull(generator, "generator");
    this.clock = Objects.requireNonNull(clock, "clock");
    if (contentGraph.getIRIString().startsWith(VersioningGraphs.PREFIX)) {
      throw new IllegalArgumentException("content graph must not be under " + VersioningGraphs.PREFIX
          + ", which is reserved for the graphs of the library: " + contentGraph.ntriplesString());
    }
    this.contentGraph = contentGraph;
  }

  @Override
  public IRI contentGraph() {
    return contentGraph;
  }

  @Override
  public void bindContentGraph(final DatasetTx tx) {
    Objects.requireNonNull(tx, "tx");
    final IRI config = VersioningGraphs.CONFIG;
    // First-insert guard through contains, not ASK (ADR-0008, ADR-0022): with a fixed
    // subject and predicate the backend answers it from its own pattern lookup.
    if (!tx.contains(config, config, VocabVersioning.CONTENT_GRAPH, null)) {
      final Graph binding = new SimpleGraph();
      binding.add(config, VocabVersioning.CONTENT_GRAPH, contentGraph);
      tx.add(config, binding);
      return;
    }
    final List<RDFTerm> recorded = tx.match(config, config, VocabVersioning.CONTENT_GRAPH, null)
        .stream()
        .map(Triple::getObject)
        .toList();
    if (recorded.size() != 1 || !contentGraph.equals(recorded.getFirst())) {
      throw new ContentGraphMismatchException(contentGraph, recorded);
    }
  }

  @Override
  public DraftSlice readDraft(final DatasetTx tx, final IRI proxyIRI) {
    Objects.requireNonNull(tx, "tx");
    requireProxy(proxyIRI);
    bindContentGraph(tx);
    final long revision = revisionOf(tx, proxyIRI).map(ResourceVersioningNamedGraphs::revisionValue).orElse(0L);
    final Graph slice = draftOf(tx, proxyIRI, indexedFragments(tx, proxyIRI, VocabVersioning.DRAFT_FRAGMENT));
    return new DraftSlice(proxyIRI, slice, new RevisionToken(proxyIRI, revision));
  }

  @Override
  public RevisionToken replaceDraft(final DatasetTx tx, final IRI proxyIRI, final ReadableGraph triples,
      final RevisionToken expected) {
    Objects.requireNonNull(tx, "tx");
    Objects.requireNonNull(proxyIRI, "proxyIRI");
    Objects.requireNonNull(triples, "triples");
    Objects.requireNonNull(expected, "expected");
    requireProxy(proxyIRI);
    if (!proxyIRI.equals(expected.proxyIRI())) {
      throw new IllegalArgumentException(
          "token belongs to " + expected.proxyIRI().ntriplesString() + ", not to " + proxyIRI.ntriplesString());
    }
    bindContentGraph(tx);
    final Optional<Triple> counter = revisionOf(tx, proxyIRI);
    final long current = counter.map(ResourceVersioningNamedGraphs::revisionValue).orElse(0L);
    if (current != expected.revision()) {
      throw new RevisionConflictException(proxyIRI);
    }
    final Graph copy = copyOf(triples);
    requireSlice(copy, proxyIRI);

    final Set<IRI> oldFragments = indexedFragments(tx, proxyIRI, VocabVersioning.DRAFT_FRAGMENT);
    final Set<IRI> newFragments = fragmentsOf(copy, proxyIRI);
    // A fragment the new triples name for the first time is replaced as a whole, including
    // triples written on it past the library.
    final Set<IRI> replaced = new LinkedHashSet<>(oldFragments);
    replaced.addAll(newFragments);
    final Graph old = draftOf(tx, proxyIRI, replaced);
    requireNoSharedBlankNode(tx, copy, old, proxyIRI);

    // Add first: the backend may reject a term of the new triples, and it does so before the
    // first change, so a caller that catches the rejection still holds the old draft. Then
    // remove the whole old slice and add again: computing old minus new here would compare by
    // the data model's equality, which can differ from the backend's, and lose a triple the
    // first add skipped as present. The second add cannot fail on a term the first accepted.
    if (!copy.isEmpty()) {
      tx.add(contentGraph, copy);
    }
    if (!old.isEmpty()) {
      tx.remove(contentGraph, old);
      if (!copy.isEmpty()) {
        tx.add(contentGraph, copy);
      }
    }
    reindexFragments(tx, proxyIRI, VocabVersioning.DRAFT_FRAGMENT, oldFragments, newFragments);
    final long next = raiseCounter(tx, proxyIRI, counter, current);
    return new RevisionToken(proxyIRI, next);
  }

  @Override
  public PublishResult publish(final DatasetTx tx, final Collection<RevisionToken> expected,
      final EntryDetails details) {
    Objects.requireNonNull(tx, "tx");
    Objects.requireNonNull(expected, "expected");
    Objects.requireNonNull(details, "details");
    expected.forEach(token -> Objects.requireNonNull(token, "expected must not hold null"));
    bindContentGraph(tx);
    final List<PublishPlan> plans = new ArrayList<>();
    final Set<IRI> proxies = new HashSet<>();
    for (final RevisionToken token : expected) {
      if (!proxies.add(token.proxyIRI())) {
        throw new IllegalArgumentException("two tokens for " + token.proxyIRI().ntriplesString());
      }
      plans.add(planPublish(tx, token));
    }
    // Every read happens while planning; from here on only writes. The only term among them the
    // caller passed in is the creator, and the history entry carrying it is the first write, so a
    // backend that rejects it does so before any change (all or nothing).
    final Map<IRI, EntryResult> results = new LinkedHashMap<>();
    final Set<IRI> storedCIDs = new HashSet<>();
    for (final PublishPlan plan : plans) {
      if (plan.unchanged()) {
        results.put(plan.proxyIRI(), new EntryResult(plan.last().orElseThrow().iri(), plan.token()));
        continue;
      }
      final IRI entry = apply(tx, plan, details, storedCIDs);
      results.put(plan.proxyIRI(), new EntryResult(entry, new RevisionToken(plan.proxyIRI(), plan.current() + 1)));
    }
    return new PublishResult(results);
  }

  @Override
  public ReadableGraph readPublished(final DatasetTx tx, final IRI proxyIRI) {
    Objects.requireNonNull(tx, "tx");
    requireProxy(proxyIRI);
    bindContentGraph(tx);
    return storedSlice(tx, VersioningGraphs.PUBLISHED, proxyIRI,
        indexedFragments(tx, proxyIRI, VocabVersioning.PUBLISHED_FRAGMENT));
  }

  @Override
  public Optional<ReadableGraph> readVersionByCID(final DatasetTx tx, final IRI cid) {
    Objects.requireNonNull(tx, "tx");
    Objects.requireNonNull(cid, "cid");
    if (!cid.getIRIString().startsWith(CID_SCHEME)) {
      throw new IllegalArgumentException("not a CID, an ni: IRI is expected: " + cid.ntriplesString());
    }
    if (cid.getIRIString().indexOf(FRAGMENT_SEPARATOR) >= 0) {
      throw new IllegalArgumentException("CID must not contain a fragment: " + cid.ntriplesString());
    }
    bindContentGraph(tx);
    return versionOf(tx, cid, recordedVersionFragments(tx, cid));
  }

  @Override
  public Optional<ReadableGraph> readVersion(final DatasetTx tx, final IRI proxyIRI, final long sequence) {
    Objects.requireNonNull(tx, "tx");
    requireProxy(proxyIRI);
    if (sequence < 1) {
      throw new IllegalArgumentException("sequence must be at least 1: " + sequence);
    }
    bindContentGraph(tx);
    return entriesOf(tx, proxyIRI).stream()
        .filter(entry -> entry.sequence() == sequence && !entry.tombstone())
        .findFirst()
        .flatMap(entry -> entry.cid().flatMap(cid -> versionOf(tx, cid, recordedVersionFragments(tx, cid))));
  }

  @Override
  public List<HistoryEntry> history(final DatasetTx tx, final IRI proxyIRI) {
    Objects.requireNonNull(tx, "tx");
    requireProxy(proxyIRI);
    bindContentGraph(tx);
    final List<StoredEntry> entries = entriesOf(tx, proxyIRI);
    if (entries.isEmpty()) {
      return List.of();
    }
    return entries.stream().map(ResourceVersioningNamedGraphs::describe).toList();
  }

  @Override
  public PublishState publishState(final DatasetTx tx, final IRI proxyIRI) {
    Objects.requireNonNull(tx, "tx");
    requireProxy(proxyIRI);
    bindContentGraph(tx);
    final Optional<StoredEntry> last = lastEntry(tx, proxyIRI);
    if (last.isEmpty()) {
      return PublishState.NEVER_PUBLISHED;
    }
    if (last.get().tombstone()) {
      return PublishState.DELETED;
    }
    final Graph slice = draftOf(tx, proxyIRI, indexedFragments(tx, proxyIRI, VocabVersioning.DRAFT_FRAGMENT));
    if (slice.isEmpty()) {
      return PublishState.PUBLISHED_WITH_UNPUBLISHED_CHANGES;
    }
    return isUnchanged(last, generator.generateIRI(proxyIRI, slice))
        ? PublishState.PUBLISHED_UNCHANGED
        : PublishState.PUBLISHED_WITH_UNPUBLISHED_CHANGES;
  }

  @Override
  public DeleteResult delete(final DatasetTx tx, final IRI proxyIRI, final RevisionToken expected,
      final EntryDetails details) {
    Objects.requireNonNull(tx, "tx");
    Objects.requireNonNull(proxyIRI, "proxyIRI");
    Objects.requireNonNull(expected, "expected");
    Objects.requireNonNull(details, "details");
    requireProxy(proxyIRI);
    if (!proxyIRI.equals(expected.proxyIRI())) {
      throw new IllegalArgumentException(
          "token belongs to " + expected.proxyIRI().ntriplesString() + ", not to " + proxyIRI.ntriplesString());
    }
    bindContentGraph(tx);
    final Optional<Triple> counter = revisionOf(tx, proxyIRI);
    final long current = counter.map(ResourceVersioningNamedGraphs::revisionValue).orElse(0L);
    if (current != expected.revision()) {
      throw new RevisionConflictException(proxyIRI);
    }
    final Set<IRI> draftFragments = indexedFragments(tx, proxyIRI, VocabVersioning.DRAFT_FRAGMENT);
    final Graph draft = draftOf(tx, proxyIRI, draftFragments);
    requireNoSharedBlankNode(tx, new SimpleGraph(), draft, proxyIRI);
    final List<StoredEntry> entries = entriesOf(tx, proxyIRI);
    final Optional<StoredEntry> last = entries.isEmpty() ? Optional.empty() : Optional.of(entries.getLast());
    if (draft.isEmpty() && last.isPresent() && last.get().tombstone()) {
      return new DeleteResult(last.get().iri(), expected);
    }
    // Every read before the first write, so a failure leaves nothing behind.
    final Set<IRI> publishedFragments = indexedFragments(tx, proxyIRI, VocabVersioning.PUBLISHED_FRAGMENT);
    final Graph published = storedSlice(tx, VersioningGraphs.PUBLISHED, proxyIRI, publishedFragments);
    final Optional<StoredEntry> lastVersion = entries.reversed().stream().filter(e -> e.cid().isPresent()).findFirst();
    // As in publish: the entry with the caller's creator goes first, so a rejection of it by the
    // backend comes before any change.
    final IRI entry = writeEntry(tx, last, proxyIRI, EntryKind.TOMBSTONE, lastVersion.flatMap(StoredEntry::cid),
        lastVersion.flatMap(StoredEntry::procedure), lastVersion.map(StoredEntry::versionFragments).orElse(Set.of()),
        details);
    if (!draft.isEmpty()) {
      tx.remove(contentGraph, draft);
    }
    reindexFragments(tx, proxyIRI, VocabVersioning.DRAFT_FRAGMENT, draftFragments, Set.of());
    if (!published.isEmpty()) {
      tx.remove(VersioningGraphs.PUBLISHED, published);
    }
    reindexFragments(tx, proxyIRI, VocabVersioning.PUBLISHED_FRAGMENT, publishedFragments, Set.of());
    return new DeleteResult(entry, new RevisionToken(proxyIRI, raiseCounter(tx, proxyIRI, counter, current)));
  }

  private static Optional<ReadableGraph> versionOf(final DatasetTx tx, final IRI cid, final Set<IRI> fragments) {
    final Graph version = storedSlice(tx, VersioningGraphs.CONTENT_STORE, cid, fragments);
    return version.isEmpty() ? Optional.empty() : Optional.of(version);
  }

  /**
   * The fragment IRIs of the version {@code cid}: the union of those recorded on every history
   * entry naming it. Each entry the library writes carries all of them; the union keeps the
   * result complete and independent of the order of the entries where one lacks them.
   */
  private static Set<IRI> recordedVersionFragments(final DatasetTx tx, final IRI cid) {
    final Set<IRI> fragments = new LinkedHashSet<>();
    for (final Triple naming : tx.match(VersioningGraphs.HISTORY, null, VocabVersioning.CID, cid).stream().toList()) {
      if (!(naming.getSubject() instanceof IRI entry)) {
        throw new IllegalStateException(
            "history entry naming " + cid.ntriplesString() + " is not an IRI: " + naming.getSubject().ntriplesString());
      }
      fragments.addAll(versionFragments(
          tx.match(VersioningGraphs.HISTORY, entry, VocabVersioning.VERSION_FRAGMENT, null), entry, Optional.of(cid)));
    }
    return fragments;
  }

  /**
   * The {@code versioning:versionFragment} objects of {@code entry} in {@code history}, each
   * checked to be a fragment IRI of the CID the entry names.
   */
  private static Set<IRI> versionFragments(final ReadableGraph history, final IRI entry, final Optional<IRI> cid) {
    final Set<IRI> fragments = new LinkedHashSet<>();
    for (final Triple triple : history.stream(entry, VocabVersioning.VERSION_FRAGMENT, null).toList()) {
      final boolean ofTheCID = cid.isPresent() && triple.getObject() instanceof IRI fragment
          && fragment.getIRIString().startsWith(cid.get().getIRIString() + FRAGMENT_SEPARATOR);
      if (!ofTheCID) {
        throw new IllegalStateException("malformed history entry " + entry.ntriplesString() + ": "
            + VocabVersioning.VERSION_FRAGMENT.ntriplesString() + " " + triple.getObject().ntriplesString());
      }
      fragments.add((IRI) triple.getObject());
    }
    return fragments;
  }

  private static HistoryEntry describe(final StoredEntry stored) {
    final ReadableGraph history = stored.description();
    final RDFTerm created = single(history, stored.iri(), VocabDct.CREATED);
    final Instant instant;
    try {
      if (!(created instanceof Literal literal && VocabXsd.DATETIME.equals(literal.getDatatype()))) {
        throw new IllegalStateException("malformed history entry " + stored.iri().ntriplesString());
      }
      instant = Instant.parse(literal.getLexicalForm());
    } catch (final DateTimeParseException e) {
      throw new IllegalStateException("malformed history entry " + stored.iri().ntriplesString(), e);
    }
    final Optional<IRI> creator = optional(history, stored.iri(), VocabDct.CREATOR)
        .map(term -> asIRI(term, stored.iri()));
    final Optional<String> comment = optional(history, stored.iri(), VocabDct.DESCRIPTION)
        .map(term -> asLexicalForm(term, stored.iri()));
    return new HistoryEntry(stored.iri(), stored.sequence(),
        stored.tombstone() ? EntryKind.TOMBSTONE : EntryKind.PUBLISH, stored.cid(), stored.procedure(), instant,
        creator, comment);
  }

  private static Optional<RDFTerm> optional(final ReadableGraph history, final IRI entry, final IRI predicate) {
    final List<RDFTerm> found = history.stream(entry, predicate, null).map(Triple::getObject).toList();
    if (found.size() > 1) {
      throw new IllegalStateException(
          "history entry " + entry.ntriplesString() + " holds " + found.size() + " " + predicate.ntriplesString());
    }
    return found.stream().findFirst();
  }

  private static IRI asIRI(final RDFTerm term, final IRI entry) {
    if (term instanceof IRI iri) {
      return iri;
    }
    throw new IllegalStateException("malformed history entry " + entry.ntriplesString());
  }

  private static String asLexicalForm(final RDFTerm term, final IRI entry) {
    if (term instanceof Literal literal) {
      return literal.getLexicalForm();
    }
    throw new IllegalStateException("malformed history entry " + entry.ntriplesString());
  }

  /** Everything read and derived for one proxy IRI; nothing is written while planning. */
  private PublishPlan planPublish(final DatasetTx tx, final RevisionToken token) {
    final IRI proxyIRI = token.proxyIRI();
    final Optional<Triple> counter = revisionOf(tx, proxyIRI);
    final long current = counter.map(ResourceVersioningNamedGraphs::revisionValue).orElse(0L);
    if (current != token.revision()) {
      throw new RevisionConflictException(proxyIRI);
    }
    final Graph slice = draftOf(tx, proxyIRI, indexedFragments(tx, proxyIRI, VocabVersioning.DRAFT_FRAGMENT));
    final IRI cid = generator.generateIRI(proxyIRI, slice);
    final Optional<StoredEntry> last = lastEntry(tx, proxyIRI);
    final boolean unchanged = isUnchanged(last, cid);
    if (unchanged) {
      return new PublishPlan(token, current, counter, slice, cid, last, true, new SimpleGraph(), false, Set.of(),
          Set.of(), new SimpleGraph());
    }
    final Graph version = rebaser.rebase(slice, proxyIRI, cid);
    final Set<IRI> oldFragments = indexedFragments(tx, proxyIRI, VocabVersioning.PUBLISHED_FRAGMENT);
    final Set<IRI> newFragments = fragmentsOf(slice, proxyIRI);
    // As in replaceDraft: a fragment the published slice names is replaced as a whole, also
    // where the index does not record it.
    final Set<IRI> replaced = new LinkedHashSet<>(oldFragments);
    replaced.addAll(newFragments);
    final Graph oldPublished = storedSlice(tx, VersioningGraphs.PUBLISHED, proxyIRI, replaced);
    return new PublishPlan(token, current, counter, slice, cid, last, false, version, isStored(tx, version),
        oldFragments, newFragments, oldPublished);
  }

  /**
   * Writes what {@code plan} holds; reads nothing. {@code storedCIDs} collects the CIDs this
   * publish has put into the content store, so a second proxy IRI with the same content does
   * not store its version twice.
   */
  private IRI apply(final DatasetTx tx, final PublishPlan plan, final EntryDetails details, final Set<IRI> storedCIDs) {
    final IRI proxyIRI = plan.proxyIRI();
    final IRI cid = plan.cid();
    // The entry carries the caller's creator, which the backend may reject: written first, the
    // rejection comes before any change.
    final IRI entry = writeEntry(tx, plan.last(), proxyIRI, EntryKind.PUBLISH, Optional.of(cid),
        Optional.of(generator.procedureTag()), fragmentsOf(plan.version(), cid), details);
    if (!plan.stored() && storedCIDs.add(cid)) {
      tx.add(VersioningGraphs.CONTENT_STORE, withFreshBlankNodes(plan.version()));
    }
    if (!plan.oldPublished().isEmpty()) {
      tx.remove(VersioningGraphs.PUBLISHED, plan.oldPublished());
    }
    tx.add(VersioningGraphs.PUBLISHED, withFreshBlankNodes(plan.slice()));
    reindexFragments(tx, proxyIRI, VocabVersioning.PUBLISHED_FRAGMENT, plan.oldPublishedFragments(),
        plan.newPublishedFragments());
    raiseCounter(tx, proxyIRI, plan.counter(), plan.current());
    return entry;
  }

  /**
   * Writes the next history entry of the proxy IRI and returns its IRI; {@code versionFragments}
   * are the fragment IRIs of the version {@code cid} names.
   */
  private IRI writeEntry(final DatasetTx tx, final Optional<StoredEntry> last, final IRI proxyIRI, final EntryKind kind,
      final Optional<IRI> cid, final Optional<String> procedure, final Set<IRI> versionFragments,
      final EntryDetails details) {
    final SimpleRdf rdf = new SimpleRdf();
    final long sequence = last.map(entry -> entry.sequence() + 1).orElse(1L);
    final IRI entry = new SimpleIRI(ENTRY_IRI_PREFIX + UUID.randomUUID());
    final Graph written = new SimpleGraph();
    written.add(proxyIRI, VocabVersioning.ENTRY, entry);
    if (kind == EntryKind.TOMBSTONE) {
      written.add(entry, VocabRdf.TYPE, VocabVersioning.TOMBSTONE);
    }
    written.add(entry, VocabVersioning.SEQUENCE, rdf.createLiteral(Long.toString(sequence), VocabXsd.INTEGER));
    cid.ifPresent(name -> written.add(entry, VocabVersioning.CID, name));
    procedure.ifPresent(tag -> written.add(entry, VocabVersioning.PROCEDURE, rdf.createLiteral(tag)));
    for (final IRI fragment : versionFragments) {
      written.add(entry, VocabVersioning.VERSION_FRAGMENT, fragment);
    }
    written.add(entry, VocabDct.CREATED,
        rdf.createLiteral(clock.instant().truncatedTo(ChronoUnit.MILLIS).toString(), VocabXsd.DATETIME));
    details.creator().ifPresent(creator -> written.add(entry, VocabDct.CREATOR, creator));
    details.comment().ifPresent(comment -> written.add(entry, VocabDct.DESCRIPTION, rdf.createLiteral(comment)));
    tx.add(VersioningGraphs.HISTORY, written);
    return entry;
  }

  /**
   * Whether the version is in the content store already. The same CID always means the same
   * content, so one IRI subject of the version, found with {@code contains} (ADR-0008),
   * proves the copy: the CID itself, or a fragment IRI of it when the draft has no triple
   * on the proxy IRI.
   */
  private static boolean isStored(final DatasetTx tx, final Graph version) {
    final IRI subject = version.stream()
        .map(Triple::getSubject)
        .filter(IRI.class::isInstance)
        .map(IRI.class::cast)
        .findFirst()
        .orElseThrow();
    return tx.contains(VersioningGraphs.CONTENT_STORE, subject, null, null);
  }

  /** Whether the latest entry names this CID, derived by the procedure in use. */
  private boolean isUnchanged(final Optional<StoredEntry> last, final IRI cid) {
    return last.isPresent() && !last.get().tombstone() && last.get().cid().equals(Optional.of(cid))
        && last.get().procedure().equals(Optional.of(generator.procedureTag()));
  }

  /** The entry with the highest sequence number of the proxy IRI, if it has any. */
  private static Optional<StoredEntry> lastEntry(final DatasetTx tx, final IRI proxyIRI) {
    final List<StoredEntry> entries = entriesOf(tx, proxyIRI);
    return entries.isEmpty() ? Optional.empty() : Optional.of(entries.getLast());
  }

  /** All entries of the proxy IRI by ascending sequence number, checked to be gapless from 1. */
  private static List<StoredEntry> entriesOf(final DatasetTx tx, final IRI proxyIRI) {
    if (!tx.contains(VersioningGraphs.HISTORY, proxyIRI, VocabVersioning.ENTRY, null)) {
      return List.of();
    }
    final List<RDFTerm> linked = tx.match(VersioningGraphs.HISTORY, proxyIRI, VocabVersioning.ENTRY, null)
        .stream()
        .map(Triple::getObject)
        .toList();
    final List<StoredEntry> entries = new ArrayList<>();
    for (final RDFTerm term : linked) {
      if (!(term instanceof IRI entry)) {
        throw new IllegalStateException(
            "entry of " + proxyIRI.ntriplesString() + " is not an IRI: " + term.ntriplesString());
      }
      entries.add(readEntry(tx.match(VersioningGraphs.HISTORY, entry, null, null), entry));
    }
    entries.sort(Comparator.comparingLong(StoredEntry::sequence));
    for (int i = 0; i < entries.size(); i++) {
      if (entries.get(i).sequence() != i + 1) {
        throw new IllegalStateException("history of " + proxyIRI.ntriplesString() + " is not gapless: " + linked.size()
            + " entries, sequence numbers " + entries.stream().map(StoredEntry::sequence).toList());
      }
    }
    return entries;
  }

  private static StoredEntry readEntry(final ReadableGraph history, final IRI entry) {
    final RDFTerm sequence = single(history, entry, VocabVersioning.SEQUENCE);
    final boolean tombstone = history.stream(entry, VocabRdf.TYPE, VocabVersioning.TOMBSTONE).findAny().isPresent();
    final Optional<RDFTerm> cidTerm = optional(history, entry, VocabVersioning.CID);
    final Optional<RDFTerm> procedure = optional(history, entry, VocabVersioning.PROCEDURE);
    // A publish names its version and the procedure; a tombstone names both or neither.
    final boolean complete = cidTerm.isPresent() == procedure.isPresent() && (tombstone || cidTerm.isPresent());
    if (complete && sequence instanceof Literal literal && VocabXsd.INTEGER.equals(literal.getDatatype())
        && cidTerm.map(IRI.class::isInstance).orElse(true) && procedure.map(Literal.class::isInstance).orElse(true)) {
      try {
        final long number = Long.parseLong(literal.getLexicalForm());
        if (number >= 1) {
          final Optional<IRI> cid = cidTerm.map(IRI.class::cast);
          return new StoredEntry(entry, number, tombstone, cid,
              procedure.map(term -> ((Literal) term).getLexicalForm()), versionFragments(history, entry, cid), history);
        }
      } catch (final NumberFormatException e) {
        // falls through to the malformed-entry error
      }
    }
    throw new IllegalStateException("malformed history entry " + entry.ntriplesString());
  }

  private static RDFTerm single(final ReadableGraph history, final IRI entry, final IRI predicate) {
    final List<RDFTerm> found = history.stream(entry, predicate, null).map(Triple::getObject).toList();
    if (found.size() != 1) {
      throw new IllegalStateException(
          "history entry " + entry.ntriplesString() + " holds " + found.size() + " " + predicate.ntriplesString());
    }
    return found.getFirst();
  }

  /** Replaces the counter triple, if any, by the next value and returns that value. */
  private static long raiseCounter(final DatasetTx tx, final IRI proxyIRI, final Optional<Triple> counter,
      final long current) {
    final long next = current + 1;
    counter.ifPresent(triple -> {
      final Graph previous = new SimpleGraph();
      previous.add(triple);
      tx.remove(VersioningGraphs.HISTORY, previous);
    });
    final Graph raised = new SimpleGraph();
    final Literal value = new SimpleRdf().createLiteral(Long.toString(next), VocabXsd.INTEGER);
    raised.add(proxyIRI, VocabVersioning.REVISION, value);
    tx.add(VersioningGraphs.HISTORY, raised);
    return next;
  }

  /**
   * Copies {@code graph} with every blank node replaced by a fresh one. Stores share blank
   * node labels across the graphs of a dataset, so a version must not reuse the draft's
   * nodes: two versions of one draft would merge their descriptions of the same node.
   */
  private static Graph withFreshBlankNodes(final ReadableGraph graph) {
    final SimpleRdf rdf = new SimpleRdf();
    final Map<BlankNode, BlankNode> fresh = new HashMap<>();
    final Graph copy = new SimpleGraph();
    for (final Triple triple : graph.stream().toList()) {
      final BlankNodeOrIRI subject = triple.getSubject() instanceof BlankNode node
          ? fresh.computeIfAbsent(node, n -> rdf.createBlankNode())
          : triple.getSubject();
      final RDFTerm object = triple.getObject() instanceof BlankNode node
          ? fresh.computeIfAbsent(node, n -> rdf.createBlankNode())
          : triple.getObject();
      copy.add(subject, triple.getPredicate(), object);
    }
    return copy;
  }

  /**
   * An entry as read from the history graph; {@code description} holds every triple with the
   * entry as subject, kept for {@link #describe(StoredEntry)}.
   */
  private record StoredEntry(IRI iri, long sequence, boolean tombstone, Optional<IRI> cid, Optional<String> procedure,
      Set<IRI> versionFragments, ReadableGraph description) {
  }

  /**
   * What a publish of one proxy IRI reads and derives; {@code version} is the slice rebased onto
   * {@code cid}, {@code stored} whether the content store holds it already, {@code oldPublished}
   * the published slice to replace. The last five are empty or false when {@code unchanged}.
   */
  private record PublishPlan(RevisionToken token, long current, Optional<Triple> counter, Graph slice, IRI cid,
      Optional<StoredEntry> last, boolean unchanged, Graph version, boolean stored, Set<IRI> oldPublishedFragments,
      Set<IRI> newPublishedFragments, Graph oldPublished) {

    IRI proxyIRI() {
      return token.proxyIRI();
    }
  }

  private static void requireProxy(final IRI proxyIRI) {
    Objects.requireNonNull(proxyIRI, "proxyIRI");
    if (proxyIRI.getIRIString().indexOf(FRAGMENT_SEPARATOR) >= 0) {
      throw new IllegalArgumentException("proxy IRI must not contain a fragment: " + proxyIRI.ntriplesString());
    }
  }

  /** The counter triple of the proxy IRI, read through {@code contains} first (ADR-0008). */
  private static Optional<Triple> revisionOf(final DatasetTx tx, final IRI proxyIRI) {
    if (!tx.contains(VersioningGraphs.HISTORY, proxyIRI, VocabVersioning.REVISION, null)) {
      return Optional.empty();
    }
    final List<Triple> found = tx.match(VersioningGraphs.HISTORY, proxyIRI, VocabVersioning.REVISION, null)
        .stream()
        .toList();
    if (found.size() != 1) {
      throw new IllegalStateException(
          "history graph holds " + found.size() + " revision counters for " + proxyIRI.ntriplesString());
    }
    return Optional.of(found.getFirst());
  }

  private static long revisionValue(final Triple counter) {
    if (counter.getObject() instanceof Literal literal && VocabXsd.INTEGER.equals(literal.getDatatype())) {
      try {
        final long value = Long.parseLong(literal.getLexicalForm());
        if (value >= 0) {
          return value;
        }
      } catch (final NumberFormatException e) {
        // falls through to the malformed-counter error
      }
    }
    throw new IllegalStateException("malformed revision counter: " + counter.getObject().ntriplesString());
  }

  private static boolean isMember(final BlankNodeOrIRI subject, final String proxy) {
    if (!(subject instanceof IRI iri)) {
      return false;
    }
    final String text = iri.getIRIString();
    return text.equals(proxy) || text.startsWith(proxy + FRAGMENT_SEPARATOR);
  }

  /**
   * The slice of {@code proxyIRI} in an in-memory {@code graph}: members, plus the blank-node
   * closure. Used on the caller's triples, never on a stored graph (see {@link #storedSlice}).
   */
  private static Graph sliceOf(final ReadableGraph graph, final IRI proxyIRI) {
    final String proxy = proxyIRI.getIRIString();
    final Graph slice = new SimpleGraph();
    final Deque<BlankNode> pending = new ArrayDeque<>();
    final Set<BlankNode> seen = new HashSet<>();
    for (final Triple triple : graph.stream().filter(t -> isMember(t.getSubject(), proxy)).toList()) {
      slice.add(triple);
      enqueue(triple.getObject(), seen, pending);
    }
    while (!pending.isEmpty()) {
      final BlankNode node = pending.poll();
      for (final Triple triple : graph.stream(node, null, null).toList()) {
        slice.add(triple);
        enqueue(triple.getObject(), seen, pending);
      }
    }
    return slice;
  }

  /** The draft slice of {@code proxyIRI}, read from the content graph, see {@link #storedSlice}. */
  private Graph draftOf(final DatasetTx tx, final IRI proxyIRI, final Set<IRI> fragments) {
    return storedSlice(tx, contentGraph, proxyIRI, fragments);
  }

  /**
   * The slice of {@code base} in the stored {@code graph}, read pattern by pattern so that only
   * those patterns are observed: everything about {@code base}, everything about each indexed
   * fragment IRI, then the blank-node closure node by node.
   */
  private static Graph storedSlice(final DatasetTx tx, final IRI graph, final IRI base, final Set<IRI> fragments) {
    final Graph slice = new SimpleGraph();
    final Deque<BlankNode> pending = new ArrayDeque<>();
    final Set<BlankNode> seen = new HashSet<>();
    takeAll(tx.match(graph, base, null, null), slice, seen, pending);
    for (final IRI fragment : fragments) {
      takeAll(tx.match(graph, fragment, null, null), slice, seen, pending);
    }
    while (!pending.isEmpty()) {
      takeAll(tx.match(graph, pending.poll(), null, null), slice, seen, pending);
    }
    return slice;
  }

  private static void takeAll(final ReadableGraph matched, final Graph slice, final Set<BlankNode> seen,
      final Deque<BlankNode> pending) {
    for (final Triple triple : matched.stream().toList()) {
      slice.add(triple);
      enqueue(triple.getObject(), seen, pending);
    }
  }

  /**
   * The fragment IRIs the history graph records for {@code base} under {@code predicate}, one
   * of the fragment indexes of {@link VocabVersioning}.
   */
  private static Set<IRI> indexedFragments(final DatasetTx tx, final IRI base, final IRI predicate) {
    final String prefix = base.getIRIString() + FRAGMENT_SEPARATOR;
    final Set<IRI> fragments = new LinkedHashSet<>();
    for (final Triple triple : tx.match(VersioningGraphs.HISTORY, base, predicate, null).stream().toList()) {
      if (!(triple.getObject() instanceof IRI fragment && fragment.getIRIString().startsWith(prefix))) {
        throw new IllegalStateException("malformed fragment index of " + base.ntriplesString() + ": "
            + predicate.ntriplesString() + " " + triple.getObject().ntriplesString());
      }
      fragments.add(fragment);
    }
    return fragments;
  }

  /** The fragment IRIs of {@code base} that are subjects in {@code slice}. */
  private static Set<IRI> fragmentsOf(final ReadableGraph slice, final IRI base) {
    final String prefix = base.getIRIString() + FRAGMENT_SEPARATOR;
    final Set<IRI> fragments = new LinkedHashSet<>();
    for (final Triple triple : slice.stream().toList()) {
      if (triple.getSubject() instanceof IRI subject && subject.getIRIString().startsWith(prefix)) {
        fragments.add(subject);
      }
    }
    return fragments;
  }

  /**
   * Replaces the fragment index of {@code base} under {@code predicate}, writing only the
   * difference between {@code recorded} and {@code current}.
   */
  private static void reindexFragments(final DatasetTx tx, final IRI base, final IRI predicate, final Set<IRI> recorded,
      final Set<IRI> current) {
    final Graph dropped = new SimpleGraph();
    for (final IRI fragment : recorded) {
      if (!current.contains(fragment)) {
        dropped.add(base, predicate, fragment);
      }
    }
    final Graph added = new SimpleGraph();
    for (final IRI fragment : current) {
      if (!recorded.contains(fragment)) {
        added.add(base, predicate, fragment);
      }
    }
    if (!dropped.isEmpty()) {
      tx.remove(VersioningGraphs.HISTORY, dropped);
    }
    if (!added.isEmpty()) {
      tx.add(VersioningGraphs.HISTORY, added);
    }
  }

  private static void enqueue(final RDFTerm object, final Set<BlankNode> seen, final Deque<BlankNode> pending) {
    if (object instanceof BlankNode node && seen.add(node)) {
      pending.add(node);
    }
  }

  private static Graph copyOf(final ReadableGraph triples) {
    final Graph copy = new SimpleGraph();
    for (final Triple triple : triples.stream().toList()) {
      copy.add(triple);
    }
    return copy;
  }

  private static void requireSlice(final Graph triples, final IRI proxyIRI) {
    final Graph slice = sliceOf(triples, proxyIRI);
    if (slice.size() == triples.size()) {
      return;
    }
    final Triple stray = triples.stream().filter(t -> !slice.contains(t)).findFirst().orElseThrow();
    throw new IllegalArgumentException(
        "triple is not part of the slice of " + proxyIRI.ntriplesString() + ": " + stray.getSubject().ntriplesString()
            + " " + stray.getPredicate().ntriplesString() + " " + stray.getObject().ntriplesString());
  }

  /**
   * Rejects the write if a blank node of {@code triples} or of the {@code old} slice is used by
   * a triple of the content graph outside {@code old}. Reads each node as subject and as object,
   * so only those patterns are observed.
   */
  private void requireNoSharedBlankNode(final DatasetTx tx, final Graph triples, final Graph old, final IRI proxyIRI) {
    final Set<BlankNode> nodes = new HashSet<>();
    collectBlankNodes(triples, nodes);
    collectBlankNodes(old, nodes);
    for (final BlankNode node : nodes) {
      for (final ReadableGraph uses : List.of(tx.match(contentGraph, node, null, null),
          tx.match(contentGraph, null, null, node))) {
        final Optional<Triple> outside = uses.stream().filter(triple -> !old.contains(triple)).findFirst();
        if (outside.isPresent()) {
          final Triple triple = outside.get();
          throw new AmbiguousBlankNodeException("blank node of the slice of " + proxyIRI.ntriplesString()
              + " is also used outside it, in " + triple.getSubject().ntriplesString() + " "
              + triple.getPredicate().ntriplesString() + " " + triple.getObject().ntriplesString());
        }
      }
    }
  }

  private static void collectBlankNodes(final ReadableGraph graph, final Set<BlankNode> nodes) {
    for (final Triple triple : graph.stream().toList()) {
      if (triple.getSubject() instanceof BlankNode node) {
        nodes.add(node);
      }
      if (triple.getObject() instanceof BlankNode node) {
        nodes.add(node);
      }
    }
  }
}
