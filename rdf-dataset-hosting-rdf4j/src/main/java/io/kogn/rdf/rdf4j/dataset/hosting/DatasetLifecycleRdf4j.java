// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.rdf4j.dataset.hosting;

import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Map.Entry;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import org.eclipse.rdf4j.repository.Repository;
import org.eclipse.rdf4j.repository.RepositoryLockedException;
import org.eclipse.rdf4j.sail.memory.MemoryStore;
import org.eclipse.rdf4j.sail.nativerdf.NativeStore;

import io.kogn.rdf.dataset.GraphStore;
import io.kogn.rdf.dataset.hosting.DatasetCleanupOutcome;
import io.kogn.rdf.dataset.hosting.DatasetHandle;
import io.kogn.rdf.dataset.hosting.DatasetId;
import io.kogn.rdf.dataset.hosting.DatasetLifecycle;
import io.kogn.rdf.dataset.hosting.DatasetMaintenance;
import io.kogn.rdf.dataset.hosting.DatasetShutdownOutcome;
import io.kogn.rdf.dataset.hosting.DatasetStoreConfig;
import io.kogn.rdf.dataset.hosting.DatasetStoreConfig.Persistence;
import io.kogn.rdf.dataset.hosting.DatasetStoreLockedException;
import lombok.extern.slf4j.Slf4j;

