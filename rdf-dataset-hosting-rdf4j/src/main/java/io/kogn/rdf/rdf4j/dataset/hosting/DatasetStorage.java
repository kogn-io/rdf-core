// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.rdf4j.dataset.hosting;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.eclipse.rdf4j.sail.SailLockedException;
import org.eclipse.rdf4j.sail.helpers.DirectoryLockManager;

import io.kogn.rdf.dataset.hosting.DatasetId;
import io.kogn.rdf.dataset.hosting.DatasetStoreLockedException;
import lombok.extern.slf4j.Slf4j;

/**
 * The on-disk side of a persistent {@link DatasetLifecycleRdf4j}: where a dataset's directory
 * lies under the storage root, which directories count as datasets, and the markers
 * around a creation and a delete that can both stop part-way.
 *
 * <p>Package-private so that a test can replace the directory walk of {@link #deleteDirectory}
 * and hand the replacement to {@link DatasetLifecycleRdf4j} through its package-private
 * constructor.</p>
 *
 * <h2>Layout</h2>
 *
 * <p>The opaque {@link DatasetId} value is never used as a path. It is Base64url-encoded into a
 * single directory segment, so values such as {@code "../etc"} cannot escape the storage root.
 * The segment is a file name, and the usual file systems limit one to {@value #MAX_SEGMENT_LENGTH}
 * bytes; that is what limits an id to {@value #MAX_ID_BYTES} bytes of UTF-8.
 * The storage root may hold directories this class did not create ({@code data}, {@code logs}).
 * A directory name counts as ours only if it decodes as canonical Base64url, as strictly valid
 * UTF-8 (malformed input is rejected, not replaced), to a value {@link DatasetId} accepts, and
 * encodes back to exactly that name. This is a plausibility test, not proof of origin: no marker
 * file identifies a directory as a dataset, so a foreign directory whose name happens to be a
 * validly encoded id (such as {@code Zm9v}, the encoding of {@code foo}) is taken for that
 * dataset.</p>
 *
 * <h2>What cannot be determined</h2>
 *
 * <p>Whether something exists has three answers: yes, no, and "cannot be told" (a directory above it
 * may not be searched, the disk fails). {@link Files#exists} and {@link Files#isDirectory} answer
 * {@code false} to the third, which would report stored data as deleted or leave it out of a listing.
 * Every existence check here therefore goes through {@link #attributesOf(Path)}, which fails with an
 * {@link UncheckedIOException} instead.</p>
 *
 * <h2>Deletion leftover</h2>
 *
 * <p>Neither creating a dataset nor removing its directory is one step, and either can stop in the
 * middle. What it leaves is a <em>deletion leftover</em>, never to be taken for a dataset. Two
 * marker files inside the directory record it; they live on disk because they must survive a process
 * restart and be seen by a second instance over the same root:</p>
 * <ul>
 *   <li>{@value #CREATION_MARKER_FILE_NAME} is written before the store writes anything and removed
 *       once the on-create hook has succeeded. Without it the creation fails.</li>
 *   <li>{@value #DELETION_MARKER_FILE_NAME} is written before the delete walk starts and removed as
 *       the last thing in the directory. Writing it is best-effort; if that fails too, an in-process
 *       set is the fallback for the rest of this process's life.</li>
 * </ul>
 *
 * <p>An empty directory, what a stop at the directory itself leaves, is a leftover as well; there is
 * nothing in it to clean up before a dataset can be created there.</p>
 *
 * <p>A creation still running in this instance is known to it and is no leftover. One running in
 * another instance looks like a leftover; {@link #deleteOrMarkDeletionLeftover(DatasetId)} asks for
 * RDF4J's own lock on the directory before it removes such a one. See "One instance per storage
 * location" at {@link DatasetLifecycleRdf4j} for what that does not cover.</p>
 */
@Slf4j
class DatasetStorage {

  /**
   * Name of the marker file that makes a dataset's directory a deletion leftover: written before the
   * delete walk starts, removed with the rest of the directory on success.
   * Part of the stored format: a directory carrying it is a deletion leftover, also for an
   * instance of an earlier version over the same root, so the name must not change.
   */
  static final String DELETION_MARKER_FILE_NAME = ".deleting";

  /**
   * Name of the marker file of a dataset that is not completely created. Part of the stored format: a
   * directory carrying it is a deletion leftover, so the name must not change.
   */
  static final String CREATION_MARKER_FILE_NAME = ".creating";

  /** Longest file name the usual file systems accept; a Base64url segment is ASCII, one byte per character. */
  private static final int MAX_SEGMENT_LENGTH = 255;

