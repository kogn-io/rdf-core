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
 * <p>Refusing alone does not end the run: RDF4J swallows the failure of a {@code SERVICE SILENT}
 * and carries on as if the call had matched. The resolver therefore remembers the refusal, for the
 * validator to ask once the run is over.</p>
 */
final class RefusingServiceResolver implements FederatedServiceResolver {

  private final AtomicReference<String> refusedEndpoint = new AtomicReference<>();

  @Override
  public FederatedService getService(String serviceUrl) {
    refusedEndpoint.compareAndSet(null, serviceUrl);
    throw new QueryEvaluationException("SERVICE is not available during SHACL validation: " + serviceUrl);
  }

  /** The endpoint of the first call that was refused, empty if the run made none. */
  Optional<String> refusedEndpoint() {
    return Optional.ofNullable(refusedEndpoint.get());
  }
}
