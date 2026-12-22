// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.versioning;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Arrays;
import java.util.List;
import java.util.function.Function;

import org.eclipse.rdf4j.repository.Repository;
import org.eclipse.rdf4j.repository.sail.SailRepository;
import org.eclipse.rdf4j.sail.memory.MemoryStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.kogn.rdf.dataset.DatasetTransactor;
import io.kogn.rdf.dataset.DatasetTx;
import io.kogn.rdf.rdf4j.dataset.DatasetTransactorRdf4j;
import io.kogn.rdf.terms.Graph;
import io.kogn.rdf.terms.IRI;
import io.kogn.rdf.terms.Literal;
import io.kogn.rdf.terms.RDFTerm;
import io.kogn.rdf.terms.SimpleGraph;
import io.kogn.rdf.terms.SimpleIRI;
import io.kogn.rdf.terms.SimpleRdf;

/**
 * The content-graph binding of a versioned dataset (ADR-0023), run against a real
 * {@code DatasetTx} over an in-memory RDF4J store.
 */
class ResourceVersioningNamedGraphsTest {

  private static final IRI CONTENT = new SimpleIRI("https://example.org/graph/content");
  private static final IRI OTHER = new SimpleIRI("https://example.org/graph/other");

  private Repository repository;
  private DatasetTransactor transactor;

  @BeforeEach
  void setUp() {
    repository = new SailRepository(new MemoryStore());
    repository.init();
    transactor = new DatasetTransactorRdf4j(repository);
  }

  @AfterEach
  void tearDown() {
    repository.shutDown();
  }

  @Test
  void firstUseRecordsTheContentGraphInTheConfigGraph() {
    final ResourceVersioning versioning = new ResourceVersioningNamedGraphs(CONTENT);

    transactor.inTransaction(tx -> {
      versioning.bindContentGraph(tx);
      return null;
    });

    assertThat(configCount()).isEqualTo(1);
    final boolean recorded = transactor.inTransaction(
        tx -> tx.contains(VersioningGraphs.CONFIG, VersioningGraphs.CONFIG, VocabVersioning.CONTENT_GRAPH, CONTENT));
    assertThat(recorded).isTrue();
  }

  @Test
  void laterUseWithTheSameContentGraphChangesNothing() {
    bind(new ResourceVersioningNamedGraphs(CONTENT));

    bind(new ResourceVersioningNamedGraphs(new SimpleIRI(CONTENT.getIRIString())));

    assertThat(configCount()).isEqualTo(1);
  }

  @Test
  void laterUseWithAnotherContentGraphIsRejectedAndChangesNothing() {
    bind(new ResourceVersioningNamedGraphs(CONTENT));
    final ResourceVersioning other = new ResourceVersioningNamedGraphs(OTHER);

    assertThatThrownBy(() -> bind(other)).isInstanceOfSatisfying(ContentGraphMismatchException.class, e -> {
      assertThat(e.requested()).isEqualTo(OTHER);
      assertThat(e.recorded()).containsExactly(CONTENT);
      assertThat(e.getMessage()).contains(CONTENT.getIRIString(), OTHER.getIRIString());
    });
    assertThat(configCount()).isEqualTo(1);
  }

  @Test
  void aConfigGraphRecordingTwoContentGraphsIsRejectedEvenForOneOfThem() {
    record(CONTENT, OTHER);
    final ResourceVersioning versioning = new ResourceVersioningNamedGraphs(CONTENT);

    assertThatThrownBy(() -> bind(versioning)).isInstanceOfSatisfying(ContentGraphMismatchException.class, e -> {
      assertThat(e.requested()).isEqualTo(CONTENT);
      assertThat(e.recorded()).containsExactlyInAnyOrder(CONTENT, OTHER);
    });
    assertThat(configCount()).isEqualTo(2);
  }

  @Test
  void aConfigGraphRecordingALiteralIsRejected() {
    final Literal literal = new SimpleRdf().createLiteral(CONTENT.getIRIString());
    record(literal);
    final ResourceVersioning versioning = new ResourceVersioningNamedGraphs(CONTENT);

    assertThatThrownBy(() -> bind(versioning)).isInstanceOfSatisfying(ContentGraphMismatchException.class, e -> {
      assertThat(e.requested()).isEqualTo(CONTENT);
      assertThat(e.recorded()).containsExactly(literal);
    });
    assertThat(configCount()).isEqualTo(1);
  }

  @Test
  void bindingWithinTheSameTransactionIsVisibleToALaterCheck() {
    final ResourceVersioning versioning = new ResourceVersioningNamedGraphs(CONTENT);
    final ResourceVersioning other = new ResourceVersioningNamedGraphs(OTHER);

    assertThatThrownBy(() -> transactor.inTransaction(tx -> {
      versioning.bindContentGraph(tx);
      other.bindContentGraph(tx);
      return null;
    })).isInstanceOf(ContentGraphMismatchException.class);
    assertThat(configCount()).isZero();
  }

