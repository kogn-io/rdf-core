// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.rdf4j.dataset.hosting;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.eclipse.rdf4j.sail.SailLockedException;

/**
 * The claim of one store on its directory within this process, to be taken before RDF4J's lock file in
 * there is opened and given back once it is closed.
 *
 * <p>On POSIX systems a process loses every lock it holds on a file as soon as it closes <em>any</em> of
 * its descriptors of that file. RDF4J opens and closes the lock file just to find out whether a directory
 * is locked, so a second store over a directory that is open in the same process would be refused, but
 * the refusal would release the lock of the first one, and another process could open the store beside
 * it. The claim refuses the second store without touching the file.</p>
 *
 * <p>It replaces nothing of RDF4J's lock, which still decides between processes. It is known to the
 * stores of this module only, as far as they are loaded by the same class loader, and tells directories
 * apart by their real path.</p>
 */
final class StoreDirectoryClaim implements AutoCloseable {

  private static final Set<Path> CLAIMED = ConcurrentHashMap.newKeySet();

  private final Path directory;

  private StoreDirectoryClaim(final Path directory) {
    this.directory = directory;
  }

  /**
   * Claims a directory.
   *
   * @param directory the store's directory, which must exist
   * @return the claim, to be closed by the caller exactly once
   * @throws SailLockedException if the directory is claimed already; the signal RDF4J gives for a locked store
   * @throws IOException if the real path of the directory cannot be determined
   */
  static StoreDirectoryClaim of(final Path directory) throws IOException {
    final Path real = directory.toRealPath();
    if (!CLAIMED.add(real)) {
      final String thisProcess = "process " + ProcessHandle.current().pid();
      throw new SailLockedException(thisProcess, thisProcess);
    }
    return new StoreDirectoryClaim(real);
  }

  @Override
  public void close() {
    CLAIMED.remove(directory);
  }
}
