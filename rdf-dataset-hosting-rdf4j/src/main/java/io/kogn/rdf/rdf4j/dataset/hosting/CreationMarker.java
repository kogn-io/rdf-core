// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.rdf4j.dataset.hosting;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * The marker file of a dataset directory whose creation has not finished, held by whoever is creating
 * the dataset or clearing an interrupted creation away.
 *
 * <p>The file outlives a killed process, which is its purpose. The operating-system lock on it does not,
 * and so tells an interrupted creation from one still running.</p>
 *
 * <p>The creator writes a random token into the file. Whoever takes a marker over compares what the
 * file it locked holds with what is at the path: the creator may have finished and removed the file after it
 * was opened, and a lock on a removed file says nothing about the dataset that is there now. Taking over
 * writes nothing, so that a leftover can be cleared away when the disk is full.</p>
 *
 * <p>On POSIX systems a process loses its lock on a file as soon as it closes <em>any</em> channel to
 * it. A second channel to a held file therefore stays open as long as the lock, and the markers held in
 * this process are kept in a set, under their real path, that is consulted before a file is opened.</p>
 */
final class CreationMarker implements AutoCloseable {

  /** The marker files held in this process; guarded by the monitor of this class. */
  private static final Set<Path> HELD_IN_THIS_PROCESS = new HashSet<>();

  /** The byte that is locked, behind the token: a locked byte may not be readable through another channel. */
  private static final int LOCK_POSITION = 1024;

  private static final String REPLACED = "removed or replaced by another owner of the storage";

  private final Path file;
  private final FileChannel channel;
  private FileChannel atPath;

  private CreationMarker(final Path file, final FileChannel channel, final FileChannel atPath) {
    this.file = file;
    this.channel = channel;
    this.atPath = atPath;
    HELD_IN_THIS_PROCESS.add(file);
  }

  /**
   * Creates the marker file and holds it. It stays blank until {@link #confirm()}.
   *
   * @param marker the marker file; must not exist
   * @return the marker, held until it is closed
   * @throws FileAlreadyExistsException if the file exists, or if another owner locked it first
   * @throws IOException if the file cannot be created or locked
   */
  static synchronized CreationMarker create(final Path marker) throws IOException {
    final Path file = keyOf(marker);
    final FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.READ,
        StandardOpenOption.WRITE);
    if (!locks(channel)) {
      throw new FileAlreadyExistsException(file.toString(), null, "locked by another owner of the storage");
    }
    return new CreationMarker(file, channel, null);
  }

  /**
   * Holds an existing marker file, without writing to it.
   *
   * @param marker the marker file
   * @return the marker, held until it is closed; empty if somebody else holds it
   * @throws NoSuchFileException if there is no such file, or if it was removed or replaced before it
   *     could be locked
   * @throws IOException if the file cannot be opened or locked
   */
  static Optional<CreationMarker> takeOver(final Path marker) throws IOException {
    return takeOver(marker, () -> {
    });
  }

  /** As {@link #takeOver(Path)}; a test uses {@code beforeLock} to act between opening and locking the file. */
  static synchronized Optional<CreationMarker> takeOver(final Path marker, final Runnable beforeLock)
      throws IOException {
    final Path file = keyOf(marker);
    if (HELD_IN_THIS_PROCESS.contains(file)) {
      return Optional.empty();
    }
    final FileChannel channel = FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE);
    beforeLock.run();
    if (!locks(channel)) {
      return Optional.empty();
    }
    try {
      return Optional.of(new CreationMarker(file, channel, sameAtPath(file, channel)));
    } catch (final IOException e) {
      channel.close();
      throw e;
    }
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
      return channel.tryLock(LOCK_POSITION, 1, true) == null;
    } catch (final OverlappingFileLockException e) {
      return true;
    }
  }

  /**
   * Writes the token to disk: from here on the marker stands for a creation that has begun.
   *
   * @throws NoSuchFileException if another owner removed or replaced the file before it was locked
   * @throws IOException if the token cannot be written
   */
  void confirm() throws IOException {
    channel.write(StandardCharsets.US_ASCII.encode(UUID.randomUUID().toString()), 0);
    channel.force(true);
    atPath = sameAtPath(file, channel);
  }

  /**
   * Whether the creation never got as far as {@link #confirm()}, so that nothing in the directory is its.
   *
   * @return whether the file is empty
   * @throws IOException if the file cannot be read
   */
  boolean isBlank() throws IOException {
    return channel.size() == 0;
  }

  /**
   * Deletes the marker file and lets go of it.
   *
   * @throws IOException if the file cannot be deleted; it is then still held
   */
  void remove() throws IOException {
    synchronized (CreationMarker.class) {
      Files.deleteIfExists(file);
      close();
    }
  }

  /**
   * Lets go of the marker; a file that is still there then stands for an interrupted creation.
   *
   * @throws IOException if closing the file fails; it is no longer held even so
   */
  @Override
  public void close() throws IOException {
    synchronized (CreationMarker.class) {
      if (channel.isOpen()) {
        HELD_IN_THIS_PROCESS.remove(file);
        try (FileChannel second = atPath) {
          channel.close();
        }
      }
    }
  }

  /** The one name of a marker file, whatever symbolic links lead to its directory. */
  private static Path keyOf(final Path marker) throws IOException {
    return marker.toAbsolutePath().getParent().toRealPath().resolve(marker.getFileName());
  }

  /** Locks the file, or closes the channel if that fails or somebody else has locked it. */
  private static boolean locks(final FileChannel channel) throws IOException {
    FileLock lock = null;
    try {
      lock = channel.tryLock(LOCK_POSITION, 1, false);
    } catch (final OverlappingFileLockException e) {
      return false;
    } finally {
      if (lock == null) {
        channel.close();
      }
    }
    return lock != null;
  }

  /** Opens the file at the path a second time, provided it is the one that was locked. */
  private static FileChannel sameAtPath(final Path file, final FileChannel locked) throws IOException {
    final FileChannel atPath = FileChannel.open(file, StandardOpenOption.READ);
    if (!tokenIn(locked).equals(tokenIn(atPath))) {
      atPath.close();
      throw new NoSuchFileException(file.toString(), null, REPLACED);
    }
    return atPath;
  }

  private static ByteBuffer tokenIn(final FileChannel channel) throws IOException {
    final ByteBuffer token = ByteBuffer.allocate(LOCK_POSITION);
    channel.read(token, 0);
    return token.flip();
  }
}
