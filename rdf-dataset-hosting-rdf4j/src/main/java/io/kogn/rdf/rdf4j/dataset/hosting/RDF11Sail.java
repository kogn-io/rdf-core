// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.rdf4j.dataset.hosting;

import org.eclipse.rdf4j.model.IRI;
import org.eclipse.rdf4j.model.Literal;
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
 * <p>A literal without a base direction whose language tag ends in {@code --ltr} or {@code --rtl}
 * counts as directional; {@code STRLANG("x", "en--ltr")} creates one. A {@code NativeStore} keeps
 * language and direction in one string and splits it on exactly these endings, so it reads the
 * literal back as directional. A {@code MemoryStore} does not; it is held to the same rule so that
 * both kinds of dataset take in the same content. RDF4J compares the ending case-sensitively, and
 * so does this check: {@code en--LTR} is an invalid language tag like any other.</p>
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
      if (object instanceof Literal literal) {
        literal.getLanguage().filter(RDF11Connection::endsInBaseDirection).ifPresent(tag -> {
          throw new IllegalStateException("RDF 1.2 directional language string is not supported by the port data model"
              + " (object of " + predicate + ", language tag \"" + tag + "\")");
        });
      }
    }

    private static boolean endsInBaseDirection(final String languageTag) {
      return languageTag.endsWith(Literal.LTR_SUFFIX) || languageTag.endsWith(Literal.RTL_SUFFIX);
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
