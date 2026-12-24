// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.shacl;

import io.kogn.rdf.terms.ReadableGraph;

/**
 * Backend-neutral, non-transactional SHACL validation: validates a candidate data graph
 * against a set of SHACL shapes and returns a structured report.
 *
 * <p>This port is stateless and store-independent — it operates purely on
 * {@link ReadableGraph} inputs, so a consumer that fully controls its own write path can
 * validate a candidate graph <em>before</em> writing it, without requiring the store
 * itself to be schema-constrained. It is the leaner sibling of a transactional,
 * write-path-enforced SHACL sail: no coupling to a dataset's commit path.</p>
 *
 * <h2>A shapes graph is evaluated in full or rejected</h2>
 *
 * <p>An implementation whose backend does not evaluate a construct the shapes graph uses throws
 * {@link ShaclValidationException} naming it; it must not hand out a report that conforms because
 * something was never checked. That holds for every term of the SHACL namespace — SHACL Core,
 * SHACL-SPARQL, the SHACL Advanced Features, SHACL-JS, and terms the backend does not know at all —
 * and for an entailment regime ({@code sh:entailment}) the backend does not support. So every
 * construct of a shapes graph that passes takes part in the evaluation. Which constructs a backend
 * rejects is part of its implementation's documentation.</p>
 *
 * <p>This is a promise about constructs, not about defects of a backend: one that evaluates a
 * construct can still get it wrong for particular data, so that a report conforms although the data
 * does not, or lacks a result, or holds one that is no violation. An implementation that knows of
 * such a case names it in its documentation.</p>
 *
 * <p>Terms that ask for no validation are accepted: non-validating properties such as
 * {@code sh:name} or {@code sh:order}, and declarations nothing uses. A predicate outside the SHACL
 * namespace has no meaning in SHACL and is an annotation. An implementation rejects the constraints
 * of another vocabulary, such as DASH, only as far as it knows them; which ones is, again, part of
 * its documentation.</p>
 *
 * <p>The shapes graph is what the caller passes. An {@code owl:imports} in it is not followed.
 * Class membership follows {@code rdfs:subClassOf} in the data only as far as
 * {@link ValidationOptions#rdfsSubClassReasoning()} says.</p>
 *
 * <h2>No network access</h2>
 *
 * <p>Validation reads the two graphs it is given and nothing else, so a shapes graph from an
 * untrusted source cannot make the validator contact a server. A SPARQL query in the shapes graph,
 * such as that of a {@code sh:sparql} constraint, that holds a {@code SERVICE} call fails with
 * {@link ShaclValidationException} as soon as it is to be evaluated, {@code SERVICE SILENT}
 * included and whether or not the data would lead to the call. A call with an empty body, which asks
 * the endpoint for nothing, may be dropped instead.</p>
 */
public interface ShaclValidation {

  /**
   * Validates {@code data} against {@code shapes}.
   *
   * @param data the candidate data graph to validate; must not be {@code null}
   * @param shapes the SHACL shapes graph to validate against; must not be {@code null}
   * @param options validation options (e.g. RDFS subclass reasoning); must not be
   *     {@code null}
   * @return the validation report; never {@code null}
   * @throws NullPointerException if {@code data}, {@code shapes} or {@code options} is
   *     {@code null}
   * @throws ShaclValidationException if no report can be produced — e.g. the shapes graph
   *     cannot be parsed as SHACL, a shape uses a construct the backend does not support, or
   *     one of the two graphs holds a term the backend rejects — as opposed to a normal run
   *     that reports non-conformance through {@link ShaclReport#conforms()}. Implementations
   *     must wrap every such failure in this neutral type, keeping the original as
   *     {@linkplain Throwable#getCause() cause}, rather than letting a backend-specific
   *     exception reach the caller. This covers handing the graphs to the backend as much as
   *     the validation itself: a caller sees one exception type either way. It also covers
   *     running out of stack on a valid shapes graph whose lists are too long or whose shapes,
   *     paths or SPARQL queries are nested too deep for the backend: a {@link StackOverflowError} is wrapped too.
   *     An implementation translates no other {@link Error}, such as an {@link OutOfMemoryError}.
   *     It reaches the caller as it is, unless the backend has already wrapped it in an exception
   *     of its own; then it is found in the cause chain of the {@link ShaclValidationException}.
   */
  ShaclReport validate(ReadableGraph data, ReadableGraph shapes, ValidationOptions options);
}