/**
 * RDF4J-backed {@link DatasetLifecycle}, and the {@link DatasetMaintenance} for the deletion leftover a failed
 * delete or an interrupted creation leaves behind in it.
 *
 * <p>Builds the backing store from a {@link DatasetStoreConfig}
 * ({@link MemoryStore} for {@code IN_MEMORY}, {@link NativeStore} for
 * {@code PERSISTENT}, default index spec {@code "spoc,posc,cosp"}) and never
 * exposes the RDF4J {@code Repository} — callers only ever see the neutral port
 * types via a leased {@link DatasetHandle}.</p>
 *
 * <p>For {@code IN_MEMORY} datasets a {@link MemoryStore} holds the only copy of
 * the data, so {@link #shutDown(DatasetId)} is destructive rather than a cheap,
 * resumable eviction: the store and its contents are gone, and the next
 * {@link #acquire(DatasetId)} builds a brand-new, empty one and re-runs the
 * on-create hook. See {@link DatasetLifecycle#shutDown(DatasetId)} for the full
 * contract.</p>
 *
 * <h2>One instance per storage location</h2>
 *
 * <p>An instance <strong>owns its {@code storageRoot} exclusively</strong>. Each
 * dataset's store is cached in this instance and held open, and RDF4J's
 * {@link NativeStore} locks its directory. Two lifecycles over the same
 * {@code storageRoot} therefore do not share the physical store: the second one's
 * {@link #acquire(DatasetId)} of the same {@link DatasetId} fails with a
 * {@link DatasetStoreLockedException}, the RDF4J lock signal kept as its cause. It takes no
 * lease, runs no on-create hook and removes nothing, not even a store it took for new because
 * the other owner created it in the same moment. An {@code IN_MEMORY} store has no directory and
 * never locks.</p>
 *
 * <p>So construct <strong>one</strong> lifecycle per storage location and share it
 * across every logical repository that reads or writes there — a single injected
 * bean, not one instance per consuming component. Sharing the instance is also what
 * makes cross-repository reads within one dataset work at all, since only then do
 * the readers see the same store. The lock is held by the operating-system process,
 * so a second JVM over the same directory fails the same way; no in-process
 * arrangement can avoid that.</p>
 *
 * <p>Nothing else is coordinated between several lifecycles over one {@code storageRoot}. What this
 * class says about {@code acquire}, {@code delete}, the on-create hook and the listings holds for the
 * one owner. The one precaution is that a creation found unfinished is not cleared away while its store
 * is locked: {@link #acquire(DatasetId)}, {@link #delete(DatasetId)} and
 * {@link #clearDeletionLeftover(DatasetId)} then fail with a {@link DatasetStoreLockedException} and
 * touch nothing. That is RDF4J's lock and has its limits:</p>
 * <ul>
 *   <li>A creation begins a moment before its store is locked, and two lifecycles may clear the same
 *       leftover away at the same time. In either case one can delete what the other is creating or has
 *       just completed. The latter also happens after a restart, if a lifecycle took the dataset for
 *       new, marked it as being created and died before it withdrew the mark.</li>
 *   <li>A lifecycle remembers a {@link #delete(DatasetId)} that failed, also one that could not tell
 *       whether there was anything to delete. If another lifecycle creates the dataset afterwards, the
 *       first one still takes it for a leftover, and its {@link #acquire(DatasetId)} or
 *       {@link #clearDeletionLeftover(DatasetId)} deletes it, even while it is open.</li>
 *   <li>On POSIX systems a process loses its lock on a store as soon as anything in it opens and closes
 *       the lock file, and another process then takes the store for abandoned. As a precaution, this
 *       class tries to refuse a second lifecycle of the same process before RDF4J touches that file. That
 *       is no guarantee: while a dataset is open, leave its directory to the one lifecycle that owns it.</li>
 *   <li>{@link #listDeletionLeftovers()} does not ask for the lock, so it names a dataset another
 *       lifecycle is still creating.</li>
 * </ul>
 *
 * <h2>In-flight protection</h2>
 *
 * <p>Each dataset is held in a {@link ManagedDataset} carrying a lease count.
 * {@link #acquire(DatasetId)} takes its lease inside the same
 * {@link ConcurrentHashMap#compute(Object, java.util.function.BiFunction)} call
 * that creates-or-finds the dataset, so the count is incremented under the lock
 * that call holds before the handle is handed out. {@link #shutDown(DatasetId)} and
 * {@link #delete(DatasetId)} run under the same lock and inspect the
 * lease count, so a store can never be shut down or deleted while a handle is
 * open — this closes the time-of-check-to-time-of-use race that a bare
 * get-or-create + evict design suffers from.</p>
 *
 * <h2>A creation that is interrupted</h2>
 *
 * <p>If the process is killed while a persistent dataset is being created — the on-create hook may
 * have written half of its seed — nothing gets to roll the creation back. The dataset's directory
 * therefore carries a {@code .creating} file from before the store writes anything until the hook has
 * succeeded; only then does {@code acquire} hand the dataset out. If the file cannot be written, the
 * creation fails and leaves at most an empty directory behind. A directory that still carries it after a restart is a deletion leftover, treated
 * like that of a failed delete, described next. A dataset without that file, as every earlier version
 * of this class left it, is intact. While this instance is creating a dataset, neither of its
 * listings names it.</p>
 *
 * <p>The marker covers the death of the process. After a crash of the operating system or a power
 * failure, what was written to the dataset is as durable as the {@link NativeStore} makes it.</p>
 *
 * <h2>A delete that fails</h2>
 *
 * <p>Removing a persistent dataset's storage is a directory walk, so it can fail
 * in the middle — a locked file, a permission problem — and leave a <em>deletion leftover</em>
 * behind. A deletion leftover must never be handed out: the directory is no longer empty, so the
 * store would be opened over whatever survived and the on-create hook would
 * <em>not</em> run, giving the caller a dataset that is neither the old one nor a
 * freshly seeded new one.</p>
 *
 * <p>{@link #delete(DatasetId)} therefore logs the failure at {@code ERROR} (in
 * addition to rethrowing it, which a caller may swallow) and marks the id as carrying a
 * deletion leftover — every failed delete marks it this way, regardless of how
 * far the on-disk teardown got, even one that failed on its very first file. The
 * mark itself is a {@code .deleting} file written inside the dataset's own
 * directory before the teardown starts and removed by it as the last thing in there, so it survives
 * a process restart and a second {@link DatasetLifecycleRdf4j} instance over the
 * same {@code storageRoot} — not just this instance. Writing that file is
 * best-effort: if it fails too (most likely for the same reason the deletion is
 * about to fail), an in-process set is the fallback, upholding the guarantee for
 * the rest of this process's life but not across a restart. If only the emptied directory itself
 * cannot be removed, the empty directory is the mark. The markers, the walk and the set
 * are the business of {@link DatasetStorage}.</p>
 *
 * <p>The next {@link #acquire(DatasetId)} first retries the cleanup: if it succeeds
 * the dataset is created afresh and seeded as usual, and if it fails again
 * {@code acquire} refuses the dataset with an {@link IllegalStateException} rather
 * than open the leftover. The same applies to the rollback of a failed creation. An empty directory
 * found after a restart needs no cleanup; the dataset is created in it.</p>
 *
 * <p>{@link #list()} leaves a marked id out for as long as the leftover is there,
 * even though its directory still exists: the listing reports what this
 * implementation can rule out, not a promise that {@link #acquire(DatasetId)}
 * would open everything it does not rule out — a marked id whose cleanup would in
 * fact now succeed is left out just the same.</p>
 *
 * <p>The marked ids are named instead by {@link #listDeletionLeftovers()}, and
 * {@link #clearDeletionLeftover(DatasetId)} retries the cleanup without creating
 * anything in place of the leftover — the way to clear a leftover away when no caller
 * wants the dataset back. It refuses an id whose directory holds something but carries no mark, which is an
 * intact dataset, and an id held open by this instance.</p>
 *
 * <h2>Links</h2>
 *
 * <p>A symbolic link in place of a dataset's directory is not supported. {@link #delete(DatasetId)} then
 * promises nothing about the data: it does not follow the link, so at most the link goes and the files
 * stay in its target, marked as deleted, and if the target is missing it returns without removing anything.
 * While the target is missing, {@link #acquire(DatasetId)} fails and leaves the link alone, and neither
 * {@link #list()} nor {@link #listDeletionLeftovers()} names the dataset. To keep the datasets on another
 * volume, let the {@code storageRoot} itself lie there.</p>
 *
 * <h2>The volume has to be mounted</h2>
 *
 * <p>If the volume the {@code storageRoot} lies on is not mounted, the location usually reads as absent or
 * empty, which cannot be told from one that holds no datasets. {@link #delete(DatasetId)} then returns
 * normally and both listings are empty, although the datasets are back once the volume is mounted, and
 * {@link #acquire(DatasetId)} may create and seed a new dataset below the mount point. Make sure
 * that the volume is mounted before calling this class.</p>
 *
 * <h2>Path safety</h2>
 *
 * <p>The opaque {@link DatasetId} value is never used as a path. It is
 * Base64url-encoded into a single directory segment, so values such as
 * {@code "../etc"} cannot escape the storage root. That segment has to fit a file name of 255
 * bytes, so a {@code PERSISTENT} lifecycle accepts ids of at most <strong>191 bytes in UTF-8</strong>
 * (191 ASCII characters) and refuses a longer one with an {@link IllegalArgumentException}. An
 * {@code IN_MEMORY} lifecycle has no such limit.</p>
 *
 * <p>{@link #list()} and {@link #listDeletionLeftovers()} read the ids back from the directory
 * names, and the storage root may hold directories this lifecycle did not create ({@code data},
 * {@code logs}). A directory name counts as ours only if it decodes as canonical Base64url, as
 * strictly valid UTF-8 (malformed input is rejected, not replaced), to a value {@link DatasetId}
 * accepts, and encodes back to exactly that name. This is a plausibility test, not proof of
 * origin: no marker file identifies a directory as a dataset, so a foreign directory whose name
 * happens to be a validly encoded id (such as {@code Zm9v}, the encoding of {@code foo}) is
 * listed as that id, or as its deletion leftover if it is empty. Keep the {@code storageRoot} free of
 * unrelated directories.</p>
 *
 * <h2>What the lock covers</h2>
 *
 * <p>The lock is that of the {@link ConcurrentHashMap}, which has one per bin, not one per key. All calls
 * for one id exclude each other, but ids that happen to share a bin do so as well, and while the map
 * grows, a call for any id may have to wait. Creating a store, the on-create hook included, shutting one
 * down and removing its directory all run under it, so any of these can delay an
 * {@link #acquire(DatasetId)}, {@link #shutDown(DatasetId)}, {@link #delete(DatasetId)} or
 * {@link #clearDeletionLeftover(DatasetId)} of an unrelated dataset. Working with a dataset through its
 * handle takes no such lock. For the expected workload (few datasets, rare creation) that is an
 * acceptable trade for correctness.</p>
 *
 * <p>{@link #shutDownAll()} waits for creations still running and, when it empties the cache, for the
 * lock; it holds up every {@link #acquire(DatasetId)} until it is done.</p>
 */
