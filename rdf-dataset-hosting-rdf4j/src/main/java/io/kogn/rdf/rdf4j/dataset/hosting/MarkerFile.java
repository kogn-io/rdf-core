// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.rdf4j.dataset.hosting;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * A marker file in a dataset's directory, held by whoever is working on that directory: creating the
 * dataset, deleting it, or clearing away what an interrupted attempt at either left.
 *
 * <p>The file outlives a killed process, which is its purpose, so its presence alone does not tell work
 * that was interrupted from work still running elsewhere. The operating-system lock on it does: the
 * owner holds it until the work is finished, and the operating system releases it when the process
 * dies. Whoever clears a leftover away takes the same lock first.</p>
 *
 * <p><strong>A lock counts only if the file it is on is still the one at the path.</strong> Whoever
 * finishes removes the file, and somebody who opened it just before gets the lock on a file that no longer
 * stands for anything, while a finished dataset or another owner's new marker is at the path. So the holder
 * of a fresh lock writes a random token through the locked channel and reads it back through the path. A
 * file is only ever removed by its holder, so what was the right file once stays it while it is held.</p>
 *
 * <p>On POSIX systems a process loses its lock on a file as soon as it closes <em>any</em> channel to
 * it. The channel the token is read back through therefore stays open as long as the lock, and the markers
 * held in this process are kept in a set, under their real path, that is consulted before a marker file is
 * opened; every method that opens one runs under the monitor of this class.</p>
 */
final class MarkerFile implements AutoCloseable {

  /** The marker files held in this process; guarded by the monitor of this class. */
  private static final Set<Path> HELD_IN_THIS_PROCESS = new HashSet<>();

  private static final String REPLACED = "removed or replaced by another owner of the storage";

  private static final Runnable NOTHING = () -> {
  };

  /**
   * The byte that is locked, behind the token: where locks are mandatory (Windows), a locked byte
   * cannot be read through another channel.
   */
  private static final long LOCK_POSITION = 1024;

  private final Path file;
  private final FileChannel channel;
  private final FileChannel readBack;

  private MarkerFile(final Path file, final FileChannel channel, final FileChannel readBack) {
    this.file = file;
    this.channel = channel;
    this.readBack = readBack;
  }

  /**
   * Writes a new marker file to disk and holds it. If this fails, the file is removed only if it is
   * certain that it is the one written here.
   *
   * @param marker the marker file; must not exist
   * @return the marker, held by the caller until it is closed
   * @throws java.nio.file.FileAlreadyExistsException if the file exists
   * @throws NoSuchFileException if the directory does not exist, or if another owner cleared the
   *     marker away, or put its own in the place, before it could be locked
   * @throws IOException if the file cannot be written or locked
   */
  static MarkerFile write(final Path marker) throws IOException {
    return write(marker, NOTHING);
  }

  /** As {@link #write(Path)}; a test uses {@code beforeLock} to act between creating and locking the file. */
  static synchronized MarkerFile write(final Path marker, final Runnable beforeLock) throws IOException {
    final Path file = keyOf(marker);
    final FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
    try {
      beforeLock.run();
      // waits instead of trying: another process that looks at the marker locks it for a moment
      channel.lock(LOCK_POSITION, 1, false);
      return hold(file, channel);
    } catch (final IOException | RuntimeException e) {
      closeAfter(e, channel);
      throw e;
    }
  }

  /**
   * Holds an existing marker file, to clear away what an interrupted creation left.
   *
   * @param marker the marker file
   * @return the marker, held by the caller until it is closed; empty if somebody else holds it
   * @throws NoSuchFileException if there is no such file, or if it was removed or replaced before it
   *     could be locked
   * @throws IOException if the file cannot be opened or locked
   */
  static Optional<MarkerFile> takeOver(final Path marker) throws IOException {
    return takeOver(marker, NOTHING);
  }

