// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.rdf4j.shacl;

import org.eclipse.rdf4j.model.Value;
import org.eclipse.rdf4j.query.BindingSet;
import org.eclipse.rdf4j.query.Dataset;
import org.eclipse.rdf4j.query.algebra.Service;
import org.eclipse.rdf4j.query.algebra.Var;
import org.eclipse.rdf4j.query.algebra.evaluation.QueryEvaluationStep;
import org.eclipse.rdf4j.query.algebra.evaluation.TripleSource;
import org.eclipse.rdf4j.query.algebra.evaluation.impl.DefaultEvaluationStrategy;
import org.eclipse.rdf4j.query.algebra.evaluation.impl.DefaultEvaluationStrategyFactory;
import org.eclipse.rdf4j.query.algebra.evaluation.impl.EvaluationStatistics;
import org.eclipse.rdf4j.query.algebra.evaluation.impl.QueryEvaluationContext;

/**
 * RDF4J's default query evaluation, except that every {@code SERVICE} call is refused.
 *
 * <p>The refusal replaces the evaluation of the {@code SERVICE} node, whose own code swallows a
 * failure under {@code SILENT} and turns down an endpoint that is no IRI before it asks for a
 * service. A join that batches the calls to a constant endpoint skips the node and asks the
 * strategy for the service, so the {@link RefusingServiceResolver} refuses there.</p>
 */
final class ServiceRefusingStrategyFactory extends DefaultEvaluationStrategyFactory {

  private final RefusingServiceResolver services;

  ServiceRefusingStrategyFactory(RefusingServiceResolver services) {
    super(services);
    this.services = services;
  }

  /** The strategy differs from the default in {@code SERVICE} only, so {@code GRAPH} is parsed as for the default. */
  @Override
  @SuppressWarnings("removal")
  public boolean supportsGraphAlgebra() {
    return true;
  }

  @Override
  protected DefaultEvaluationStrategy createStrategy(Dataset dataset, TripleSource tripleSource,
      EvaluationStatistics evaluationStatistics) {
    return new DefaultEvaluationStrategy(tripleSource, dataset, services, getQuerySolutionCacheThreshold(),
        evaluationStatistics, isTrackResultSize()) {
      @Override
      protected QueryEvaluationStep prepare(Service service, QueryEvaluationContext context) {
        return bindings -> {
          throw services.refuse(endpointOf(service.getServiceRef(), bindings));
        };
      }
    };
  }

  private static String endpointOf(Var serviceRef, BindingSet bindings) {
    Value endpoint = serviceRef.hasValue() ? serviceRef.getValue() : bindings.getValue(serviceRef.getName());
    if (endpoint == null) {
      return "?" + serviceRef.getName();
    }
    return endpoint.isIRI() ? "<" + endpoint.stringValue() + ">" : endpoint.toString();
  }
}