@Slf4j
public final class DatasetLifecycleRdf4j implements DatasetLifecycle, DatasetMaintenance {

  /** Default RDF4J NativeStore triple-index specification. */
  public static final String DEFAULT_INDEX_SPEC = "spoc,posc,cosp";

  /** Message of the failure the {@code onCreate} hook's {@link GraphStore} throws once the hook returned. */
  private static final String HOOK_RETURNED = "the onCreate hook has returned; its GraphStore is no longer usable";

  private final DatasetStoreConfig config;
  private final DatasetStorage storage;
  private final String indexSpec;
  private final BiConsumer<DatasetId, GraphStore> onCreate;
  private final Consumer<Repository> repositoryShutdown;

  private final ConcurrentHashMap<DatasetId, ManagedDataset> datasets = new ConcurrentHashMap<>();

  /**
   * Held shared by an {@link #acquire(DatasetId)} while it may create a store, exclusively by
   * {@link #shutDownAll()}. A store still being created sits in {@code datasets.compute} where
   * iteration cannot see it; this lock is how {@code shutDownAll} waits for it to finish. The
   * {@code onCreate} hook runs under the shared side and is barred from calling back into the
   * lifecycle, so it can never wait on {@code shutDownAll}.
   */
  private final ReentrantReadWriteLock shutdownLock = new ReentrantReadWriteLock();

