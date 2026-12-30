// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.versioning;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import org.eclipse.rdf4j.repository.Repository;
import org.eclipse.rdf4j.repository.sail.SailRepository;
import org.eclipse.rdf4j.sail.memory.MemoryStore;
import org.eclipse.rdf4j.sail.nativerdf.NativeStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import io.kogn.rdf.dataset.ConcurrencyConflictException;
import io.kogn.rdf.dataset.DatasetTransactor;
import io.kogn.rdf.dataset.DatasetTx;
import io.kogn.rdf.rdf4j.dataset.DatasetTransactorRdf4j;
import io.kogn.rdf.terms.BlankNode;
import io.kogn.rdf.terms.Graph;
import io.kogn.rdf.terms.IRI;
import io.kogn.rdf.terms.ReadableGraph;
import io.kogn.rdf.terms.SimpleGraph;
import io.kogn.rdf.terms.SimpleIRI;
import io.kogn.rdf.terms.SimpleRdf;

/**
 * Moving the content graph of a versioned dataset (ADR-0032), run against both RDF4J stores: they
 * track a cleared graph differently.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class VersioningMaintenanceTest {

  private static final int RUNS = 20;

  private static final IRI OLD = new SimpleIRI("https://example.org/graph/old");
  private static final IRI NEW = new SimpleIRI("https://example.org/graph/new");
  private static final IRI OTHER = new SimpleIRI("https://example.org/graph/other");
  private static final IRI A = new SimpleIRI("https://example.org/res/A");
  private static final IRI B = new SimpleIRI("https://example.org/res/B");
  private static final IRI P = new SimpleIRI("https://example.org/vocab/p");
  private static final IRI Q = new SimpleIRI("https://example.org/vocab/q");

  @Nested
  class OnAMemoryStore extends Cases {
    @Override
    Repository createRepository() {
      return new SailRepository(new MemoryStore());
    }
  }

  @Nested
  class OnANativeStore extends Cases {
    @TempDir
    private Path storeDir;

    @Override
    Repository createRepository() {
      return new SailRepository(new NativeStore(storeDir.toFile()));
    }
  }

  abstract static class Cases {

    private final SimpleRdf rdf = new SimpleRdf();
    private final VersioningMaintenance maintenance = new VersioningMaintenanceNamedGraphs();
    private final ResourceVersioning onOld = new ResourceVersioningNamedGraphs(OLD);
    private final ResourceVersioning onNew = new ResourceVersioningNamedGraphs(NEW);
    private Repository repository;
    private DatasetTransactor transactor;

    abstract Repository createRepository();

    @BeforeEach
    void setUp() {
      repository = createRepository();
      repository.init();
      transactor = new DatasetTransactorRdf4j(repository);
    }

    @AfterEach
    void tearDown() {
      repository.shutDown();
    }

    @Test
    void theWholeContentGraphAndTheBindingFollowTheMove() {
      write(onOld, A, resource(A, "a"));
      final Graph pastTheLibrary = new SimpleGraph();
      pastTheLibrary.add(B, P, rdf.createLiteral("foreign"));
      run(tx -> tx.add(OLD, pastTheLibrary));

      run(tx -> maintenance.moveContentGraph(tx, OLD, NEW));

      assertThat(count(OLD)).isZero();
      assertThat(count(NEW)).isEqualTo(5);
      final Graph binding = new SimpleGraph();
      binding.add(VersioningGraphs.CONFIG, VocabVersioning.CONTENT_GRAPH, NEW);
      final ReadableGraph config = transactor.inTransaction(tx -> tx.snapshot(VersioningGraphs.CONFIG));
      assertThat(config.stream().toList()).containsExactlyElementsOf(binding.stream().toList());
    }

    @Test
    void draftsVersionsHistoryAndTokensStayUsableUnderTheNewIRI() {
      write(onOld, A, resource(A, "a"));
      publish(onOld, A);
      final RevisionToken before = token(onOld, A);
      final List<HistoryEntry> historyBefore = transactor.inTransaction(tx -> onOld.history(tx, A));

      run(tx -> maintenance.moveContentGraph(tx, OLD, NEW));

      final DraftSlice moved = transactor.inTransaction(tx -> onNew.readDraft(tx, A));
      assertThat(moved.token()).isEqualTo(before);
      assertThat(moved.triples().size()).isEqualTo(4);
      // Derives the CID anew from the moved draft, so blank nodes and fragments are compared too.
      final PublishState state = transactor.inTransaction(tx -> onNew.publishState(tx, A));
      assertThat(state).isEqualTo(PublishState.PUBLISHED_UNCHANGED);
      final List<HistoryEntry> historyAfter = transactor.inTransaction(tx -> onNew.history(tx, A));
      assertThat(historyAfter).isEqualTo(historyBefore);
      run(tx -> onNew.replaceDraft(tx, A, resource(A, "a2"), before));
      assertThat(count(NEW)).isEqualTo(4);
      assertThat(count(OLD)).isZero();
    }

    @Test
    void anInstanceBoundToTheOldIRIIsRejectedAfterwards() {
      write(onOld, A, resource(A, "a"));
      run(tx -> maintenance.moveContentGraph(tx, OLD, NEW));

      assertThatThrownBy(() -> run(tx -> onOld.readDraft(tx, A))).isInstanceOfSatisfying(
          ContentGraphMismatchException.class, e -> assertThat(e.recorded()).containsExactly(NEW));
    }

    @Test
    void aBoundDatasetWithoutContentMovesItsBinding() {
      run(onOld::bindContentGraph);

      run(tx -> maintenance.moveContentGraph(tx, OLD, NEW));

      run(onNew::bindContentGraph);
      assertThat(count(VersioningGraphs.CONFIG)).isEqualTo(1);
    }

    @Test
    void movingThereAndBackInOneTransactionRestoresTheContent() {
      write(onOld, A, resource(A, "a"));

      run(tx -> {
        maintenance.moveContentGraph(tx, OLD, NEW);
        maintenance.moveContentGraph(tx, NEW, OLD);
      });

      assertThat(count(NEW)).isZero();
      assertThat(count(OLD)).isEqualTo(4);
      run(onOld::bindContentGraph);
    }

    @Test
    void aDraftWrittenInTheSameTransactionMovesAlong() {
      run(tx -> {
        onOld.replaceDraft(tx, A, resource(A, "a"), onOld.readDraft(tx, A).token());
        maintenance.moveContentGraph(tx, OLD, NEW);
      });

      assertThat(count(OLD)).isZero();
      assertThat(count(NEW)).isEqualTo(4);
    }

    @Test
    void aBlankNodeSharedWithAnotherGraphOfTheApplicationStaysTheSameNode() {
      final BlankNode shared = rdf.createBlankNode();
      final Graph draft = new SimpleGraph();
      draft.add(A, Q, shared);
      write(onOld, A, draft);
      final Graph beside = new SimpleGraph();
      beside.add(shared, P, rdf.createLiteral("beside"));
      run(tx -> tx.add(OTHER, beside));

      run(tx -> maintenance.moveContentGraph(tx, OLD, NEW));

      final boolean joined = transactor.inTransaction(tx -> tx.ask("ASK { GRAPH <" + NEW.getIRIString()
          + "> { ?s ?q ?n }" + " GRAPH <" + OTHER.getIRIString() + "> { ?n ?p ?o } }"));
      assertThat(joined).isTrue();
    }

    @Test
    void aWrongAssumptionAboutTheCurrentBindingIsRejected() {
      write(onOld, A, resource(A, "a"));

      assertRefusedWithoutChange(OTHER, NEW,
          e -> assertThat(e).isInstanceOfSatisfying(ContentGraphMismatchException.class, mismatch -> {
            assertThat(mismatch.requested()).isEqualTo(OTHER);
            assertThat(mismatch.recorded()).containsExactly(OLD);
          }));
    }

    @Test
    void aConfigGraphRecordingTwoContentGraphsIsRejected() {
      write(onOld, A, resource(A, "a"));
      final Graph second = new SimpleGraph();
      second.add(VersioningGraphs.CONFIG, VocabVersioning.CONTENT_GRAPH, OTHER);
      run(tx -> tx.add(VersioningGraphs.CONFIG, second));

      assertRefusedWithoutChange(OLD, NEW, e -> assertThat(e).isInstanceOf(ContentGraphMismatchException.class));
    }

    @Test
    void anUnboundDatasetIsRejectedAndStaysUnbound() {
      final Graph content = new SimpleGraph();
      content.add(A, P, rdf.createLiteral("a"));
      run(tx -> tx.add(OLD, content));

      assertRefusedWithoutChange(OLD, NEW, e -> assertThat(e).isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("records no content graph"));
    }

    @Test
    void aTargetHoldingATripleIsRejected() {
      write(onOld, A, resource(A, "a"));
      final Graph foreign = new SimpleGraph();
      foreign.add(B, P, rdf.createLiteral("b"));
      run(tx -> tx.add(NEW, foreign));

      assertRefusedWithoutChange(OLD, NEW,
          e -> assertThat(e).isInstanceOf(IllegalStateException.class).hasMessageContaining(NEW.getIRIString()));
    }

    @Test
    void anIRITheBackendRejectsIsRejectedBeforeAnyChange() {
      write(onOld, A, resource(A, "a"));

      assertRefusedWithoutChange(OLD, new SimpleIRI("https://example.org/graph/with space"),
          e -> assertThat(e).isInstanceOf(IllegalArgumentException.class));
    }

    @Test
    void aTripleTermInTheContentGraphIsRejectedBeforeAnyChange() {
      write(onOld, A, resource(A, "a"));
      run(tx -> tx.update("INSERT DATA { GRAPH <" + OLD.getIRIString() + "> { <" + B.getIRIString() + "> <"
          + P.getIRIString() + "> <<( <urn:a> <urn:b> <urn:c> )>> } }"));

      assertRefusedWithoutChange(OLD, NEW, e -> assertThat(e).isInstanceOf(IllegalStateException.class));
    }

    @Test
    void anIllTypedLiteralInTheContentGraphIsRejectedBeforeAnyChange() {
      write(onOld, A, resource(A, "a"));
      run(tx -> tx.update("INSERT DATA { GRAPH <" + OLD.getIRIString() + "> { <" + B.getIRIString() + "> <"
          + P.getIRIString() + "> \"abc\"^^<http://www.w3.org/2001/XMLSchema#integer> } }"));

      assertRefusedWithoutChange(OLD, NEW,
          e -> assertThat(e).isExactlyInstanceOf(IllegalStateException.class).hasMessageContaining("\"abc\"^^"));
    }

    @Test
    void argumentsNamingNoMoveAreRejected() {
      final IRI reserved = new SimpleIRI(VersioningGraphs.PREFIX + "mine");
      run(tx -> {
        assertThatThrownBy(() -> maintenance.moveContentGraph(tx, OLD, new SimpleIRI(OLD.getIRIString())))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> maintenance.moveContentGraph(tx, OLD, reserved))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> maintenance.moveContentGraph(tx, VersioningGraphs.PUBLISHED, NEW))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> maintenance.moveContentGraph(null, OLD, NEW)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> maintenance.moveContentGraph(tx, null, NEW)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> maintenance.moveContentGraph(tx, OLD, null)).isInstanceOf(NullPointerException.class);
      });
    }

    @Test
    void anAbortedTransactionLeavesTheContentGraphWhereItWas() {
      write(onOld, A, resource(A, "a"));

      assertThatThrownBy(() -> run(tx -> {
        maintenance.moveContentGraph(tx, OLD, NEW);
        throw new UnsupportedOperationException("abort");
      })).isInstanceOf(UnsupportedOperationException.class);

      assertThat(count(OLD)).isEqualTo(4);
      assertThat(count(NEW)).isZero();
      run(onOld::bindContentGraph);
    }

    @RepeatedTest(RUNS)
    void aMoveFailsIfADraftIsWrittenBeforeItCommits() throws InterruptedException {
      write(onOld, A, resource(A, "a"));

      final Throwable outcome = outcomeAgainst(tx -> maintenance.moveContentGraph(tx, OLD, NEW),
          () -> write(onOld, B, resource(B, "b")));

      assertThat(outcome).isInstanceOf(ConcurrencyConflictException.class);
      assertThat(count(OLD)).isEqualTo(8);
      assertThat(count(NEW)).isZero();
    }

    @RepeatedTest(RUNS)
    void aMoveOfAnEmptyContentGraphFailsIfAWritePastTheLibraryCommitsBeforeIt() throws InterruptedException {
      run(onOld::bindContentGraph);

      final Throwable outcome = outcomeAgainst(tx -> maintenance.moveContentGraph(tx, OLD, NEW),
          () -> run(tx -> tx.add(OLD, resource(B, "b"))));

      assertThat(outcome).isInstanceOf(ConcurrencyConflictException.class);
    }

    @RepeatedTest(RUNS)
    void aMoveFailsIfTheTargetIsFilledBeforeItCommits() throws InterruptedException {
      write(onOld, A, resource(A, "a"));

      final Throwable outcome = outcomeAgainst(tx -> maintenance.moveContentGraph(tx, OLD, NEW),
          () -> run(tx -> tx.add(NEW, resource(B, "b"))));

      assertThat(outcome).isInstanceOf(ConcurrencyConflictException.class);
      assertThat(count(OLD)).isEqualTo(4);
    }

    @RepeatedTest(RUNS)
    void aFirstDraftFailsIfAMoveCommitsBeforeIt() throws InterruptedException {
      write(onOld, A, resource(A, "a"));

      final Throwable outcome = outcomeAgainst(
          tx -> onOld.replaceDraft(tx, B, resource(B, "b"), onOld.readDraft(tx, B).token()),
          () -> run(tx -> maintenance.moveContentGraph(tx, OLD, NEW)));

      assertThat(outcome).isInstanceOf(ConcurrencyConflictException.class);
      assertThat(count(OLD)).isZero();
      assertThat(count(NEW)).isEqualTo(4);
    }

    @RepeatedTest(RUNS)
    void aReadThatNeverTouchesTheContentGraphFailsIfAMoveCommitsBeforeIt() throws InterruptedException {
      write(onOld, A, resource(A, "a"));

      final Throwable outcome = outcomeAgainst(tx -> onOld.history(tx, A),
          () -> run(tx -> maintenance.moveContentGraph(tx, OLD, NEW)));

      assertThat(outcome).isInstanceOf(ConcurrencyConflictException.class);
    }

    @RepeatedTest(RUNS)
    void ofTwoMovesToDifferentTargetsOnlyOneCommits() throws InterruptedException {
      write(onOld, A, resource(A, "a"));

      final Throwable outcome = outcomeAgainst(tx -> maintenance.moveContentGraph(tx, OLD, OTHER),
          () -> run(tx -> maintenance.moveContentGraph(tx, OLD, NEW)));

      assertThat(outcome).isInstanceOf(ConcurrencyConflictException.class);
      assertThat(count(OTHER)).isZero();
      assertThat(count(NEW)).isEqualTo(4);
      assertThat(count(VersioningGraphs.CONFIG)).isEqualTo(1);
    }

    /** Catches the failure inside the transaction and commits: nothing may have been written. */
    private void assertRefusedWithoutChange(final IRI from, final IRI to, final Consumer<Throwable> expectation) {
      final List<Long> before = counts();
      final AtomicReference<Throwable> failure = new AtomicReference<>();
      run(tx -> {
        try {
          maintenance.moveContentGraph(tx, from, to);
        } catch (final RuntimeException e) {
          failure.set(e);
        }
      });
      assertThat(failure.get()).isNotNull();
      expectation.accept(failure.get());
      assertThat(counts()).isEqualTo(before);
    }

    private List<Long> counts() {
      return List.of(count(OLD), count(NEW), count(OTHER), count(VersioningGraphs.CONFIG),
          count(VersioningGraphs.HISTORY));
    }

    /**
     * Runs {@code slow} in a transaction, commits {@code competitor} before the slow one commits,
     * and returns what the slow transaction ended with: {@code null} for a commit.
     */
    private Throwable outcomeAgainst(final Consumer<DatasetTx> slow, final Runnable competitor)
        throws InterruptedException {
      final CountDownLatch slowHasRun = new CountDownLatch(1);
      final CountDownLatch competitorDone = new CountDownLatch(1);
      final AtomicReference<Throwable> competitorFailure = new AtomicReference<>();
      final Thread competing = new Thread(() -> {
        try {
          slowHasRun.await();
          competitor.run();
        } catch (final InterruptedException e) {
          Thread.currentThread().interrupt();
        } catch (final RuntimeException e) {
          competitorFailure.set(e);
        } finally {
          competitorDone.countDown();
        }
      });
      competing.start();
      Throwable outcome = null;
      try {
        run(tx -> {
          slow.accept(tx);
          slowHasRun.countDown();
          await(competitorDone);
        });
      } catch (final RuntimeException e) {
        outcome = e;
      } finally {
        slowHasRun.countDown();
      }
      competing.join();
      assertThat(competitorFailure.get()).isNull();
      return outcome;
    }

    private static void await(final CountDownLatch latch) {
      try {
        latch.await();
      } catch (final InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }

    /** Four triples: a literal and a blank node on the proxy IRI, the node's, a fragment's. */
    private Graph resource(final IRI proxy, final String value) {
      final BlankNode node = rdf.createBlankNode();
      final Graph graph = new SimpleGraph();
      graph.add(proxy, P, rdf.createLiteral(value));
      graph.add(proxy, Q, node);
      graph.add(node, P, rdf.createLiteral(value + "-deep"));
      graph.add(new SimpleIRI(proxy.getIRIString() + "#part"), P, rdf.createLiteral(value + "-part"));
      return graph;
    }

    private void write(final ResourceVersioning versioning, final IRI proxy, final ReadableGraph content) {
      run(tx -> versioning.replaceDraft(tx, proxy, content, versioning.readDraft(tx, proxy).token()));
    }

    private void publish(final ResourceVersioning versioning, final IRI proxy) {
      run(tx -> versioning.publish(tx, List.of(versioning.readDraft(tx, proxy).token()), EntryDetails.NONE));
    }

    private RevisionToken token(final ResourceVersioning versioning, final IRI proxy) {
      return transactor.inTransaction(tx -> versioning.readDraft(tx, proxy).token());
    }

    private long count(final IRI graph) {
      return transactor.inTransaction(tx -> tx.count(graph));
    }

    private void run(final Consumer<DatasetTx> work) {
      transactor.inTransaction(tx -> {
        work.accept(tx);
        return null;
      });
    }
  }
}
