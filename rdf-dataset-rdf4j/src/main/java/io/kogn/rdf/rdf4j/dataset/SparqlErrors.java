// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.rdf4j.dataset;

import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

import org.eclipse.rdf4j.query.BooleanQuery;
import org.eclipse.rdf4j.query.GraphQuery;
import org.eclipse.rdf4j.query.MalformedQueryException;
import org.eclipse.rdf4j.query.Operation;
import org.eclipse.rdf4j.query.Query;
import org.eclipse.rdf4j.query.QueryLanguage;
import org.eclipse.rdf4j.query.TupleQuery;
import org.eclipse.rdf4j.repository.RepositoryConnection;

import io.kogn.rdf.dataset.MalformedSparqlException;
import io.kogn.rdf.dataset.SparqlEvaluationException;
import io.kogn.rdf.rdf4j.internal.RDF4JConverters;
import io.kogn.rdf.terms.RDFTerm;

/**
 * Translates RDF4J SPARQL failures into the neutral dataset-port exceptions, and applies
 * pre-bound variables to a prepared operation.
 *
 * <p>A SPARQL call can fail at two stages, once {@link Connections} has opened its connection.
 * Preparation ({@code prepareTupleQuery} and friends) throws RDF4J's
 * {@link MalformedQueryException} for a string that does not parse, and an
 * {@link IllegalArgumentException} for a query that parses but has another form than the method
 * prepares, such as an {@code ASK} handed to {@code select}. Evaluation —
 * {@code evaluate()}/{@code execute()}, and reading the result afterwards — throws
 * {@code QueryEvaluationException} or {@code UpdateExecutionException} for a well-formed
 * operation the backend could not carry out, such as a {@code SERVICE} clause against an
 * unreachable endpoint. No backend type may reach a consumer of the {@code io.kogn.rdf.dataset}
 * ports, so every RDF4J call of a SPARQL operation is routed through
 * {@link #translating(Supplier)} (or {@link #executing(Runnable)} for an update), which rethrows
 * a parse failure as the neutral {@link MalformedSparqlException} and every other failure as the
 * neutral {@link SparqlEvaluationException}, with the original kept as cause. A query of the wrong
 * form is a defect of the call: {@link #preparedSelect}, {@link #preparedConstruct} and
 * {@link #preparedAsk} report it as an {@link IllegalArgumentException}. Both checks are RDF4J's:
 * a repository that does not parse while preparing fails only at evaluation, see
 * {@link SparqlQueryRdf4j}.</p>
 *
 * <p>The catch is {@link RuntimeException}, not RDF4J's own {@code RDF4JException}, for the same
 * reason {@code DatasetExportRdf4j} catches broadly: a sail — an inferencer, a federation — may
 * signal through a foreign unchecked exception that {@code SailRepositoryConnection} passes on
 * unwrapped. What makes the blanket catch safe is what the callers keep <em>out</em> of it:
 * checking the caller's arguments ({@link #requireArguments}), binding the caller's terms
 * ({@link #bound}) and converting the RDF4J result into port types all run outside, so a defect
 * in this library — or a {@code null} argument the port forbids — is never disguised as an
 * evaluation failure. Only RDF4J calls go in.</p>
 */
final class SparqlErrors {

  private SparqlErrors() {
  }

  /**
   * Checks the arguments of a SPARQL operation before any RDF4J call is made: a {@code null}
   * string, a {@code null} bindings map or a {@code null} name or value in it is a
   * {@link NullPointerException}, an empty or blank string an {@link IllegalArgumentException}.
   *
   * @param sparql the caller's SPARQL string
   * @param bindings the caller's pre-bound variables
   * @throws NullPointerException if {@code sparql} or {@code bindings} is {@code null}, or
   *     {@code bindings} holds a {@code null} name or value
   * @throws IllegalArgumentException if {@code sparql} is empty or blank
   */
  static void requireArguments(final String sparql, final Map<String, RDFTerm> bindings) {
    Objects.requireNonNull(sparql, "sparql must not be null");
    Objects.requireNonNull(bindings, "bindings must not be null");
    bindings.forEach((name, value) -> {
      Objects.requireNonNull(name, "bindings must not hold a null name");
      Objects.requireNonNull(value, () -> "bindings must not hold a null value, but ?" + name + " is null");
    });
    if (sparql.isBlank()) {
      throw new IllegalArgumentException("sparql must not be empty or blank");
    }
  }

