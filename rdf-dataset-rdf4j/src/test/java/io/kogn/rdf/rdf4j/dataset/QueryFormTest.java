// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.rdf4j.dataset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import java.util.function.BiConsumer;
import java.util.stream.Stream;

import org.eclipse.rdf4j.query.QueryLanguage;
import org.eclipse.rdf4j.query.TupleQuery;
import org.eclipse.rdf4j.repository.Repository;
import org.eclipse.rdf4j.repository.RepositoryConnection;
import org.eclipse.rdf4j.repository.base.RepositoryConnectionWrapper;
import org.eclipse.rdf4j.repository.base.RepositoryWrapper;
import org.eclipse.rdf4j.repository.sail.SailRepository;
import org.eclipse.rdf4j.sail.memory.MemoryStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import io.kogn.rdf.dataset.MalformedSparqlException;
import io.kogn.rdf.dataset.SparqlEvaluationException;
import io.kogn.rdf.dataset.SparqlQuery;

/**
 * A valid query of another form than the operation runs is a defect of the call, reported as an
 * {@link IllegalArgumentException}: neither a syntax error nor a failed evaluation, which a caller
 * may take as worth a retry.
 */
class QueryFormTest {

  private static final String SELECT = "SELECT * WHERE { ?s ?p ?o }";
  private static final String CONSTRUCT = "CONSTRUCT WHERE { ?s ?p ?o }";
  private static final String ASK = "ASK { ?s ?p ?o }";
  private static final String DESCRIBE = "DESCRIBE <https://example.org/s>";
  private static final String UPDATE = "INSERT DATA { <urn:a> <urn:b> <urn:c> }";

  private Repository repository;

  @BeforeEach
  void setUp() {
    repository = new SailRepository(new MemoryStore());
    repository.init();
  }

  @AfterEach
  void tearDown() {
    repository.shutDown();
  }

  static Stream<Arguments> wrongForms() {
    final BiConsumer<SparqlQuery, String> select = (query, sparql) -> query.select(sparql);
    final BiConsumer<SparqlQuery, String> construct = (query, sparql) -> query.construct(sparql, Map.of());
    final BiConsumer<SparqlQuery, String> ask = (query, sparql) -> query.ask(sparql);
    return Stream.of(Arguments.of("SELECT", select, CONSTRUCT), Arguments.of("SELECT", select, ASK),
        Arguments.of("SELECT", select, DESCRIBE), Arguments.of("CONSTRUCT", construct, SELECT),
        Arguments.of("CONSTRUCT", construct, ASK), Arguments.of("ASK", ask, SELECT),
        Arguments.of("ASK", ask, CONSTRUCT), Arguments.of("ASK", ask, DESCRIBE));
  }

  @ParameterizedTest(name = "{0} operation, {2}")
  @MethodSource("wrongForms")
  @DisplayName("a query of another form is an IllegalArgumentException naming the expected form")
  void queryOfAnotherForm(final String expected, final BiConsumer<SparqlQuery, String> operation, final String sparql) {
    assertThatThrownBy(() -> operation.accept(new SparqlQueryRdf4j(repository), sparql))
        .isExactlyInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("another form than " + expected);
  }

  @ParameterizedTest(name = "{0} operation, {2}")
  @MethodSource("wrongForms")
  @DisplayName("the same on a transaction")
  void queryOfAnotherFormOnATransaction(final String expected, final BiConsumer<SparqlQuery, String> operation,
      final String sparql) {
    assertThatThrownBy(() -> new DatasetTransactorRdf4j(repository).inTransaction(tx -> {
      operation.accept(tx, sparql);
      return null;
    })).isExactlyInstanceOf(IllegalArgumentException.class).hasMessageContaining("another form than " + expected);
  }

  @Test
  @DisplayName("an update handed to a query operation, or a query handed to update, does not parse there")
  void updateAndQueryMixedUp() {
    assertThatThrownBy(() -> new SparqlQueryRdf4j(repository).select(UPDATE))
        .isInstanceOf(MalformedSparqlException.class);
    assertThatThrownBy(() -> new SparqlUpdateRdf4j(repository).update(SELECT))
        .isInstanceOf(MalformedSparqlException.class);
  }

  @Test
  @DisplayName("an IllegalArgumentException the backend raises for a query of the right form stays an evaluation failure")
  void foreignIllegalArgumentIsNoWrongForm() {
    final IllegalArgumentException failure = new IllegalArgumentException("sail broke");
    final Repository failing = new RepositoryWrapper(repository) {
      @Override
      public RepositoryConnection getConnection() {
        return new RepositoryConnectionWrapper(this, super.getConnection()) {
          @Override
          public TupleQuery prepareTupleQuery(final QueryLanguage ql, final String query) {
            throw failure;
          }
        };
      }
    };

    assertThatThrownBy(() -> new SparqlQueryRdf4j(failing).select(SELECT)).isInstanceOf(SparqlEvaluationException.class)
        .hasCause(failure);
    assertThat(new SparqlQueryRdf4j(repository).select(SELECT)).isEmpty();
  }
}
