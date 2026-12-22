// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.rdf4j.dataset.hosting;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Tests for {@link MarkerFile}: a lock only counts if the file it is on is still the one at the path. The
 * other owner acts at a fixed point, between opening the file and locking it.
 */
class MarkerFileTest {

  /** What another owner does to a marker file somebody has just opened. */
  enum Interference {
    REMOVED {
      @Override
      void run(final Path marker) throws IOException {
        Files.delete(marker);
      }
    },
    REPLACED {
      @Override
      void run(final Path marker) throws IOException {
        Files.delete(marker);
        Files.writeString(marker, "another owner's");
      }
    },
    DIRECTORY_REPLACED {
      @Override
      void run(final Path marker) throws IOException {
        Files.delete(marker);
        Files.delete(marker.getParent());
        Files.createDirectory(marker.getParent());
        Files.writeString(marker, "another owner's");
      }
    };

    abstract void run(Path marker) throws IOException;

    Runnable on(final Path marker) {
      return () -> {
        try {
          run(marker);
        } catch (final IOException e) {
          throw new UncheckedIOException(e);
        }
      };
    }
  }

  @TempDir
  Path tmp;
  private Path marker;

  @BeforeEach
  void setUp() throws IOException {
    marker = Files.createDirectory(tmp.resolve("dataset")).resolve(".marker");
  }

  @ParameterizedTest
  @EnumSource(Interference.class)
  @DisplayName("taking over fails if the file at the path is no longer the one that was opened")
  void takeOver_fileGoneBeforeTheLock_fails(final Interference interference) throws Exception {
    Files.createFile(marker);

    assertThatThrownBy(() -> MarkerFile.takeOver(marker, interference.on(marker)))
        .isInstanceOf(NoSuchFileException.class);

    assertOtherOwnersFileUntouched(interference);
  }

  @ParameterizedTest
  @EnumSource(Interference.class)
  @DisplayName("writing fails if the file at the path is no longer the one that was created")
  void write_fileGoneBeforeTheLock_fails(final Interference interference) throws Exception {
    assertThatThrownBy(() -> MarkerFile.write(marker, interference.on(marker))).isInstanceOf(NoSuchFileException.class);

    assertOtherOwnersFileUntouched(interference);
  }

  @ParameterizedTest
  @EnumSource(Interference.class)
  @DisplayName("a file that is gone is not reported as a marker nobody holds")
  void isHeld_fileGoneBeforeTheLock_fails(final Interference interference) throws Exception {
    Files.createFile(marker);

    assertThatThrownBy(() -> MarkerFile.isHeld(marker, interference.on(marker)))
        .isInstanceOf(NoSuchFileException.class);

    assertOtherOwnersFileUntouched(interference);
  }

  private void assertOtherOwnersFileUntouched(final Interference interference) throws IOException {
    if (interference == Interference.REMOVED) {
      assertThat(marker).doesNotExist();
    } else {
      assertThat(marker).hasContent("another owner's");
      assertThat(MarkerFile.isHeld(marker)).isFalse(); // nothing of the failed attempt is still held
    }
  }

  @Test
  @DisplayName("a held marker is held for another process too, also after it was looked at through a symbolic link")
  void isHeld_throughSymbolicLink_keepsTheLock() throws Exception {
    final Path alias = Files.createSymbolicLink(tmp.resolve("alias"), marker.getParent());
    try (MarkerFile held = MarkerFile.write(marker)) {
      assertThat(heldForAnotherProcess()).isTrue();

      assertThat(MarkerFile.isHeld(alias.resolve(".marker"))).isTrue();
      assertThat(MarkerFile.takeOver(alias.resolve(".marker"))).isEmpty();

      assertThat(heldForAnotherProcess()).isTrue();
    }
    assertThat(heldForAnotherProcess()).isFalse();
  }

  @Test
  @DisplayName("a marker taken over is held for another process, and gone once removed")
  void takeOver_abandonedMarker_isHeldUntilRemoved() throws Exception {
    Files.createFile(marker);

    final MarkerFile held = MarkerFile.takeOver(marker).orElseThrow();
    assertThat(heldForAnotherProcess()).isTrue();
    held.remove();

    try (Stream<Path> entries = Files.list(marker.getParent())) {
      assertThat(entries).isEmpty();
    }
  }

  private boolean heldForAnotherProcess() throws IOException, InterruptedException {
    final Process process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
        "-cp", System.getProperty("java.class.path"), Probe.class.getName(), marker.toString())
        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
        .redirectError(ProcessBuilder.Redirect.DISCARD)
        .start();
    assertThat(process.waitFor(30, TimeUnit.SECONDS)).isTrue();
    assertThat(process.exitValue()).isIn(Probe.HELD, Probe.FREE);
    return process.exitValue() == Probe.HELD;
  }

  /** Another process that looks at a marker file. */
  static final class Probe {

    static final int HELD = 10;
    static final int FREE = 11;

    public static void main(final String[] args) throws IOException {
      System.exit(MarkerFile.isHeld(Path.of(args[0])) ? HELD : FREE);
    }
  }
}