  @Test
  void anAbortedTransactionLeavesNoBindingBehind() {
    final ResourceVersioning versioning = new ResourceVersioningNamedGraphs(CONTENT);

    assertThatThrownBy(() -> transactor.inTransaction(tx -> {
      versioning.bindContentGraph(tx);
      throw new IllegalStateException("abort");
    })).hasMessage("abort");

    assertThat(configCount()).isZero();
    bind(new ResourceVersioningNamedGraphs(OTHER));
    assertThat(configCount()).isEqualTo(1);
  }

  @Test
  void aGraphOfTheLibraryIsNoContentGraph() {
    for (final IRI graph : VersioningGraphs.ALL) {
      final IRI copy = new SimpleIRI(graph.getIRIString());
      assertThatThrownBy(() -> new ResourceVersioningNamedGraphs(copy)).isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining(graph.getIRIString());
    }
  }

  @Test
  void anUnusedIRIUnderTheGraphPrefixIsNoContentGraph() {
    for (final String name : List.of("", "tags", "content/a", "published#x")) {
      final IRI reserved = new SimpleIRI(VersioningGraphs.PREFIX + name);
      assertThatThrownBy(() -> new ResourceVersioningNamedGraphs(reserved)).isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining(reserved.getIRIString())
          .hasMessageContaining(VersioningGraphs.PREFIX);
    }
  }

  @Test
  void anIRIThatOnlyResemblesTheGraphPrefixIsAContentGraph() {
    for (final String text : List.of("https://w3id.org/kognio/rdf/versioning/graph",
        "https://w3id.org/kognio/rdf/versioning/graphs/a", "http://w3id.org/kognio/rdf/versioning/graph/a")) {
      final IRI graph = new SimpleIRI(text);
      assertThat(new ResourceVersioningNamedGraphs(graph).contentGraph()).isEqualTo(graph);
    }
  }

  @Test
  void nullIsRejected() {
    assertThatThrownBy(() -> new ResourceVersioningNamedGraphs(null)).isInstanceOf(NullPointerException.class);
    final ResourceVersioning versioning = new ResourceVersioningNamedGraphs(CONTENT);
    assertThatThrownBy(() -> versioning.bindContentGraph(null)).isInstanceOf(NullPointerException.class);
  }

  @Test
  void aNullArgumentIsReportedBeforeTheContentGraphIsCheckedOrAnArgumentIsValidated() {
    // given a dataset bound to another content graph, so binding would fail with a mismatch
    bind(new ResourceVersioningNamedGraphs(OTHER));
    final ResourceVersioning versioning = new ResourceVersioningNamedGraphs(CONTENT);
    final IRI proxy = new SimpleIRI("https://example.org/resource/a");
    final IRI withFragment = new SimpleIRI("https://example.org/resource/a#part");
    final RevisionToken token = new RevisionToken(proxy, 0);
    final List<RevisionToken> holdingNull = Arrays.asList(token, null);

    // when, then
    for (final Function<DatasetTx, ?> call : List.<Function<DatasetTx, ?>>of(tx -> versioning.readDraft(tx, null),
        tx -> versioning.replaceDraft(tx, proxy, null, token),
        tx -> versioning.replaceDraft(tx, withFragment, new SimpleGraph(), null),
        tx -> versioning.publish(tx, holdingNull, EntryDetails.NONE), tx -> versioning.readPublished(tx, null),
        tx -> versioning.readVersionByCID(tx, null), tx -> versioning.readVersion(tx, null, 0),
        tx -> versioning.history(tx, null), tx -> versioning.publishState(tx, null),
        tx -> versioning.delete(tx, withFragment, null, EntryDetails.NONE),
        tx -> versioning.delete(tx, proxy, token, null))) {
      assertThatThrownBy(() -> transactor.inTransaction(call)).isExactlyInstanceOf(NullPointerException.class);
    }
  }

  @Test
  void reportsItsContentGraph() {
    assertThat(new ResourceVersioningNamedGraphs(CONTENT).contentGraph()).isEqualTo(CONTENT);
  }

  private void bind(final ResourceVersioning versioning) {
    transactor.inTransaction(tx -> {
      versioning.bindContentGraph(tx);
      return null;
    });
  }

  /** Writes content-graph records past the library, as in a corrupted config graph. */
  private void record(final RDFTerm... values) {
    final Graph config = new SimpleGraph();
    for (final RDFTerm value : values) {
      config.add(VersioningGraphs.CONFIG, VocabVersioning.CONTENT_GRAPH, value);
    }
    transactor.inTransaction(tx -> tx.add(VersioningGraphs.CONFIG, config));
  }

  private long configCount() {
    return transactor.inTransaction(tx -> tx.count(VersioningGraphs.CONFIG));
  }
}