  /** Longest UTF-8 encoding of an id whose unpadded Base64url (four characters for three bytes) fits a segment. */
  static final int MAX_ID_BYTES = MAX_SEGMENT_LENGTH * 3 / 4;

  private final Path root;

  /**
   * Ids whose delete failed in this process, or is running without a marker on disk; kept beside the
   * on-disk marker so the leftover stays barred even if writing the marker failed; see the class
   * documentation.
   */
  private final Set<DatasetId> inProcessDeletionLeftovers = ConcurrentHashMap.newKeySet();

  /**
   * Ids this instance is creating right now; an id is in here for as long as its own creation marker
   * may exist. A listing holds the monitor of the set while it examines a directory.
   */
  private final Set<DatasetId> creating = Collections.synchronizedSet(new HashSet<>());

  /**
   * Creates the storage over {@code root}.
   *
   * @param root root directory under which the datasets live; must not be {@code null}
   * @throws NullPointerException if {@code root} is {@code null}
   */
  DatasetStorage(final Path root) {
    this.root = Objects.requireNonNull(root, "storageRoot is required for PERSISTENT").normalize();
  }

  /**
   * Maps an opaque dataset id to a single, traversal-safe directory under the storage root.
   *
   * @param id the dataset id
   * @return the dataset's directory, which need not exist
   * @throws IllegalArgumentException if the id is longer than {@value #MAX_ID_BYTES} bytes of UTF-8
   */
  File directoryOf(final DatasetId id) {
    final byte[] idBytes = id.value().getBytes(StandardCharsets.UTF_8); // lossless: DatasetId is well-formed
    if (idBytes.length > MAX_ID_BYTES) {
      throw new IllegalArgumentException("datasetId of " + idBytes.length + " bytes in UTF-8 is too long for a"
          + " persistent dataset; at most " + MAX_ID_BYTES + " bytes are supported");
    }
    final String segment = Base64.getUrlEncoder().withoutPadding().encodeToString(idBytes);
    final Path dir = root.resolve(segment).normalize();
    if (!dir.startsWith(root)) {
      // unreachable for a Base64url segment; defends the invariant if encoding changes
      throw new IllegalArgumentException("datasetId maps outside storage root: " + id.value());
    }
    return dir.toFile();
  }

  /**
   * Whether a dataset's directory exists, whatever it holds.
   *
   * @param id the dataset id
   * @return whether the directory exists
   * @throws UncheckedIOException if that cannot be determined
   */
  boolean hasDirectory(final DatasetId id) {
    return attributesOf(directoryOf(id).toPath()).isPresent();
  }

  /**
   * Whether {@code id} holds no dataset yet: absent, or readable and empty. A directory that
   * cannot be read is neither — it may well hold an intact dataset — so this fails instead of
   * answering "new", which would let a failed {@code init} roll back (delete) the dataset.
   *
   * @param id the dataset id
   * @return whether the directory is absent or empty
   * @throws UncheckedIOException if the directory cannot be read
   */
  boolean isNew(final DatasetId id) {
    final Path path = directoryOf(id).toPath();
    try (Stream<Path> entries = Files.list(path)) {
      return entries.findAny().isEmpty();
    } catch (final NoSuchFileException e) {
      return true;
    } catch (final IOException e) {
      throw new UncheckedIOException("cannot tell whether the dataset storage " + path + " is new", e);
    }
  }

  /**
   * The ids of the intact datasets under the storage root: of every directory that this class itself
   * would have produced for the id it decodes to, unless it is a deletion leftover or a dataset this
   * instance is still creating. A foreign directory such as {@code data} or {@code logs} is skipped.
   *
   * @return the ids found; never {@code null}
   * @throws UncheckedIOException if the storage root cannot be listed or an entry named like a
   *     dataset cannot be examined
   */
  Set<DatasetId> listDatasets() {
    // the markers first: content still there after they were found absent belongs to a dataset, while a
    // concurrent delete removes its marker only after the content
    return listDirectories(id -> !hasDeletionLeftover(id) && !isNew(id));
  }

  /**
   * The ids whose directory carries a marker or is empty, plus the ids whose delete failed in this process,
   * the fallback for a marker that could not be written.
   *
   * @return the ids carrying a deletion leftover; never {@code null}
   * @throws UncheckedIOException if the storage root cannot be listed or an entry named like a
   *     dataset cannot be examined
   */
  Set<DatasetId> listDeletionLeftovers() {
    final Set<DatasetId> result = new HashSet<>(inProcessDeletionLeftovers);
    result.addAll(listDirectories(id -> hasDeletionLeftover(id) || hasEmptyDirectory(id)));
    return result;
  }

