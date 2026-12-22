// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.rdf4j.dataset.hosting;

import org.eclipse.rdf4j.model.IRI;
import org.eclipse.rdf4j.model.Resource;
import org.eclipse.rdf4j.model.Value;
import org.eclipse.rdf4j.sail.Sail;
import org.eclipse.rdf4j.sail.SailConnection;
import org.eclipse.rdf4j.sail.UpdateContext;
import org.eclipse.rdf4j.sail.helpers.SailConnectionWrapper;
import org.eclipse.rdf4j.sail.helpers.SailWrapper;

import io.kogn.rdf.rdf4j.internal.RDF4JConverters;

/**
 * Keeps a store within the RDF 1.1 data model of {@link io.kogn.rdf.terms}: a statement whose
 * object is an RDF 1.2 triple term or directional language string is refused when it is added.
 *
 * <p>The check sits at the sail because every write arrives there: {@code INSERT DATA},
 * {@code LOAD}, {@code INSERT … WHERE} and the graph operations ({@code ADD}, {@code COPY},
 * {@code MOVE}) of a SPARQL update call the {@code addStatement} overload with an
 * {@link UpdateContext}, a repository connection the one without;
 * {@link SailConnection#addStatements} ends in the latter. A wrapper around the repository
 * connection would be bypassed by a prepared update. The object is the only position to check:
 * neither term is a {@link Resource}, and a triple term nested in another is the object of a
 * triple term itself.</p>
 *
 * <p>Only adding is checked. A store that already holds such content opens, exports it and
 * removes it as before.</p>
 *
 * <p>The refusal is deliberately not a {@code SailException}. RDF4J swallows its own exception
 * types for an operation marked {@code SILENT} and commits what the operation did up to then, so
 * a {@code COPY SILENT} would empty its target and report success. As a foreign exception the
 * refusal ends the update, {@code SILENT} or not, and rolls back the transaction the update
 * opened.</p>
 */
final class RDF11Sail extends SailWrapper {

  /**
   * Wraps a store.
   *
   * @param store the store to keep within RDF 1.1
   */
  RDF11Sail(final Sail store) {
    super(store);
  }

  @Override
  public SailConnection getConnection() {
    return new RDF11Connection(super.getConnection());
  }

  private static final class RDF11Connection extends SailConnectionWrapper {

    private RDF11Connection(final SailConnection connection) {
      super(connection);
    }

    @Override
    public void addStatement(final Resource subj, final IRI pred, final Value obj, final Resource... contexts) {
      requireRDF11(pred, obj);
      super.addStatement(subj, pred, obj, contexts);
    }

    @Override
    public void addStatement(final UpdateContext modify, final Resource subj, final IRI pred, final Value obj,
        final Resource... contexts) {
      requireRDF11(pred, obj);
      super.addStatement(modify, subj, pred, obj, contexts);
    }

    private static void requireRDF11(final IRI predicate, final Value object) {
      RDF4JConverters.requireRDF11Term(object, "object of " + predicate);
    }

    /**
     * {@inheritDoc}
     *
     * <p>A wrapper has to confirm this itself, or queries are parsed into the legacy algebra. This
     * one passes algebra on untouched, so the store's answer holds.</p>
     */
    @Override
    @SuppressWarnings("removal")
    public boolean supportsGraphAlgebra() {
      return getWrappedConnection().supportsGraphAlgebra();
    }
  }
}
