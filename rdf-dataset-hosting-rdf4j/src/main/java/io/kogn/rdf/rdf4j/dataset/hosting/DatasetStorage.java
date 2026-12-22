// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.rdf4j.dataset.hosting;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Base64;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import io.kogn.rdf.dataset.hosting.DatasetId;
import io.kogn.rdf.dataset.hosting.DatasetStoreLockedException;
import lombok.extern.slf4j.Slf4j;

/**
 * The on-disk side of a persistent {@link DatasetLifecycleRdf4j}: where a dataset's directory
 * lies under the storage root, which directories count as datasets, and the marker
 * protocol around a creation and a delete that can both stop part-way.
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
 * bytes; that is what limits an id to {@value #MAX_ID_BYTES} bytes of UTF-8. The marker files lie
 * inside the directory and take nothing off that.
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
 * middle: a file cannot be deleted, the process is killed. What it leaves must not be taken for an
 * intact dataset; it is a <em>deletion leftover</em>, something that is only good for being deleted.
 * Two marker files inside the directory record it, on disk because it must survive a process restart
 * and be seen by a second instance over the same root:</p>
 * <ul>
 *   <li>{@value #CREATION_MARKER_FILE_NAME} is written before anything else goes into the directory
 *       and removed once the dataset is complete, the on-create hook included. It is locked for as
 *       long as the creation is running, which tells an interrupted creation from one another owner
 *       is still working on; see {@link CreationMarker}.</li>
 *   <li>{@value #DELETION_MARKER_FILE_NAME} is written before the delete walk starts and is the last
 *       thing the walk removes from the directory. Writing it is best-effort; if that fails too, an
 *       in-process set is the fallback for the rest of this process's life.</li>
 * </ul>
 *
 * <p>An <em>empty</em> directory is what remains when either is stopped at the one step the markers
 * cannot cover, making or removing the directory itself. It counts as a leftover in
 * {@link #listDeletionLeftovers()}, but there is nothing in it to clean up before a dataset can be
 * created there.</p>
 *
 * <p>A directory that holds something and carries no marker is an intact dataset.</p>
 *
 * <p>The markers are forced to disk; a dataset's own files are the store's business and as durable
 * as the store makes them.</p>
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
   * Name of the marker file of a dataset that is still being created. Part of the stored format: a
   * directory carrying it unlocked is a deletion leftover, so the name must not change.
   */
  static final String CREATION_MARKER_FILE_NAME = ".creating";

  /** What a dataset's directory holds. */
  enum DirectoryState {

    /** There is no directory. */
    ABSENT,

    /** The directory is empty: the trace of a delete, or of a creation, stopped at the directory itself. */
    EMPTY,

    /** An intact dataset. */
    INTACT,

    /** A dataset that another owner of the storage, or another thread, is creating right now. */
    BEING_CREATED,

    /** What an interrupted creation or an unfinished delete left; never to be taken for a dataset. */
    LEFTOVER
  }

  /** Longest file name the usual file systems accept; a Base64url segment is ASCII, one byte per character. */
  private static final int MAX_SEGMENT_LENGTH = 255;

  /** Longest UTF-8 encoding of an id whose unpadded Base64url (four characters for three bytes) fits a segment. */
  static final int MAX_ID_BYTES = MAX_SEGMENT_LENGTH * 3 / 4;

  private final Path root;

  /**
   * Ids whose delete failed in this process, kept beside the on-disk marker so the leftover
   * stays barred even if writing the marker failed; see the class documentation.
   */
  private final Set<DatasetId> inProcessDeletionLeftovers = ConcurrentHashMap.newKeySet();

  /** The creation markers this instance holds, of a running creation or of a leftover being cleared away. */
  private final Map<DatasetId, CreationMarker> heldCreationMarkers = new ConcurrentHashMap<>();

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
   * What the directory of {@code id} holds.
   *
   * @param id the dataset id
   * @return the state of the directory; never {@code null}
   * @throws UncheckedIOException if it cannot be determined, or if there is something other than a
   *     directory; an unreadable directory may well hold an intact dataset, so it is never guessed to
   *     be anything else
   */
  DirectoryState stateOf(final DatasetId id) {
    final Path dir = directoryOf(id).toPath();
    final Optional<BasicFileAttributes> attributes = attributesOf(dir);
    if (attributes.isEmpty()) {
      inProcessDeletionLeftovers.remove(id); // gone by other means; must not bar a dataset created there later
      return DirectoryState.ABSENT;
    }
    if (!attributes.get().isDirectory()) {
      throw new UncheckedIOException("the dataset storage " + dir + " is not a directory",
          new NotDirectoryException(dir.toString()));
    }
    // Looked at before the markers: the creation marker is the first thing in the directory, so if
    // something is there now and no marker below, the creation has finished.
    final boolean empty;
    try {
      empty = isEmpty(dir);
    } catch (final NoSuchFileException e) {
      return DirectoryState.ABSENT; // removed meanwhile
    } catch (final IOException e) {
      throw new UncheckedIOException("cannot tell what the dataset storage " + dir + " holds", e);
    }
    if (empty) {
      return DirectoryState.EMPTY;
    }
    if (exists(dir.resolve(DELETION_MARKER_FILE_NAME))) {
      return DirectoryState.LEFTOVER;
    }
    final Path creationMarker = dir.resolve(CREATION_MARKER_FILE_NAME);
    if (exists(creationMarker)) {
      try {
        return CreationMarker.isHeld(creationMarker) ? DirectoryState.BEING_CREATED : DirectoryState.LEFTOVER;
      } catch (final NoSuchFileException e) {
        return stateOf(id); // the creation finished, or was cleared away, in this very moment
      } catch (final IOException e) {
        throw new UncheckedIOException("cannot tell whether " + creationMarker + " is held", e);
      }
    }
    return inProcessDeletionLeftovers.contains(id) ? DirectoryState.LEFTOVER : DirectoryState.INTACT;
  }

  /**
   * The ids of the intact datasets under the storage root.
   *
   * @return the ids found; never {@code null}
   * @throws UncheckedIOException if the storage root cannot be listed or an entry named like a
   *     dataset cannot be examined
   */
  Set<DatasetId> listDatasets() {
    return listDirectories(EnumSet.of(DirectoryState.INTACT));
  }

  /**
   * The ids whose directory holds a deletion leftover or is empty; a dataset still being created is
   * not among them.
   *
   * @return the ids carrying a deletion leftover; never {@code null}
   * @throws UncheckedIOException if the storage root cannot be listed or an entry named like a
   *     dataset cannot be examined
   */
  Set<DatasetId> listDeletionLeftovers() {
    return listDirectories(EnumSet.of(DirectoryState.LEFTOVER, DirectoryState.EMPTY));
  }

  /**
   * The ids of every directory in one of {@code states} that this class itself would have produced
   * for the id it decodes to; a foreign directory such as {@code data} or {@code logs} is skipped.
   */
  private Set<DatasetId> listDirectories(final Set<DirectoryState> states) {
    if (!exists(root)) {
      return Set.of(); // nothing was ever created under it
    }
    try (Stream<Path> entries = Files.list(root)) {
      // the name is checked first: a foreign entry is not this class's business, readable or not
      return entries.map(p -> decodeSegment(p.getFileName().toString()))
          .filter(Objects::nonNull)
          .filter(id -> attributesOf(directoryOf(id).toPath()).filter(BasicFileAttributes::isDirectory).isPresent())
          .filter(id -> states.contains(stateOf(id)))
          .collect(Collectors.toSet());
    } catch (final IOException e) {
      throw new UncheckedIOException("failed to list datasets under " + root, e);
    }
  }

  /**
   * Prepares the directory of a dataset about to be created: makes it if need be and writes the
   * {@value #CREATION_MARKER_FILE_NAME} marker into it, before the store writes anything. The marker
   * is held until {@link #finishCreation(DatasetId)}, {@link #abandonCreation(DatasetId)} or
   * {@link #deleteOrMarkDeletionLeftover(DatasetId)}.
   *
   * <p>If another owner of the storage has completed the dataset since the caller looked, the
   * directory is left as it is: an intact dataset must not carry the marker.</p>
   *
   * @param id the dataset id
   * @return whether the dataset is still to be created; {@code false} if it exists by now
   * @throws DatasetStoreLockedException if another owner is creating the dataset
   * @throws UncheckedIOException if the directory or the marker cannot be written
   */
  boolean beginCreation(final DatasetId id) {
    final Path dir = directoryOf(id).toPath();
    final Path marker = dir.resolve(CREATION_MARKER_FILE_NAME);
    final boolean directoryIsNew = !exists(dir);
    try {
      Files.createDirectories(dir);
      if (!isEmpty(dir)) {
        if (exists(marker)) {
          throw beingCreatedElsewhere(id, null);
        }
        return false;
      }
      heldCreationMarkers.put(id, CreationMarker.write(marker));
      if (holdsMoreThan(marker)) {
        abandonCreation(id);
        return false;
      }
    } catch (final FileAlreadyExistsException | NoSuchFileException e) {
      releaseCreationMarker(id);
      throw beingCreatedElsewhere(id, e);
    } catch (final IOException e) {
      final UncheckedIOException failure = new UncheckedIOException("cannot create the dataset storage " + dir, e);
      undoPreparation(id, directoryIsNew, failure);
      throw failure;
    }
    inProcessDeletionLeftovers.remove(id); // an emptied directory whose removal failed, now in use again
    forceDirectory(dir);
    forceDirectory(root);
    return true;
  }

  /**
   * Declares a creation complete by removing its marker.
   *
   * <p>If this fails the dataset must not be handed out, whatever the caller has in it: the marker
   * would make the next start discard it.</p>
   *
   * @param id the dataset id
   * @throws UncheckedIOException if the marker cannot be removed
   */
  void finishCreation(final DatasetId id) {
    removeCreationMarker(id);
    // without this a power failure could bring the marker back into a dataset that is in use
    forceDirectory(directoryOf(id).toPath());
  }

  /**
   * Withdraws from a creation because the store turned out to belong to another owner: removes the
   * marker and nothing else.
   *
   * @param id the dataset id
   * @throws UncheckedIOException if the marker cannot be removed
   */
  void abandonCreation(final DatasetId id) {
    try {
      removeCreationMarker(id);
    } catch (final UncheckedIOException e) {
      releaseCreationMarker(id);
      log.error("The {} marker of dataset {} could not be removed although the dataset belongs to another owner of"
          + " the storage. Remove the file by hand: a later start takes the dataset for an interrupted creation"
          + " and discards it.", CREATION_MARKER_FILE_NAME, id.value(), e);
      throw e;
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
   * <p>A dataset that another owner is still creating is refused: nothing is removed or marked.</p>
   *
   * @param id the dataset id
   * @throws DatasetStoreLockedException if another owner of the storage is creating the dataset
   * @throws RuntimeException the failure of the walk, after the id has been marked
   */
  void deleteOrMarkDeletionLeftover(final DatasetId id) {
    final Path dir = directoryOf(id).toPath();
    try {
      if (attributesOf(dir).filter(BasicFileAttributes::isDirectory).isPresent()) {
        // written before the walk starts (not inside deleteDirectory, which a test replaces
        // wholesale) so the mark is unconditional; the walk removes it again along with the
        // rest of the directory on success.
        takeOverCreationMarker(id, dir);
        writeDeletionMarker(id, dir);
      }
      deleteDirectory(id);
    } catch (final DatasetStoreLockedException e) {
      throw e; // not a failed delete: the dataset is another owner's
    } catch (final RuntimeException e) {
      inProcessDeletionLeftovers.add(id);
      log.error("Deleting the storage of dataset {} failed; the identifier is marked as carrying a deletion leftover,"
          + " regardless of how far the on-disk teardown got. It cannot be acquired until the leftover is"
          + " gone — the next acquire() or clearDeletionLeftover() retries the cleanup and fails if it"
          + " cannot complete it.", id.value(), e);
      throw e;
    } finally {
      releaseCreationMarker(id);
    }
    inProcessDeletionLeftovers.remove(id);
  }

  /**
   * Clears a deletion leftover away and nothing else: a dataset that another owner of the storage has
   * completed since the caller looked is refused, not deleted.
   *
   * <p>A failure is handled as in {@link #deleteOrMarkDeletionLeftover(DatasetId)}.</p>
   *
   * @param id the dataset id
   * @throws DatasetStoreLockedException if another owner of the storage is creating the dataset, or
   *     was until a moment ago
   * @throws RuntimeException the failure of the cleanup
   */
  void clearDeletionLeftover(final DatasetId id) {
    final Path dir = directoryOf(id).toPath();
    try {
      takeOverCreationMarker(id, dir);
      if (heldCreationMarkers.containsKey(id) || inProcessDeletionLeftovers.contains(id)
          || exists(dir.resolve(DELETION_MARKER_FILE_NAME))) {
        deleteOrMarkDeletionLeftover(id);
        return;
      }
    } finally {
      releaseCreationMarker(id);
    }
    try {
      // no mark, so only an empty directory may go; the system refuses to remove any other
      Files.deleteIfExists(dir);
    } catch (final DirectoryNotEmptyException e) {
      throw beingCreatedElsewhere(id, e);
    } catch (final IOException e) {
      log.error("Removing the empty directory of dataset {} failed; it stays a deletion leftover", id.value(), e);
      throw new UncheckedIOException("failed to delete " + dir, e);
    }
  }

  /**
   * Removes a dataset's directory with everything in it.
   *
   * <p>Package-private (not {@code private}) so that a test can replace it to force a
   * deterministic on-disk teardown failure.</p>
   *
   * <p>The markers go last, the {@value #DELETION_MARKER_FILE_NAME} marker as the very last thing before
   * the directory itself, so that at every point a stop leaves either a marked directory or an empty
   * one.</p>
   *
   * @param id the dataset id
   * @throws UncheckedIOException if a path cannot be deleted, or if it cannot be determined whether
   *     the directory exists
   */
  void deleteDirectory(final DatasetId id) {
    final Path dir = directoryOf(id).toPath();
    if (!exists(dir)) {
      return;
    }
    final Path creationMarker = dir.resolve(CREATION_MARKER_FILE_NAME);
    final Path deletionMarker = dir.resolve(DELETION_MARKER_FILE_NAME);
    try (Stream<Path> walk = Files.walk(dir)) {
      walk.sorted(Comparator.reverseOrder())
          .filter(path -> !path.equals(dir) && !path.equals(creationMarker) && !path.equals(deletionMarker))
          .forEach(DatasetStorage::delete);
    } catch (final IOException e) {
      throw new UncheckedIOException("failed to delete storage for " + id.value(), e);
    }
    removeCreationMarker(id);
    if (exists(deletionMarker)) {
      delete(deletionMarker);
    }
    delete(dir);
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
      log.warn("Could not write the deletion marker for dataset {}; falling back to in-process tracking, which"
          + " does not survive a process restart.", id.value(), e);
    }
  }

  /**
   * Holds the {@value #CREATION_MARKER_FILE_NAME} marker in {@code dir} if there is one and this
   * instance does not hold it already, as it does when it undoes its own creation.
   *
   * @throws DatasetStoreLockedException if another owner holds the marker
   * @throws UncheckedIOException if the marker cannot be examined
   */
  private void takeOverCreationMarker(final DatasetId id, final Path dir) {
    final Path marker = dir.resolve(CREATION_MARKER_FILE_NAME);
    if (heldCreationMarkers.containsKey(id) || !exists(marker)) {
      return;
    }
    try {
      heldCreationMarkers.put(id, CreationMarker.takeOver(marker).orElseThrow(() -> beingCreatedElsewhere(id, null)));
    } catch (final NoSuchFileException e) {
      throw beingCreatedElsewhere(id, e); // finished or cleared away in this very moment
    } catch (final IOException e) {
      throw new UncheckedIOException("cannot take over " + marker, e);
    }
  }

  /** Deletes the creation marker this instance holds for {@code id}, if any, and lets go of it. */
  private void removeCreationMarker(final DatasetId id) {
    final CreationMarker marker = heldCreationMarkers.get(id);
    if (marker == null) {
      return;
    }
    try {
      marker.remove();
    } catch (final IOException e) {
      throw new UncheckedIOException("cannot remove the creation marker of dataset " + id.value(), e);
    }
    heldCreationMarkers.remove(id);
  }

  /** Lets go of the creation marker this instance holds for {@code id}, if any; the file stays if it is there. */
  private void releaseCreationMarker(final DatasetId id) {
    final CreationMarker marker = heldCreationMarkers.remove(id);
    if (marker == null) {
      return;
    }
    try {
      marker.close();
    } catch (final IOException e) {
      log.warn("Closing the creation marker of dataset {} failed", id.value(), e);
    }
  }

  /** Removes what {@link #beginCreation(DatasetId)} made before it failed; nothing else is in the directory yet. */
  private void undoPreparation(final DatasetId id, final boolean directoryIsNew, final RuntimeException failure) {
    try {
      removeCreationMarker(id);
      if (directoryIsNew) {
        Files.deleteIfExists(directoryOf(id).toPath());
      }
    } catch (final IOException | UncheckedIOException e) {
      releaseCreationMarker(id);
      failure.addSuppressed(e);
    }
  }

  /**
   * Forces the entries of {@code dir} to disk, so that a marker written or removed stays so after a
   * power failure. Best-effort: not every platform can open a directory for this.
   */
  private static void forceDirectory(final Path dir) {
    try (FileChannel channel = FileChannel.open(dir, StandardOpenOption.READ)) {
      channel.force(true);
    } catch (final IOException e) {
      log.debug("Could not force the directory {} to disk", dir, e);
    }
  }

  private static DatasetStoreLockedException beingCreatedElsewhere(final DatasetId id, final Throwable cause) {
    return new DatasetStoreLockedException("dataset '" + id.value() + "' is being created by another owner of the"
        + " storage (another lifecycle over the same storage root, in this or another process)", cause);
  }

  private static boolean isEmpty(final Path dir) throws IOException {
    try (Stream<Path> entries = Files.list(dir)) {
      return entries.findAny().isEmpty();
    }
  }

  private static boolean holdsMoreThan(final Path file) throws IOException {
    try (Stream<Path> entries = Files.list(file.getParent())) {
      return entries.anyMatch(entry -> !entry.equals(file));
    }
  }

  private static boolean exists(final Path path) {
    return attributesOf(path).isPresent();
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
