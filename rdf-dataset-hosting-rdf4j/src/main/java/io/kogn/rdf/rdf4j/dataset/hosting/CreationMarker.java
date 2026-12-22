// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.rdf4j.dataset.hosting;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;

/**
 * The marker file of a dataset directory whose creation has not finished, held by whoever is working
 * on it.
 *
 * <p>The file outlives a killed process, which is its purpose, so its presence alone does not tell a
 * creation that was interrupted from one still running elsewhere. The operating-system lock on it
 * does: the creator holds it until the creation is finished or undone, and the operating system
 * releases it when the process dies. Whoever clears an interrupted creation away takes the same lock
 * first, so the two cannot get in each other's way.</p>
 *
 * <p>On POSIX systems a process loses its lock on a file as soon as it closes <em>any</em> channel to
 * it. The markers held in this process are therefore kept in a set that is consulted before a
 * marker file is opened; every method that opens one runs under the monitor of this class.</p>
 */
final class CreationMarker implements AutoCloseable {

  /** The marker files held in this process; guarded by the monitor of this class. */
  private static final Set<Path> HELD_IN_THIS_PROCESS = new HashSet<>();

  private final Path file;
  private final FileChannel channel;

  private CreationMarker(final Path file, final FileChannel channel) {
    this.file = file;
    this.channel = channel;
  }

  /**
   * Writes a new marker file to disk and holds it; leaves no file behind if it fails.
   *
   * @param marker the marker file; must not exist
   * @return the marker, held by the caller until it is closed
   * @throws java.nio.file.FileAlreadyExistsException if the file exists
   * @throws NoSuchFileException if the directory does not exist, or if another owner cleared the
   *     marker away before it could be locked
   * @throws IOException if the file cannot be written or locked
   */
  static synchronized CreationMarker write(final Path marker) throws IOException {
    final Path file = keyOf(marker);
    final FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
    try {
      // waits instead of trying: another process that looks at the marker locks it for a moment
      channel.lock();
      if (!Files.exists(file)) {
        throw new NoSuchFileException(file.toString(), null, "cleared away by another owner of the storage");
      }
      channel.force(true);
    } catch (final NoSuchFileException e) {
      closeAfter(e, channel);
      throw e;
    } catch (final IOException | RuntimeException e) {
      try {
        Files.deleteIfExists(file);
      } catch (final IOException undoFailure) {
        e.addSuppressed(undoFailure);
      }
      closeAfter(e, channel);
      throw e;
    }
    HELD_IN_THIS_PROCESS.add(file);
    return new CreationMarker(file, channel);
  }

  /**
   * Holds an existing marker file, to clear away what an interrupted creation left.
   *
   * @param marker the marker file
   * @return the marker, held by the caller until it is closed; empty if somebody else holds it
   * @throws NoSuchFileException if there is no such file
   * @throws IOException if the file cannot be opened or locked
   */
  static synchronized Optional<CreationMarker> takeOver(final Path marker) throws IOException {
    final Path file = keyOf(marker);
    if (HELD_IN_THIS_PROCESS.contains(file)) {
      return Optional.empty();
    }
    final FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE);
    try {
      final FileLock lock = channel.tryLock();
      if (lock == null) {
        channel.close();
        return Optional.empty();
      }
    } catch (final OverlappingFileLockException e) {
      channel.close();
      return Optional.empty();
    } catch (final IOException e) {
      closeAfter(e, channel);
      throw e;
    }
    HELD_IN_THIS_PROCESS.add(file);
    return Optional.of(new CreationMarker(file, channel));
  }

  /**
   * Whether somebody holds an existing marker file, in this process or another one.
   *
   * @param marker the marker file
   * @return whether the marker is held
   * @throws NoSuchFileException if there is no such file
   * @throws IOException if the file cannot be opened or its lock cannot be examined
   */
  static synchronized boolean isHeld(final Path marker) throws IOException {
    final Path file = keyOf(marker);
    if (HELD_IN_THIS_PROCESS.contains(file)) {
      return true;
    }
    try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
      return channel.tryLock(0, Long.MAX_VALUE, true) == null;
    } catch (final OverlappingFileLockException e) {
      return true;
    }
  }

  /**
   * Deletes the marker file and lets go of it, in this order, so that nobody finds the file unheld.
   *
   * @throws IOException if the file cannot be deleted; it is then still held
   */
  void remove() throws IOException {
    Files.deleteIfExists(file);
    close();
  }

  /**
   * Lets go of the marker; a file that is still there then stands for an interrupted creation. Has no
   * effect on a marker that is not held any more.
   *
   * @throws IOException if closing the file fails; it is no longer held even so
   */
  @Override
  public void close() throws IOException {
    synchronized (CreationMarker.class) {
      if (channel.isOpen()) {
        HELD_IN_THIS_PROCESS.remove(file);
        channel.close();
      }
    }
  }

  private static Path keyOf(final Path marker) {
    return marker.toAbsolutePath().normalize();
  }

  private static void closeAfter(final Exception failure, final FileChannel channel) {
    try {
      channel.close();
    } catch (final IOException e) {
      failure.addSuppressed(e);
    }
  }
}