  /**
   * Set on the thread that is currently inside the {@code onCreate} hook, so a call back into this
   * lifecycle from that hook can be refused instead of re-entering {@code datasets.compute}.
   */
  private final ThreadLocal<Boolean> insideOnCreate = new ThreadLocal<>();

  /**
   * Creates a lifecycle.
   *
   * @param config backend-neutral store configuration; must not be {@code null}
   * @param storageRoot root directory under which persistent datasets live;
   *     required (non-{@code null}) for {@code PERSISTENT}, ignored for
   *     {@code IN_MEMORY}
   * @param indexSpec RDF4J NativeStore index specification; required for
   *     {@code PERSISTENT} (e.g. {@link #DEFAULT_INDEX_SPEC})
   * @param onCreate hook run when a dataset's store is first created, before its
   *     handle is handed out; receives the id and a {@link GraphStore} to seed
   *     through (never an RDF4J type), usable only while the hook runs: once it returns,
   *     every call on that {@code GraphStore} throws {@link IllegalStateException}, so it
   *     cannot be kept to write outside a lease. One-time per store, not per {@link DatasetId}:
   *     for {@code IN_MEMORY} a {@link #shutDown(DatasetId)} destroys the store, so the
   *     next {@link #acquire(DatasetId)} runs the hook again for the same id. It runs
   *     under the lock that guards the dataset, see "What the lock covers" above, so it must only seed its own
   *     {@code GraphStore} and must not call back into this
   *     lifecycle ({@code acquire}/{@code shutDown}/{@code delete}/{@code list}, nor the
   *     maintenance calls or {@code shutDownAll}). A call back on the hook's own thread is
   *     refused with an {@link IllegalStateException}, which then propagates as described below;
   *     a call from another thread that the hook starts and waits for is not detected and
   *     can deadlock. If it throws, creation is rolled back (store shut down,
   *     a newly created persistent store removed) and the exception propagates from
   *     {@code acquire}. May be {@code null}
   * @throws NullPointerException if {@code config} is {@code null}, or if
   *     {@code config.persistence()} is {@code PERSISTENT} and {@code storageRoot} or
   *     {@code indexSpec} is {@code null}
   */
  public DatasetLifecycleRdf4j(final DatasetStoreConfig config, final Path storageRoot, final String indexSpec,
      final BiConsumer<DatasetId, GraphStore> onCreate) {
    this(config, storageFor(config, storageRoot), indexSpec, onCreate, DatasetLifecycleRdf4j::shutDownIfInitialized);
  }

  /**
   * Creates a lifecycle over a given {@link DatasetStorage} and repository-shutdown step; the seam
   * through which a test replaces what a failing disk or a failing store teardown would do.
   *
   * @param config backend-neutral store configuration; must not be {@code null}
   * @param storage the on-disk side; required for {@code PERSISTENT}, ignored for {@code IN_MEMORY}
   * @param indexSpec RDF4J NativeStore index specification; required for {@code PERSISTENT}
   * @param onCreate the on-create hook; may be {@code null}
   * @param repositoryShutdown shuts a store down; must not be {@code null}
   */
  DatasetLifecycleRdf4j(final DatasetStoreConfig config, final DatasetStorage storage, final String indexSpec,
      final BiConsumer<DatasetId, GraphStore> onCreate, final Consumer<Repository> repositoryShutdown) {
    this.config = Objects.requireNonNull(config, "config");
    if (config.persistence() == Persistence.PERSISTENT) {
      this.storage = Objects.requireNonNull(storage, "storage is required for PERSISTENT");
      this.indexSpec = Objects.requireNonNull(indexSpec, "indexSpec is required for PERSISTENT");
    } else {
      this.storage = null;
      this.indexSpec = indexSpec;
    }
    this.onCreate = onCreate;
    this.repositoryShutdown = Objects.requireNonNull(repositoryShutdown, "repositoryShutdown");
  }

  private static DatasetStorage storageFor(final DatasetStoreConfig config, final Path storageRoot) {
    Objects.requireNonNull(config, "config");
    return config.persistence() == Persistence.PERSISTENT ? new DatasetStorage(storageRoot) : null;
  }

  /**
   * Convenience constructor using {@link #DEFAULT_INDEX_SPEC} and no on-create
   * hook.
   *
   * @param config backend-neutral store configuration
   * @param storageRoot root directory for persistent datasets
   * @throws NullPointerException if {@code config} is {@code null}, or if
   *     {@code config.persistence()} is {@code PERSISTENT} and {@code storageRoot} is {@code null}
   */
  public DatasetLifecycleRdf4j(final DatasetStoreConfig config, final Path storageRoot) {
    this(config, storageRoot, DEFAULT_INDEX_SPEC, null);
  }