  private Set<DatasetId> listDirectories(final Predicate<DatasetId> wanted) {
    if (attributesOf(root).isEmpty()) {
      return Set.of(); // nothing was ever created under it
    }
    try (Stream<Path> entries = Files.list(root)) {
      // the name is checked first: a foreign entry is not this class's business, readable or not
      return entries.map(p -> decodeSegment(p.getFileName().toString()))
          .filter(Objects::nonNull)
          .filter(id -> isDirectory(directoryOf(id).toPath()))
          .filter(id -> {
            synchronized (creating) { // so that no creation of this instance begins or ends in between
              return !creating.contains(id) && wanted.test(id);
            }
          })
          .collect(Collectors.toSet());
    } catch (final IOException e) {
      throw new UncheckedIOException("failed to list datasets under " + root, e);
    }
  }

  /**
   * Whether the directory of {@code id} exists and is empty: a leftover without a marker, which needs
   * no cleanup before a dataset is created there.
   *
   * @param id the dataset id
   * @return whether there is an empty directory
   * @throws UncheckedIOException if that cannot be determined
   */
  boolean hasEmptyDirectory(final DatasetId id) {
    return hasDirectory(id) && isNew(id);
  }

  /**
   * Whether {@code id} carries a deletion leftover that must be cleaned up before a dataset can be
   * created there: the on-disk markers are authoritative, the in-process set is consulted too as the
   * fallback for when writing the deletion marker failed.
   *
   * @param id the dataset id
   * @return whether the id carries a deletion leftover
   * @throws UncheckedIOException if a marker's presence cannot be determined
   */
  boolean hasDeletionLeftover(final DatasetId id) {
    if (inProcessDeletionLeftovers.contains(id)) {
      return true;
    }
    final Path dir = directoryOf(id).toPath();
    return attributesOf(dir.resolve(CREATION_MARKER_FILE_NAME)).isPresent()
        || attributesOf(dir.resolve(DELETION_MARKER_FILE_NAME)).isPresent();
  }

  /**
   * Prepares the directory of a dataset about to be created: makes it if need be and writes the
   * {@value #CREATION_MARKER_FILE_NAME} marker into it.
   *
   * <p>A failure removes nothing: a directory made here stays behind empty, a leftover the next creation
   * uses as it is, and what else is in the way may be a link to a dataset whose target is missing right
   * now.</p>
   *
   * @param id the dataset id
   * @throws UncheckedIOException if the directory or the marker cannot be written; the creation must
   *     not go on then
   */
  void beginCreation(final DatasetId id) {
    final Path dir = directoryOf(id).toPath();
    creating.add(id);
    try {
      Files.createDirectories(dir);
      Files.createFile(dir.resolve(CREATION_MARKER_FILE_NAME));
    } catch (final IOException e) {
      creating.remove(id);
      throw new UncheckedIOException("cannot create the dataset storage " + dir, e);
    }
  }

  /**
   * Declares a creation complete by removing its marker.
   *
   * @param id the dataset id
   * @throws UncheckedIOException if the marker cannot be removed; the dataset must not be handed out
   *     then, since the next start would discard it
   */
  void finishCreation(final DatasetId id) {
    final Path dir = directoryOf(id).toPath();
    delete(dir.resolve(CREATION_MARKER_FILE_NAME));
    // a power failure must not bring the marker back into a dataset that is in use
    try (FileChannel channel = FileChannel.open(dir, StandardOpenOption.READ)) {
      channel.force(true);
    } catch (final IOException e) {
      log.debug("Could not force the directory {} to disk", dir, e); // not every platform can do this
    }
    creating.remove(id);
  }

  /**
   * Withdraws from a creation whose store was reported as locked, if another owner does hold it: removes
   * the marker, which would make the next start discard the owner's dataset, and nothing else.
   *
   * <p>RDF4J also reports a store as locked when it could not make the lock file. Without an owner the
   * marker stays, since what is there is a leftover of this creation; the caller has to roll it back.</p>
   *
   * @param id the dataset id
   * @return whether another owner holds the store; if not, nothing was done and the creation is still
   *     under way
   * @throws UndeterminableLockException if that cannot be determined; the marker stays
   * @throws UncheckedIOException if the marker cannot be removed
   */
  boolean abandonCreation(final DatasetId id) {
    final Path dir = directoryOf(id).toPath();
    boolean underWay = false;
    try {
      if (!isStoreHeld(dir)) {
        underWay = true;
        return false;
      }
      delete(dir.resolve(CREATION_MARKER_FILE_NAME));
      return true;
    } finally {
      if (!underWay) {
        creating.remove(id);
      }
    }
  }

