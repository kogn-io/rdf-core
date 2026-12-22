// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.rdf4j.shacl;

import org.eclipse.rdf4j.model.Value;
import org.eclipse.rdf4j.query.BindingSet;
import org.eclipse.rdf4j.query.Dataset;
import org.eclipse.rdf4j.query.algebra.Service;
import org.eclipse.rdf4j.query.algebra.TupleExpr;
import org.eclipse.rdf4j.query.algebra.Var;
import org.eclipse.rdf4j.query.algebra.evaluation.TripleSource;
import org.eclipse.rdf4j.query.algebra.evaluation.impl.DefaultEvaluationStrategy;
import org.eclipse.rdf4j.query.algebra.evaluation.impl.DefaultEvaluationStrategyFactory;
import org.eclipse.rdf4j.query.algebra.evaluation.impl.EvaluationStatistics;
import org.eclipse.rdf4j.query.algebra.helpers.AbstractQueryModelVisitor;

/**
 * RDF4J's default query evaluation, except that a query holding a {@code SERVICE} call is refused as
 * a whole.
 *
 * <p>A sail connection has the strategy optimize every query exactly once, before it evaluates any
 * part of it, so the query is searched there. Refusing the single call during the evaluation would
 * be too late: RDF4J evaluates calls in several ways, and {@code SILENT} or an expression such as
 * {@code COALESCE} swallows a failure. The {@link RefusingServiceResolver} the strategy is given
 * stands behind the search: should a call ever get past it, there is still no service to
 * contact.</p>
 */
final class ServiceRefusingStrategyFactory extends DefaultEvaluationStrategyFactory {

  private final RefusingServiceResolver services;

  ServiceRefusingStrategyFactory(RefusingServiceResolver services) {
    super(services);
    this.services = services;
  }

  /**
   * RDF4J denies this for every subclass, and then parses {@code GRAPH} so that a pattern without a
   * triple pattern matches even if there is no named graph. The evaluation of {@code GRAPH} is the
   * default one here, so it is supported.
   */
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
      public TupleExpr optimize(TupleExpr query, EvaluationStatistics statistics, BindingSet bindings) {
        refuseServiceCalls(query, bindings);
        return super.optimize(query, statistics, bindings);
      }
    };
  }

  private void refuseServiceCalls(TupleExpr query, BindingSet bindings) {
    query.visit(new AbstractQueryModelVisitor<RuntimeException>() {
      @Override
      public void meet(Service call) {
        throw services.refuse(endpointOf(call.getServiceRef(), bindings));
      }
    });
  }

  /** The endpoint as far as it is known before the evaluation: a constant, {@code $this}, or the variable's name. */
  private static String endpointOf(Var serviceRef, BindingSet bindings) {
    Value endpoint = serviceRef.hasValue() ? serviceRef.getValue() : bindings.getValue(serviceRef.getName());
    if (endpoint == null) {
      return "?" + serviceRef.getName();
    }
    return endpoint.isIRI() ? "<" + endpoint.stringValue() + ">" : endpoint.toString();
  }
}