  /**
   * {@inheritDoc}
   *
   * <p>If an earlier {@link #delete(DatasetId)} or an interrupted creation left a deletion leftover, this first
   * retries that cleanup and throws {@link IllegalStateException} if the leftover is still there
   * — see the class documentation.</p>
   *
   * @throws NullPointerException if {@code id} is {@code null}
   * @throws IllegalArgumentException if {@code id} is longer than 191 bytes in UTF-8 and this
   *     lifecycle is {@code PERSISTENT}
   * @throws IllegalStateException if there is a deletion leftover that could not be cleaned up
   * @throws DatasetStoreLockedException if another lifecycle, in this process or another one, holds the
   *     dataset's {@link NativeStore} open — see "One instance per storage location" above
   * @throws UncheckedIOException if the state of the dataset's storage cannot be determined
   *     (the storage is then left untouched), or if the directory of a new dataset cannot be prepared
   */
  @Override
  public DatasetHandle acquire(final DatasetId id) {
    Objects.requireNonNull(id, "id");
    requireNotInsideOnCreate("acquire");
    final ManagedDataset managed;
    shutdownLock.readLock().lock();
    try {
      managed = datasets.compute(id, (key, existing) -> {
        requireNoDeletionLeftover(key);
        final ManagedDataset md = existing != null ? existing : createAndSeed(key);
        md.leaseCount.incrementAndGet();
        return md;
      });
    } finally {
      shutdownLock.readLock().unlock();
    }
    return new LeasedDatasetHandle(managed);
  }

  @Override
  public DatasetShutdownOutcome shutDown(final DatasetId id) {
    Objects.requireNonNull(id, "id");
    requireNotInsideOnCreate("shutDown");
    final Throwable[] teardownFailure = new Throwable[1];
    final DatasetShutdownOutcome[] outcome = new DatasetShutdownOutcome[1];
    datasets.compute(id, (key, md) -> {
      if (md == null) {
        outcome[0] = DatasetShutdownOutcome.NOT_OPEN;
        return null;
      }
      if (md.leaseCount.get() > 0) {
        outcome[0] = DatasetShutdownOutcome.STILL_LEASED;
        return md; // in use — eviction is a no-op; policy retries later
      }
      try {
        repositoryShutdown.accept(md.repository);
        log.debug("Shut down dataset {}", key.value());
        outcome[0] = DatasetShutdownOutcome.SHUT_DOWN;
      } catch (final RuntimeException | Error e) {
        // shutDown() is not exception-free; the store may now be half torn-down and unusable, so
        // the cache must not keep serving it to the next acquire() — drop the entry regardless and
        // let the real failure surface, instead of leaking a dead store under a live-looking key.
        teardownFailure[0] = e;
        // Unreachable today (teardownFailure wins below), but keeps the port's "never null"
        // promise true even if this path is ever reduced to a log statement.
        outcome[0] = DatasetShutdownOutcome.SHUT_DOWN;
      }
      return null;
    });
    rethrow(teardownFailure[0]);
    return outcome[0];
  }

  /**
   * {@inheritDoc}
   *
   * <p>A failure of the on-disk teardown is logged at {@code ERROR} as well as rethrown, and
   * marks the id as carrying a deletion leftover so the next {@link #acquire(DatasetId)}
   * does not open it — see the class documentation.</p>
   *
   * <p>If removing the storage fails part-way, the failure is an {@link UncheckedIOException}
   * naming the path that could not be deleted; a failure of the store's own shutdown propagates
   * as RDF4J raised it. Either way the dataset is dropped from the cache.</p>
   *
   * <p>That nothing of the dataset is left after a normal return does not hold for a dataset directory
   * that is a symbolic link — see "Links" in the class documentation.</p>
   *
   * @throws IllegalArgumentException if {@code id} is longer than 191 bytes in UTF-8 and this
   *     lifecycle is {@code PERSISTENT}
   * @throws DatasetStoreLockedException if the dataset is not completely created and another lifecycle,
   *     in this process or another one, holds its store open; nothing is removed
   * @throws UncheckedIOException if removing the dataset's storage fails, leaving it half gone, or if
   *     it cannot be determined whether there is any storage to remove or whether another lifecycle
   *     is still creating the dataset
   */
  @Override
  public void delete(final DatasetId id) {
    Objects.requireNonNull(id, "id");
    requireNotInsideOnCreate("delete");
    final Throwable[] teardownFailure = new Throwable[1];
    datasets.compute(id, (key, md) -> {
      if (md != null && md.leaseCount.get() > 0) {
        throw new IllegalStateException("cannot delete dataset '" + key.value() + "' with open leases");
      }
      try {
        if (md != null) {
          repositoryShutdown.accept(md.repository);
        }
        if (storage != null) {
          storage.deleteOrMarkDeletionLeftover(key);
        }
        log.debug("Deleted dataset {}", key.value());
      } catch (final RuntimeException | Error e) {
        // the repository may already be shut down while storage deletion failed (locked file,
        // permission problem): the store is no longer usable either way, so the cache must not
        // keep the mapping — drop it regardless and let the real teardown failure surface.
        teardownFailure[0] = e;
      }
      return null;
    });
    rethrow(teardownFailure[0]);
  }