  /** As {@link #takeOver(Path)}; a test uses {@code beforeLock} to act between opening and locking the file. */
  static synchronized Optional<MarkerFile> takeOver(final Path marker, final Runnable beforeLock) throws IOException {
    final Path file = keyOf(marker);
    if (HELD_IN_THIS_PROCESS.contains(file)) {
      return Optional.empty();
    }
    final FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE);
    try {
      beforeLock.run();
      final FileLock lock = channel.tryLock(LOCK_POSITION, 1, false);
      if (lock == null) {
        channel.close();
        return Optional.empty();
      }
      return Optional.of(hold(file, channel));
    } catch (final OverlappingFileLockException e) {
      channel.close();
      return Optional.empty();
    } catch (final IOException | RuntimeException e) {
      closeAfter(e, channel);
      throw e;
    }
  }

  /**
   * Makes a marker of the channel just locked, once it is proven to be the file at the path.
   *
   * @throws NoSuchFileException if there is no file at the path any more, or another one
   */
  private static MarkerFile hold(final Path file, final FileChannel locked) throws IOException {
    final byte[] token = UUID.randomUUID().toString().getBytes(StandardCharsets.US_ASCII);
    locked.truncate(0);
    locked.write(ByteBuffer.wrap(token), 0);
    final FileChannel readBack = FileChannel.open(file, StandardOpenOption.READ);
    try {
      if (!Arrays.equals(token, contentOf(readBack))) {
        throw new NoSuchFileException(file.toString(), null, REPLACED);
      }
    } catch (final IOException | RuntimeException e) {
      closeAfter(e, readBack);
      throw e;
    }
    final MarkerFile marker = new MarkerFile(file, locked, readBack);
    HELD_IN_THIS_PROCESS.add(file);
    try {
      locked.force(true);
    } catch (final IOException e) {
      try (marker) {
        marker.remove();
      } catch (final IOException undoFailure) {
        e.addSuppressed(undoFailure);
      }
      throw e;
    }
    return marker;
  }

  /**
   * Whether somebody holds an existing marker file, in this process or another one.
   *
   * @param marker the marker file
   * @return whether the marker is held
   * @throws NoSuchFileException if there is no such file, or if it was removed or replaced meanwhile
   * @throws IOException if the file cannot be opened or its lock cannot be examined
   */
  static boolean isHeld(final Path marker) throws IOException {
    return isHeld(marker, NOTHING);
  }

  /** As {@link #isHeld(Path)}; a test uses {@code beforeLock} to act between opening and locking the file. */
  static synchronized boolean isHeld(final Path marker, final Runnable beforeLock) throws IOException {
    final Path file = keyOf(marker);
    if (HELD_IN_THIS_PROCESS.contains(file)) {
      return true;
    }
    try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
      beforeLock.run();
      if (channel.tryLock(LOCK_POSITION, 1, true) == null) {
        return true;
      }
      // not held, which only means something if this still is the file at the path
      try (FileChannel readBack = FileChannel.open(file, StandardOpenOption.READ)) {
        if (!Arrays.equals(contentOf(channel), contentOf(readBack))) {
          throw new NoSuchFileException(file.toString(), null, REPLACED);
        }
      }
      return false;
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
    synchronized (MarkerFile.class) {
      if (channel.isOpen()) {
        HELD_IN_THIS_PROCESS.remove(file);
        try (readBack) {
          channel.close();
        }
      }
    }
  }

  /**
   * The one name of a marker file, whatever symbolic links lead to its directory.
   *
   * @throws NoSuchFileException if the directory does not exist
   */
  private static Path keyOf(final Path marker) throws IOException {
    return marker.toAbsolutePath().getParent().toRealPath().resolve(marker.getFileName());
  }

  /** What is in the file in front of {@link #LOCK_POSITION}; the position of the channel stays as it is. */
  private static byte[] contentOf(final FileChannel channel) throws IOException {
    final ByteBuffer content = ByteBuffer.allocate((int) LOCK_POSITION);
    int read = 0;
    while (read >= 0 && content.hasRemaining()) {
      read = channel.read(content, content.position());
    }
    return Arrays.copyOf(content.array(), content.position());
  }

  private static void closeAfter(final Exception failure, final FileChannel channel) {
    try {
      channel.close();
    } catch (final IOException e) {
      failure.addSuppressed(e);
    }
  }
}
