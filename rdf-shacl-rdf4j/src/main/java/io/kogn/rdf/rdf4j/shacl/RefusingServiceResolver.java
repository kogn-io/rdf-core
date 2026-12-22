// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.rdf4j.shacl;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import org.eclipse.rdf4j.query.QueryEvaluationException;
import org.eclipse.rdf4j.query.algebra.evaluation.federation.FederatedService;
import org.eclipse.rdf4j.query.algebra.evaluation.federation.FederatedServiceResolver;

/**
 * Refuses every {@code SERVICE} call of one validation run, so no query in a shapes graph opens a
 * network connection.
 *
 * <p>The first refusal is remembered, for the validator to ask once the run is over: whatever RDF4J
 * makes of the exception on its way out, the run yields no report and its failure names the
 * endpoint.</p>
 */
final class RefusingServiceResolver implements FederatedServiceResolver {

  private final AtomicReference<String> refusedEndpoint = new AtomicReference<>();

  @Override
  public FederatedService getService(String serviceUrl) {
    throw refuse("<" + serviceUrl + ">");
  }

  /** Remembers the refusal of a call to {@code endpoint} and returns the exception to end it with. */
  QueryEvaluationException refuse(String endpoint) {
    refusedEndpoint.compareAndSet(null, endpoint);
    return new QueryEvaluationException("SERVICE is not available during SHACL validation: " + endpoint);
  }

  /** The endpoint of the first call that was refused, empty if the run made none. */
  Optional<String> refusedEndpoint() {
    return Optional.ofNullable(refusedEndpoint.get());
  }
}