  /**
   * {@inheritDoc}
   *
   * <p>For {@code IN_MEMORY} the identifiers are those of the open datasets. For {@code PERSISTENT} they
   * come from the storage alone, open or not: from every directory under the
   * {@code storageRoot} whose name this lifecycle itself would have produced for the id it
   * decodes to (canonical Base64url of strictly valid UTF-8 that {@link DatasetId} accepts) — a
   * foreign directory such as {@code data} or {@code logs} is skipped. Ids whose storage is empty
   * or carries the {@value DatasetStorage#DELETION_MARKER_FILE_NAME} or
   * {@value DatasetStorage#CREATION_MARKER_FILE_NAME} marker are left out — see the class
   * documentation for what that does, and does not, promise about {@link #acquire(DatasetId)}.</p>
   *
   * @throws UncheckedIOException if the storage root cannot be listed, or if an id's storage
   *     cannot be examined, so that it is unknown whether it holds an intact dataset
   */
  @Override
  public Set<DatasetId> list() {
    requireNotInsideOnCreate("list");
    // the storage alone decides where there is one: an id stays in the cache until its delete has
    // finished, long after its directory has become a deletion leftover
    return new HashSet<>(storage != null ? storage.listDatasets() : datasets.keySet());
  }

  /**
   * {@inheritDoc}
   *
   * <p>The identifiers come from every directory under the {@code storageRoot} that is empty or
   * carries the {@value DatasetStorage#DELETION_MARKER_FILE_NAME} or
   * {@value DatasetStorage#CREATION_MARKER_FILE_NAME} marker, plus the ids whose delete failed in this
   * process, the fallback for a marker that could not be written — see the class documentation. A
   * dataset this instance is still creating is not reported. An {@code IN_MEMORY} lifecycle has no
   * storage and never reports any.</p>
   *
   * @throws UncheckedIOException if the storage root cannot be listed, or if an id's storage
   *     cannot be examined
   */
  @Override
  public Set<DatasetId> listDeletionLeftovers() {
    requireNotInsideOnCreate("listDeletionLeftovers");
    if (storage == null) {
      return Set.of();
    }
    return storage.listDeletionLeftovers();
  }

  /**
   * {@inheritDoc}
   *
   * <p>Runs under the same lock as {@link #acquire(DatasetId)} and {@link #delete(DatasetId)},
   * so it cannot race either for the same id. A failure of the cleanup is logged at {@code ERROR}
   * and rethrown, exactly as for a failed {@link #delete(DatasetId)}, and the mark stays.</p>
   *
   * @throws IllegalArgumentException if {@code id} is longer than 191 bytes in UTF-8 and this
   *     lifecycle is {@code PERSISTENT}
   * @throws IllegalStateException if this instance holds the dataset open, or its directory holds
   *     something that carries no mark of a leftover
   * @throws DatasetStoreLockedException if the leftover is a creation whose store another lifecycle, in
   *     this process or another one, holds open; nothing is removed
   * @throws UncheckedIOException if the cleanup fails, or if the state of the dataset's storage
   *     cannot be determined
   */
  @Override
  public DatasetCleanupOutcome clearDeletionLeftover(final DatasetId id) {
    Objects.requireNonNull(id, "id");
    requireNotInsideOnCreate("clearDeletionLeftover");
    final DatasetCleanupOutcome[] outcome = new DatasetCleanupOutcome[1];
    datasets.compute(id, (key, md) -> {
      if (md != null) {
        throw new IllegalStateException(
            "dataset '" + key.value() + "' is open; it is an intact dataset, which only delete() removes");
      }
      if (storage != null && (storage.hasDeletionLeftover(key) || storage.hasEmptyDirectory(key))) {
        storage.deleteOrMarkDeletionLeftover(key);
        log.info("Cleared the deletion leftover of dataset {}", key.value());
        outcome[0] = DatasetCleanupOutcome.CLEARED;
      } else if (storage != null && storage.hasDirectory(key)) {
        throw new IllegalStateException("dataset '" + key.value() + "' is an intact dataset, not a deletion"
            + " leftover; only delete() removes it");
      } else {
        outcome[0] = DatasetCleanupOutcome.NOTHING_TO_CLEAR;
      }
      return null;
    });
    return outcome[0];
  }

