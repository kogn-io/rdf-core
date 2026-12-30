// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.rdf4j.dataset.hosting;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import io.kogn.rdf.dataset.hosting.DatasetHandle;
import io.kogn.rdf.dataset.hosting.DatasetId;
import io.kogn.rdf.dataset.hosting.DatasetStoreConfig;
import io.kogn.rdf.dataset.hosting.DatasetStoreConfig.Persistence;
import io.kogn.rdf.dataset.hosting.DatasetStoreLockedException;

/**
 * Another operating-system process that tries to open a dataset once and reports how that went: the
 * only way to see whether this process still holds the operating-system lock on the store.
 */
final class OpeningProcess {

  static final String OPENED = "opened";
  static final String LOCKED = "locked";

  private OpeningProcess() {
  }

  /** Runs the process to its end; returns {@link #OPENED}, {@link #LOCKED} or the failure it met. */
  static String tryToOpen(final Path root, final DatasetId id) {
    try {
      final Process process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
          "-cp", System.getProperty("java.class.path"), OpeningProcess.class.getName(), root.toString(), id.value())
          .redirectError(ProcessBuilder.Redirect.DISCARD)
          .start();
      final String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
      return output.substring(output.lastIndexOf('\n') + 1); // log output comes before it
    } catch (final IOException e) {
      throw new IllegalStateException("the opening process could not be run", e);
    }
  }

  public static void main(final String[] args) {
    final DatasetLifecycleRdf4j lifecycle = new DatasetLifecycleRdf4j(new DatasetStoreConfig(Persistence.PERSISTENT),
        Path.of(args[0]));
    String outcome;
    try (DatasetHandle ds = lifecycle.acquire(new DatasetId(args[1]))) {
      outcome = OPENED;
    } catch (final DatasetStoreLockedException e) {
      outcome = LOCKED;
    } catch (final RuntimeException e) {
      outcome = e.toString().lines().findFirst().orElseThrow(); // shows up in the failed assertion
    }
    lifecycle.shutDownAll();
    System.out.println(outcome);
  }
}
