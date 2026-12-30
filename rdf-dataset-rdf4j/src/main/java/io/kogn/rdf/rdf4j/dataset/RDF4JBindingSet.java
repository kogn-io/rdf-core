// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.rdf4j.dataset;

import java.util.Optional;
import java.util.Set;

import io.kogn.rdf.dataset.BindingSet;
import io.kogn.rdf.rdf4j.internal.RDF4JConverters;
import io.kogn.rdf.terms.RDFTerm;

/**
 * RDF4J-based implementation of BindingSet.
 *
 * <p>Wraps an RDF4J {@link org.eclipse.rdf4j.query.BindingSet} and adapts it
 * to our API.</p>
 *
 * <p>The port data model has no RDF 1.2 triple terms ({@code <<( s p o )>>}) and no directional
 * language strings ({@code "x"@en--ltr}). A store can still hold them, because a SPARQL update
 * accepts them, and a query can compute them; a result row binding one is rejected on creation
 * with an {@link IllegalStateException}, so {@code select} fails instead of the first access to the
 * value.</p>
 *
 * <p>A term RDF4J rejects when it is added to a store, such as an ill-typed literal, is handed out
 * as it is: the data model holds it, and creating a term runs none of those checks. A value the
 * data model does not accept either, such as a blank node with an empty identifier written past
 * this library, fails on access with an {@link IllegalArgumentException}.</p>
 */
final class RDF4JBindingSet implements BindingSet {

  private final org.eclipse.rdf4j.query.BindingSet rdf4jBindingSet;

  /**
   * Wraps the given RDF4J binding set.
   *
   * @param rdf4jBindingSet the RDF4J binding set to adapt
   * @throws IllegalStateException if a binding is an RDF 1.2 triple term or directional language
   *     string, which the port data model cannot represent
   */
  RDF4JBindingSet(org.eclipse.rdf4j.query.BindingSet rdf4jBindingSet) {
    for (final org.eclipse.rdf4j.query.Binding binding : rdf4jBindingSet) {
      RDF4JConverters.requireRDF11Term(binding.getValue(), "bound to ?" + binding.getName());
    }
    this.rdf4jBindingSet = rdf4jBindingSet;
  }

  @Override
  public Set<String> getBindingNames() {
    return rdf4jBindingSet.getBindingNames();
  }

  @Override
  public Optional<RDFTerm> getValue(String bindingName) {
    return Optional.ofNullable(rdf4jBindingSet.getValue(bindingName)).map(this::toRDFTerm);
  }

  @Override
  public boolean hasBinding(String bindingName) {
    return rdf4jBindingSet.hasBinding(bindingName);
  }

  @Override
  public int size() {
    return rdf4jBindingSet.size();
  }

  /**
   * Converts an RDF4J Value to our RDFTerm.
   */
  private RDFTerm toRDFTerm(org.eclipse.rdf4j.model.Value value) {
    return RDF4JValues.toTerm(value);
  }
}