  /**
   * Shuts every open dataset down without deleting any storage. Intended for
   * orderly shutdown (e.g. {@code @PreDestroy} / test tear-down).
   *
   * <p><strong>Last resort — does not honour open leases.</strong> Unlike
   * {@link #shutDown(DatasetId)} and {@link #delete(DatasetId)}, this method does not
   * consult {@code leaseCount} or run its teardown under their lock: it tears every store down
   * unconditionally, including ones with an open {@link DatasetHandle}. Any handle
   * still open at that point keeps its {@code closed} flag {@code false} — its
   * accessors do not yet throw — but operating on the now-shut-down store fails
   * with a {@code DatasetStorageException} on every port; the store is not started again, so
   * an in-memory store does not come back empty and a persistent one does not lock its
   * directory again. Call this only when
   * the process is going down anyway (e.g. {@code @PreDestroy} or test tear-down),
   * never as a substitute for releasing leases in the normal course of business. If
   * any dataset still has an open lease, a warning is logged naming it before
   * teardown proceeds.</p>
   *
   * <p>A store that fails to shut down does not stop the others: every store is
   * attempted and the cache is cleared regardless, then the first failure is
   * rethrown with any further ones attached as suppressed exceptions.</p>
   *
   * <p>An {@link #acquire(DatasetId)} that is still creating its dataset's store is waited for
   * and its store shut down with the rest, so no store is left open. The lifecycle stays
   * usable: a later {@code acquire} of the same id opens (or, if persistent, reopens) the
   * dataset.</p>
   */
  @Override
  public void shutDownAll() {
    requireNotInsideOnCreate("shutDownAll");
    Throwable teardownFailure = null;
    shutdownLock.writeLock().lock();
    try {
      final Set<DatasetId> stillLeased = datasets.entrySet()
          .stream()
          .filter(entry -> entry.getValue().leaseCount.get() > 0)
          .map(Entry::getKey)
          .collect(Collectors.toSet());
      if (!stillLeased.isEmpty()) {
        log.warn("shutDownAll: tearing down {} dataset(s) with an open lease, ignoring in-flight protection: {}",
            stillLeased.size(), stillLeased);
      }
      for (final ManagedDataset md : datasets.values()) {
        try {
          repositoryShutdown.accept(md.repository);
        } catch (final RuntimeException | Error e) {
          // the process is going down: one stuck store must not keep the rest open (a NativeStore
          // would keep its directory locked), so carry on and report every failure at the end.
          if (teardownFailure == null) {
            teardownFailure = e;
          } else {
            suppress(teardownFailure, e);
          }
        }
      }
      datasets.clear();
    } finally {
      shutdownLock.writeLock().unlock();
    }
    rethrow(teardownFailure);
  }

  // ---------------------------------------------------------------------------

  private void requireNotInsideOnCreate(final String operation) {
    if (insideOnCreate.get() != null) {
      throw new IllegalStateException(operation + " called from within the onCreate hook: the hook runs under the "
          + "lock that guards the dataset and must not call back into the lifecycle");
    }
  }

