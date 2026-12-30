// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.rdf4j.dataset;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;

import org.eclipse.rdf4j.model.Model;
import org.eclipse.rdf4j.query.BooleanQuery;
import org.eclipse.rdf4j.query.GraphQuery;
import org.eclipse.rdf4j.query.QueryResults;
import org.eclipse.rdf4j.query.TupleQuery;
import org.eclipse.rdf4j.repository.Repository;
import org.eclipse.rdf4j.repository.RepositoryConnection;

import io.kogn.rdf.dataset.BindingSet;
import io.kogn.rdf.dataset.SparqlQuery;
import io.kogn.rdf.rdf4j.internal.RDF4JConverters;
import io.kogn.rdf.terms.RDFTerm;
import io.kogn.rdf.terms.ReadableGraph;

/**
 * RDF4J-based implementation of {@link SparqlQuery}.
 *
 * <p>Each operation opens a dedicated {@link RepositoryConnection} and closes it
 * immediately after execution, following the same pattern as
 * {@link SparqlUpdateRdf4j}. Results are materialised before the connection is
 * closed so that the caller never holds open store resources.</p>
 *
 * <p><strong>Limit: a repository that does not parse the query itself.</strong> A syntax error and
 * a query of the wrong form are recognized while RDF4J prepares the query. A
 * {@code SailRepository}, over a {@code MemoryStore} or a {@code NativeStore} for instance, parses
 * it there. A repository for a remote endpoint, such as RDF4J's {@code SPARQLRepository}, does not:
 * the query is sent as it is, and what the endpoint answers surfaces as RDF4J reports it, for a
 * query of the wrong form as a {@link io.kogn.rdf.dataset.SparqlEvaluationException}. This class
 * does not parse the query a second time to close that gap; it would refuse the syntax extensions
 * of an endpoint.</p>
 */
public class SparqlQueryRdf4j implements SparqlQuery {

  private final Repository repository;

  /**
   * Creates a SPARQL query port backed by the given RDF4J repository.
   *
   * @param repository the repository to open connections against; must be
   *     initialized — an operation on a repository that is not (shut down, or never initialized)
   *     fails, it does not initialize the repository again
   * @throws NullPointerException if {@code repository} is {@code null}
   */
  public SparqlQueryRdf4j(final Repository repository) {
    this.repository = Objects.requireNonNull(repository, "repository must not be null");
  }

  @Override
  public Stream<BindingSet> select(final String sparql) {
    return select(sparql, Map.of());
  }

  @Override
  public Stream<BindingSet> select(final String sparql, final Map<String, RDFTerm> bindings) {
    SparqlErrors.requireArguments(sparql, bindings);
    return Connections.using(repository, conn -> {
      final TupleQuery query = SparqlErrors.bound(SparqlErrors.preparedSelect(conn, sparql), bindings);
      final List<org.eclipse.rdf4j.query.BindingSet> rows = SparqlErrors
          .translating(() -> QueryResults.asList(query.evaluate()));
      return rows.stream().<BindingSet>map(RDF4JBindingSet::new).toList().stream();
    });
  }

  @Override
  public ReadableGraph construct(final String sparql) {
    return construct(sparql, Map.of());
  }

  /**
   * {@inheritDoc}
   *
   * <p>Rejects an RDF 1.2 triple term or directional language string in the result with an
   * {@link IllegalStateException}: a SPARQL update can store either, the port data model can
   * represent neither. A term RDF4J rejects when it is added, such as an ill-typed literal, fails
   * the same way.</p>
   *
   * <p>RDF4J treats a {@code DESCRIBE} as a query for a graph too, so this method evaluates one
   * instead of rejecting it. The port does not support {@code DESCRIBE}, so do not rely on it.</p>
   *
   * @throws IllegalStateException if the result holds an RDF 1.2 triple term or directional
   *     language string, or a term RDF4J rejects; for the latter the message names the term
   */
  @Override
  public ReadableGraph construct(final String sparql, final Map<String, RDFTerm> bindings) {
    SparqlErrors.requireArguments(sparql, bindings);
    return Connections.using(repository, conn -> {
      final GraphQuery query = SparqlErrors.bound(SparqlErrors.preparedConstruct(conn, sparql), bindings);
      final Model model = SparqlErrors.translating(() -> QueryResults.asModel(query.evaluate()));
      RDF4JConverters.requireRDF11Terms(model);
      return RDF4JValues.toGraph(model);
    });
  }

  @Override
  public boolean ask(final String sparql) {
    return ask(sparql, Map.of());
  }

  @Override
  public boolean ask(final String sparql, final Map<String, RDFTerm> bindings) {
    SparqlErrors.requireArguments(sparql, bindings);
    return Connections.using(repository, conn -> {
      final BooleanQuery query = SparqlErrors.bound(SparqlErrors.preparedAsk(conn, sparql), bindings);
      return SparqlErrors.translating(query::evaluate);
    });
  }
}