  /**
   * Deletes a dataset's directory, marking the id as carrying a deletion leftover on any failure,
   * regardless of how far the walk got: the directory must not be taken for an intact dataset.
   *
   * <p>The failure is logged at {@code ERROR} because rethrowing alone is not enough to make it
   * findable in operation — a caller that swallows the exception would otherwise leave no trace
   * that a dataset is now in a broken intermediate state.</p>
   *
   * <p>A creation that another owner of the storage is still working on, as told by the lock it holds
   * on the store, is refused: nothing is removed or marked. The same goes for one whose lock cannot be
   * examined.</p>
   *
   * @param id the dataset id
   * @throws DatasetStoreLockedException if another owner of the storage is creating the dataset
   * @throws UndeterminableLockException if it cannot be determined whether one is
   * @throws RuntimeException the failure of the walk, after the id has been marked; an {@link Error} is
   *     passed on in the same way
   */
  void deleteOrMarkDeletionLeftover(final DatasetId id) {
    final Path dir = directoryOf(id).toPath();
    try {
      if (isDirectory(dir)) {
        requireNotBeingCreatedElsewhere(id, dir);
        // written before the walk starts (not inside deleteDirectory, which a test replaces
        // wholesale) so the mark is unconditional; the walk removes it again along with the
        // rest of the directory on success.
        writeDeletionMarker(id, dir);
      }
      deleteDirectory(id);
    } catch (final DatasetStoreLockedException | UndeterminableLockException e) {
      throw e; // not a failed delete: the dataset is, or may be, another owner's
    } catch (final RuntimeException | Error e) {
      inProcessDeletionLeftovers.add(id);
      log.error("Deleting the storage of dataset {} failed; the identifier is marked as carrying a deletion leftover,"
          + " regardless of how far the on-disk teardown got. It cannot be acquired until the leftover is"
          + " gone — the next acquire() or clearDeletionLeftover() retries the cleanup and fails if it"
          + " cannot complete it.", id.value(), e);
      throw e;
    } finally {
      creating.remove(id); // the rollback of a creation ends here, whatever is left
    }
    inProcessDeletionLeftovers.remove(id);
  }

  /**
   * Refuses a directory with a creation marker whose store is locked. RDF4J holds that lock from
   * opening the store to shutting it down, the on-create hook included. The lock of a dead process
   * does not count: RDF4J removes it when asked, and where it cannot, the delete goes on and reports
   * what stands in its way.
   */
  private void requireNotBeingCreatedElsewhere(final DatasetId id, final Path dir) {
    if (creating.contains(id) || attributesOf(dir.resolve(CREATION_MARKER_FILE_NAME)).isEmpty()) {
      return;
    }
    try (StoreDirectoryClaim claim = StoreDirectoryClaim.of(dir)) {
      final DirectoryLockManager storeLock = new DirectoryLockManager(dir.toFile());
      if (!storeLock.isLocked()) {
        return; // asking for the lock would write into the directory, which may be impossible
      }
      try {
        storeLock.lockOrFail().release();
      } catch (final SailLockedException e) {
        if (isStoreLockHeld(dir)) {
          throw e;
        }
        // else a dead process's lock RDF4J could not remove; it reports that as a locked store as well
      }
    } catch (final SailLockedException e) {
      throw new DatasetStoreLockedException("dataset '" + id.value() + "' is being created by another owner of"
          + " the storage (another lifecycle over the same storage root, in this or another process)", e);
    } catch (final NoSuchFileException e) {
      return; // the directory is gone, and any store in it
    } catch (final IOException e) {
      throw new UndeterminableLockException("cannot tell whether the store in " + dir + " is in use", e);
    }
  }

  /** Whether another store, in this process or another one, holds the directory {@code dir}. */
  private static boolean isStoreHeld(final Path dir) {
    try (StoreDirectoryClaim claim = StoreDirectoryClaim.of(dir)) {
      return isStoreLockHeld(dir);
    } catch (final SailLockedException e) {
      return true; // held in this process
    } catch (final NoSuchFileException e) {
      return false; // the directory is gone, and any store in it
    } catch (final IOException e) {
      throw new UndeterminableLockException("cannot tell whether the store in " + dir + " is in use", e);
    }
  }

