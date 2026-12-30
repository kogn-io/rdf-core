// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.rdf4j.dataset.hosting;

import java.io.File;
import java.io.IOException;

import org.eclipse.rdf4j.sail.SailException;
import org.eclipse.rdf4j.sail.nativerdf.NativeStore;

/**
 * A {@link NativeStore} that holds the {@link StoreDirectoryClaim} on its directory for as long as it
 * may hold RDF4J's lock on it. Its directory must exist when it is initialized.
 */
final class ClaimingNativeStore extends NativeStore {

  private StoreDirectoryClaim claim;

  /**
   * Creates a store over {@code directory}; nothing is opened yet.
   *
   * @param directory the store's directory
   * @param indexSpec the triple-index specification
   */
  ClaimingNativeStore(final File directory, final String indexSpec) {
    super(directory, indexSpec);
  }

  @Override
  protected void initializeInternal() {
    try {
      claim = StoreDirectoryClaim.of(getDataDir().toPath());
    } catch (final IOException e) {
      throw new SailException("cannot resolve the store directory " + getDataDir(), e);
    }
    boolean initialized = false;
    try {
      super.initializeInternal();
      initialized = true;
    } finally {
      if (!initialized) {
        claim.close();
      }
    }
  }

  @Override
  protected void shutDownInternal() {
    try {
      super.shutDownInternal();
    } finally {
      claim.close();
    }
  }
}