  /**
   * Runs an RDF4J call of a SPARQL operation, translating its failures into the neutral port
   * exceptions.
   *
   * @param <T> the type of the call's result
   * @param backendCall the RDF4J preparation, or the RDF4J evaluation together with reading its
   *     result to the end; must contain nothing but RDF4J calls (see the class Javadoc)
   * @return whatever the call returns
   * @throws MalformedSparqlException if RDF4J rejects the string as malformed
   * @throws SparqlEvaluationException if the call fails in any other way
   */
  static <T> T translating(final Supplier<T> backendCall) {
    try {
      return backendCall.get();
    } catch (final RuntimeException e) {
      throw neutral(e);
    }
  }

  private static RuntimeException neutral(final RuntimeException failure) {
    return failure instanceof MalformedQueryException
        ? new MalformedSparqlException(failure.getMessage(), failure)
        : new SparqlEvaluationException(failure.getMessage(), failure);
  }

  /**
   * Prepares a {@code SELECT} query.
   *
   * @param connection the connection to prepare it on
   * @param sparql the caller's query string
   * @return the prepared query
   * @throws IllegalArgumentException if {@code sparql} is a query of another form
   * @throws MalformedSparqlException if RDF4J rejects the string as malformed
   * @throws SparqlEvaluationException if the preparation fails in any other way
   */
  static TupleQuery preparedSelect(final RepositoryConnection connection, final String sparql) {
    return prepared("SELECT", TupleQuery.class, connection, sparql,
        () -> connection.prepareTupleQuery(QueryLanguage.SPARQL, sparql));
  }

  /**
   * Prepares a {@code CONSTRUCT} query, failing like
   * {@link #preparedSelect(RepositoryConnection, String)}. A {@code DESCRIBE} passes as well: to
   * RDF4J both are graph queries.
   *
   * @param connection the connection to prepare it on
   * @param sparql the caller's query string
   * @return the prepared query
   */
  static GraphQuery preparedConstruct(final RepositoryConnection connection, final String sparql) {
    return prepared("CONSTRUCT", GraphQuery.class, connection, sparql,
        () -> connection.prepareGraphQuery(QueryLanguage.SPARQL, sparql));
  }

  /**
   * Prepares an {@code ASK} query, failing like
   * {@link #preparedSelect(RepositoryConnection, String)}.
   *
   * @param connection the connection to prepare it on
   * @param sparql the caller's query string
   * @return the prepared query
   */
  static BooleanQuery preparedAsk(final RepositoryConnection connection, final String sparql) {
    return prepared("ASK", BooleanQuery.class, connection, sparql,
        () -> connection.prepareBooleanQuery(QueryLanguage.SPARQL, sparql));
  }

  private static <Q extends Query> Q prepared(final String form, final Class<Q> type,
      final RepositoryConnection connection, final String sparql, final Supplier<Q> preparation) {
    try {
      return preparation.get();
    } catch (final RuntimeException e) {
      if (e instanceof IllegalArgumentException && isOfAnotherForm(type, connection, sparql)) {
        throw new IllegalArgumentException("the SPARQL string is a query of another form than " + form, e);
      }
      throw neutral(e);
    }
  }

  /**
   * Whether the string is a valid query, but not of the given type. Asked only after a preparation
   * for that type failed: RDF4J reports the wrong form as a bare {@link IllegalArgumentException},
   * which a sail may also throw for reasons of its own.
   */
  private static boolean isOfAnotherForm(final Class<? extends Query> type, final RepositoryConnection connection,
      final String sparql) {
    try {
      return !type.isInstance(connection.prepareQuery(QueryLanguage.SPARQL, sparql));
    } catch (final RuntimeException e) {
      return false;
    }
  }

  /**
   * Runs the RDF4J execution of a SPARQL update, translating its failures like
   * {@link #translating(Supplier)}.
   *
   * @param backendCall the RDF4J {@code execute()} call; must contain nothing but RDF4J calls
   * @throws MalformedSparqlException if RDF4J rejects the string as malformed
   * @throws SparqlEvaluationException if the execution fails in any other way
   */
  static void executing(final Runnable backendCall) {
    translating(() -> {
      backendCall.run();
      return null;
    });
  }

  /**
   * Applies pre-bound variables to a prepared operation via
   * {@link Operation#setBinding(String, org.eclipse.rdf4j.model.Value)}.
   *
   * @param <T> the type of the prepared operation
   * @param operation the prepared query or update to bind against
   * @param bindings variable name (without the leading {@code ?}) to value; must not be
   *     {@code null}
   * @return {@code operation}, for chaining
   */
  static <T extends Operation> T bound(final T operation, final Map<String, RDFTerm> bindings) {
    bindings.forEach((name, value) -> operation.setBinding(name, RDF4JConverters.toRDF4JValue(value)));
    return operation;
  }
}