  /**
   * Whether a living process holds RDF4J's lock on the store in {@code dir}: the operating-system lock on
   * the file {@code lock/locked}. Only reads, so that it can tell where the lock cannot be written. To be
   * called under the {@link StoreDirectoryClaim} on {@code dir}, since closing the file would release a
   * lock this process holds on it.
   */
  private static boolean isStoreLockHeld(final Path dir) {
    try (FileChannel channel = FileChannel.open(dir.resolve("lock").resolve("locked"), StandardOpenOption.READ);
        FileLock lock = channel.tryLock(0, Long.MAX_VALUE, true)) {
      return lock == null;
    } catch (final OverlappingFileLockException e) {
      return true; // held in this process
    } catch (final NoSuchFileException e) {
      return false; // no file, no lock on it: RDF4J could not make it, or removed it but not its directory
    } catch (final IOException e) {
      throw new UndeterminableLockException("cannot tell whether the store in " + dir + " is in use", e);
    }
  }

  /** It is unknown whether another owner of the storage holds a store open; nothing was removed or marked. */
  static final class UndeterminableLockException extends UncheckedIOException {

    private static final long serialVersionUID = 1L;

    UndeterminableLockException(final String message, final IOException cause) {
      super(message, cause);
    }
  }

  /**
   * Removes a dataset's directory with everything in it.
   *
   * <p>Package-private (not {@code private}) so that a test can replace it to force a
   * deterministic on-disk teardown failure.</p>
   *
   * <p>The markers go last, right before the directory itself, so that at every point a stop leaves
   * either a marked directory or an empty one.</p>
   *
   * @param id the dataset id
   * @throws UncheckedIOException if a path cannot be deleted, or if it cannot be determined whether
   *     the directory exists
   */
  void deleteDirectory(final DatasetId id) {
    final Path dir = directoryOf(id).toPath();
    if (!hasDirectory(id)) {
      return;
    }
    final List<Path> last = List.of(dir.resolve(CREATION_MARKER_FILE_NAME), dir.resolve(DELETION_MARKER_FILE_NAME),
        dir);
    try (Stream<Path> walk = Files.walk(dir)) {
      walk.sorted(Comparator.<Path>comparingInt(last::indexOf).thenComparing(Comparator.reverseOrder()))
          .forEach(DatasetStorage::delete); // indexOf is -1 for everything else, which so goes first
    } catch (final IOException e) {
      throw new UncheckedIOException("failed to delete storage for " + id.value(), e);
    }
  }

  private static void delete(final Path path) {
    try {
      Files.delete(path);
    } catch (final IOException e) {
      throw new UncheckedIOException("failed to delete " + path, e);
    }
  }

  /**
   * Writes the {@value #DELETION_MARKER_FILE_NAME} marker inside {@code dir}, ignoring it if
   * already present (a retry of an earlier failed attempt).
   *
   * <p>Best-effort: if writing it fails — most likely for the same reason the walk that is about
   * to run will also fail, e.g. a permission problem in the directory — the in-process set
   * remains as the fallback.</p>
   */
  private void writeDeletionMarker(final DatasetId id, final Path dir) {
    try {
      Files.createFile(dir.resolve(DELETION_MARKER_FILE_NAME));
    } catch (final FileAlreadyExistsException e) {
      // already marked by an earlier failed attempt — fine, this is a retry.
    } catch (final IOException e) {
      inProcessDeletionLeftovers.add(id); // now, not only once the walk has failed: a listing may come first
      log.warn("Could not write the deletion marker for dataset {}; falling back to in-process tracking, which"
          + " does not survive a process restart.", id.value(), e);
    }
  }

  private static boolean isDirectory(final Path path) {
    return attributesOf(path).filter(BasicFileAttributes::isDirectory).isPresent();
  }

  /**
   * The attributes of {@code path}, or empty if nothing exists there; the one existence check of this
   * class, see "What cannot be determined" in the class documentation.
   *
   * @throws UncheckedIOException if it cannot be determined whether {@code path} exists
   */
  private static Optional<BasicFileAttributes> attributesOf(final Path path) {
    try {
      return Optional.of(Files.readAttributes(path, BasicFileAttributes.class));
    } catch (final NoSuchFileException e) {
      return Optional.empty();
    } catch (final IOException e) {
      throw new UncheckedIOException("cannot tell whether " + path + " exists", e);
    }
  }

  /**
   * Recognises a directory name this class produced; anything else is a foreign directory and
   * yields {@code null}.
   */
  private DatasetId decodeSegment(final String segment) {
    try {
      final byte[] decoded = Base64.getUrlDecoder().decode(segment);
      final String value = StandardCharsets.UTF_8.newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(ByteBuffer.wrap(decoded))
          .toString();
      final DatasetId id = new DatasetId(value);
      if (!directoryOf(id).getName().equals(segment)) {
        return null; // not the encoding directoryOf produces — foreign directory, skip
      }
      return id;
    } catch (final IllegalArgumentException | CharacterCodingException e) {
      return null; // foreign directory not produced by this class — skip
    }
  }
}