  private ManagedDataset createAndSeed(final DatasetId id) {
    final boolean isNew;
    final Repository repository;
    if (config.persistence() == Persistence.IN_MEMORY) {
      repository = new OneShotSailRepository(new RDF11Sail(new MemoryStore()));
      isNew = true;
    } else {
      isNew = storage.isNew(id);
      repository = new OneShotSailRepository(
          new RDF11Sail(new ClaimingNativeStore(storage.directoryOf(id), indexSpec)));
      if (isNew) {
        storage.beginCreation(id);
      }
    }
    try {
      repository.init();
    } catch (final RepositoryLockedException e) {
      // if another owner holds the store open, this call created nothing: there is nothing to roll
      // back, and removing the storage — even one isNew took for new, in a race with that owner —
      // would wipe the owner's dataset from under it. RDF4J says "locked" as well if it could not make
      // the lock of a new store; that is a failed creation like any other.
      final DatasetStoreLockedException locked = new DatasetStoreLockedException("dataset '" + id.value()
          + "' cannot be opened: its store is locked by another owner of the storage (another lifecycle over the"
          + " same storage root, in this or another process)", e);
      if (isNew && storage != null) {
        final boolean ownedElsewhere;
        try {
          ownedElsewhere = storage.abandonCreation(id);
        } catch (final DatasetStorage.UndeterminableLockException unknown) {
          unknown.addSuppressed(e);
          throw unknown;
        } catch (final RuntimeException markerFailure) {
          locked.addSuppressed(markerFailure);
          throw locked;
        }
        if (!ownedElsewhere) {
          rollBackCreation(id, repository, true, e);
          throw e;
        }
      }
      throw locked;
    } catch (final RuntimeException | Error e) {
      rollBackCreation(id, repository, isNew, e);
      throw e;
    }
    try {
      final ManagedDataset managed = new ManagedDataset(repository);
      if (isNew && onCreate != null) {
        insideOnCreate.set(Boolean.TRUE);
        final AtomicBoolean hookReturned = new AtomicBoolean(false);
        try {
          onCreate.accept(id,
              new LeasedDatasetHandle.HandleBoundGraphStore(managed.graphStore, hookReturned, HOOK_RETURNED));
        } finally {
          hookReturned.set(true);
          insideOnCreate.remove();
        }
      }
      if (isNew && storage != null) {
        storage.finishCreation(id);
      }
      return managed;
    } catch (final RuntimeException | Error e) {
      rollBackCreation(id, repository, isNew, e);
      throw e;
    }
  }

  /**
   * Undoes a creation that failed in {@code init}, in the on-create hook or in removing the creation
   * marker; the caller rethrows {@code failure}, which carries any failure of the rollback itself as suppressed exceptions.
   *
   * <p>Doesn't leak the (possibly) initialised store, and doesn't leave a half-created persistent
   * store on disk. Restores the invariant: a dataset is
   * created-and-seeded atomically, or not at all.</p>
   */
  private void rollBackCreation(final DatasetId id, final Repository repository, final boolean isNew,
      final Throwable failure) {
    try {
      repositoryShutdown.accept(repository);
    } catch (final RuntimeException | Error teardownFailure) {
      // as below: report the failure that started this, and still try to remove the storage.
      suppress(failure, teardownFailure);
    }
    if (isNew && storage != null) {
      try {
        storage.deleteOrMarkDeletionLeftover(id);
      } catch (final RuntimeException | Error rollbackFailure) {
        // the rollback itself failed, so the invariant cannot be restored here: the mark keeps
        // the leftover from being handed out. Report the failure that started this, not the one
        // from cleaning up after it.
        suppress(failure, rollbackFailure);
      }
    }
  }

  /** Throws {@code failure}, an unchecked exception or an error, or does nothing if it is {@code null}. */
  private static void rethrow(final Throwable failure) {
    if (failure instanceof final Error error) {
      throw error;
    }
    if (failure != null) {
      throw (RuntimeException) failure;
    }
  }

  /** Attaches {@code further} to {@code first}, unless they are one: the JVM may reuse an {@link Error}. */
  private static void suppress(final Throwable first, final Throwable further) {
    if (further != first) {
      first.addSuppressed(further);
    }
  }

  /**
   * Refuses to hand {@code id} out while a previous {@link #delete(DatasetId)} or an
   * interrupted creation left a deletion leftover under it — retrying the cleanup first, so that no caller is ever handed
   * the leftover.
   *
   * <p>Retrying the cleanup is the outcome to prefer: it leaves an empty directory, which
   * {@link DatasetStorage#isNew(DatasetId)} reads as "new dataset", so the store is created afresh and the
   * on-create hook runs. Cleaning up is not always available, though — the deletion may fail
   * again for the very reason it failed the first time — so refusing the dataset is the fallback
   * that always holds.</p>
   */
  private void requireNoDeletionLeftover(final DatasetId id) {
    if (storage == null || !storage.hasDeletionLeftover(id)) {
      return;
    }
    try {
      storage.deleteOrMarkDeletionLeftover(id);
    } catch (final DatasetStoreLockedException | DatasetStorage.UndeterminableLockException e) {
      throw e; // no leftover: another owner is, or may be, creating the dataset
    } catch (final RuntimeException e) {
      throw new IllegalStateException("dataset '" + id.value() + "' has a deletion leftover and it"
          + " could not be cleaned up; it cannot be acquired while it is there", e);
    }
  }

  /**
   * Shuts {@code repository} down if it is initialised. Any failure of the backend's
   * {@code shutDown()} propagates; each caller decides what that means for the cache.
   *
   * <p>The default of the repository-shutdown step that a package-private constructor lets a test
   * replace, to force a deterministic repository-teardown failure.</p>
   */
  static void shutDownIfInitialized(final Repository repository) {
    if (repository.isInitialized()) {
      repository.shutDown();
    }
  }
}
