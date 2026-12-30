// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.dataset.hosting;

import java.io.UncheckedIOException;
import java.util.Set;

/**
 * Backend-neutral lifecycle for datasets: open-or-create, shut down, delete and
 * enumerate, with built-in in-flight protection.
 *
 * <p>Datasets are addressed by an opaque {@link DatasetId}. A dataset is
 * obtained through {@link #acquire(DatasetId)}, which returns a leased
 * {@link DatasetHandle} and never exposes a backend-specific store type. The
 * lease is what makes eviction and deletion safe: while a handle is open,
 * {@link #shutDown(DatasetId)} and {@link #delete(DatasetId)} leave the underlying store
 * alone. The one call that does not honour a lease is {@link #shutDownAll()}, a last
 * resort for the end of the process; a handle still open after it points at a
 * shut-down store.</p>
 *
 * <p>An implementation may be unable to store every {@link DatasetId}, for example because its value
 * is too long for a file name. {@link #acquire(DatasetId)} and {@link #delete(DatasetId)} refuse such
 * an identifier with an {@link IllegalArgumentException}, and the implementation documents its limit;
 * no dataset can exist under it, so {@link #list()} never names it.</p>
 *
 * <p>This port is pure <em>mechanism</em>. Any idle/TTL eviction <em>policy</em>
 * lives with the consumer, which decides when to call {@link #shutDown(DatasetId)}.
 * The on-create seeding hook is a construction concern of the backend
 * implementation, not a method of this port — the port carries no mutable
 * registration state.</p>
 *
 * <p><strong>Scope.</strong> "Backend-neutral" means neutral across the stores this
 * library <em>hosts itself</em> — embedded, in-process stores the implementation
 * builds and owns. Wrapping a foreign, already-running store (a remote endpoint, a
 * managed server, someone else's repository) is outside this port, as
 * <a href="https://github.com/kogn-io/kognio-rdf/blob/main/docs/adr/0009-dataset-hosting-module-split.md">ADR-0009</a>
 * records; a consumer in that position uses the content ports of {@code rdf-dataset}
 * directly and does without hosting.</p>
 */
public interface DatasetLifecycle {

  /**
   * Opens the dataset for {@code id}, creating it (and running the backend's
   * one-time on-create hook) if it does not yet exist, and takes a lease on it.
   *
   * <p>The returned {@link DatasetHandle} must be closed — ideally via
   * try-with-resources — to release the lease. While any lease is open the
   * dataset is protected from {@link #shutDown(DatasetId)} and
   * {@link #delete(DatasetId)}. If the dataset is newly created the on-create
   * hook runs to completion before this method returns, so the caller never
   * observes an unseeded dataset.</p>
   *
   * <p>"One-time" is scoped to the store, not to the {@link DatasetId}: for an
   * {@code IN_MEMORY} dataset {@link #shutDown(DatasetId)} destroys the store, so the
   * next {@code acquire} creates it anew and runs the hook again. See
   * {@link #shutDown(DatasetId)} for the full contract.</p>
   *
   * <p>A {@link #delete(DatasetId)} that failed part-way through may leave a dataset
   * behind that is neither the old one nor a fresh one: a <em>deletion leftover</em>. An
   * implementation must not hand a deletion leftover out as though it were a whole
   * dataset: it either clears the leftover away, so that this call creates the dataset anew, or it
   * refuses the identifier with an {@link IllegalStateException} for as long as the leftover is there.</p>
   *
   * <p>If the dataset is created by this call, a failure while opening its store or
   * a failure of the on-create hook leaves nothing behind: a half-created dataset is
   * rolled back, no lease is taken, and the failure reaches the caller as it was raised —
   * the backend's exception for the store, the hook's own exception (or error) for the
   * hook. The next {@code acquire} then starts from scratch, the hook included — unless
   * the rollback itself fails: what is left is then treated like a deletion leftover
   * (see above). A creation that fails while its storage is still being prepared, before the store is
   * opened, may also leave a deletion leftover, such as an empty directory. The same goes for a creation
   * that nobody could roll back because the process died in the middle of it: the half-created dataset is a deletion leftover for whoever opens the
   * storage next, not a dataset. None of this applies to a store locked by another owner: this call did not
   * create it, does not roll it back and reports it as described below.</p>
   *
   * <p>A dataset whose store is held open by another owner of the same storage — another
   * lifecycle, in this process or in another one — is reported as a
   * {@link DatasetStoreLockedException}, with the backend's lock signal as cause, whether this call
   * found the dataset existing or took it for new. Such a call created nothing: no lease is taken,
   * the on-create hook does not run, and the locked store's storage is left untouched.</p>
   *
   * @param id the dataset identifier; must not be {@code null}
   * @return an open, leased handle to the dataset; never {@code null}
   * @throws NullPointerException if {@code id} is {@code null}
   * @throws IllegalArgumentException if this implementation cannot store a dataset under {@code id}
   * @throws IllegalStateException if a failed {@link #delete(DatasetId)} or an interrupted creation
   *     left a deletion leftover that cannot be cleared away
   * @throws UncheckedIOException if the storage of the dataset cannot be read, so that it
   *     is unknown whether the dataset exists; the storage is then left untouched
   * @throws DatasetStoreLockedException if the dataset's store is locked by another owner of
   *     the same storage
   * @throws RuntimeException if the backend fails to open or create the store for any other
   *     reason, or if the on-create hook fails; the hook's exception is passed on unchanged, and
   *     an {@link Error} it raises is passed on as well
   */
  DatasetHandle acquire(DatasetId id);

  /**
   * Shuts the dataset for {@code id} down, to evict it: shuts the backing store down and drops it
   * from the in-memory cache, <strong>without</strong> deleting its storage.
   *
   * <p>This is the eviction trigger a consumer's idle/TTL policy invokes. The
   * returned {@link DatasetShutdownOutcome} tells the policy what happened:
   * {@link DatasetShutdownOutcome#SHUT_DOWN} if the dataset was shut down,
   * {@link DatasetShutdownOutcome#STILL_LEASED} if it currently has open leases —
   * this call is then a no-op and never interrupts in-flight work, the policy is
   * expected to retry later — or {@link DatasetShutdownOutcome#NOT_OPEN} if the
   * lifecycle was not holding that dataset at all, which is not an error:
   * already evicted, never opened, and an id it has never seen all look the
   * same from here. A subsequent {@link #acquire(DatasetId)} re-opens the same
   * persisted dataset.</p>
   *
   * <p><strong>That resume guarantee holds only for a store with {@code PERSISTENT}
   * persistence.</strong> A dataset configured as {@code IN_MEMORY} has no storage to
   * resume: shutting it down discards its contents outright, and the next
   * {@link #acquire(DatasetId)} creates a fresh, empty dataset and re-runs the
   * on-create hook — the same outcome as {@link #delete(DatasetId)}. A consumer that
   * builds a generic idle/TTL eviction policy against this neutral port must treat
   * {@code shutDown} as destructive for {@code IN_MEMORY} datasets.</p>
   *
   * <p>If tearing the backing store down fails, this call exits with the backend's
   * exception instead of an outcome. The entry is dropped regardless, so a subsequent
   * {@code shutDown} for the same {@link DatasetId} reports {@link DatasetShutdownOutcome#NOT_OPEN},
   * not {@link DatasetShutdownOutcome#STILL_LEASED}.</p>
   *
   * @param id the dataset identifier; must not be {@code null}
   * @return what happened to the dataset; never {@code null}
   * @throws NullPointerException if {@code id} is {@code null}
   * @throws RuntimeException if tearing the backing store down fails; an {@link Error} is passed on as well
   */
  DatasetShutdownOutcome shutDown(DatasetId id);

  /**
   * Deletes the dataset for {@code id}, including its on-disk storage.
   *
   * <p>Unlike {@link #shutDown(DatasetId)} this is destructive: it throws if the
   * dataset still has open leases, so that a delete racing with in-flight use is
   * surfaced rather than silently corrupting an open store.</p>
   *
   * <p>Returning normally means that nothing of the dataset is left in the storage; that includes an
   * identifier there was no dataset under. If it cannot be determined whether there is anything to
   * delete, this call fails like any delete that did not finish. Storage that something other than the
   * implementation arranged, such as a link in place of a directory, is outside this promise; the
   * implementation documents what it does there.</p>
   *
   * <p>Deleting a dataset's storage need not be atomic, so this call can fail with
   * the dataset half gone. What is left over, the deletion leftover, is then no longer a dataset an
   * implementation may serve — see {@link #acquire(DatasetId)} for how that state is
   * resolved. The failure is the backend's own {@link RuntimeException}, raised
   * after the dataset has been dropped from the in-memory cache; this port does not
   * fix a more specific type, since what can go wrong depends on the storage (a
   * file-based implementation will typically raise an {@link UncheckedIOException}).
   * A caller that needs to know which identifiers are left in that state asks
   * {@link DatasetMaintenance#listDeletionLeftovers()}.</p>
   *
   * @param id the dataset identifier; must not be {@code null}
   * @throws NullPointerException if {@code id} is {@code null}
   * @throws IllegalArgumentException if this implementation cannot store a dataset under {@code id}
   * @throws IllegalStateException if the dataset has at least one open lease
   * @throws DatasetStoreLockedException if the dataset is not completely created and its store is
   *     locked by another owner of the same storage; the storage is left untouched
   * @throws RuntimeException if shutting the store down fails (its storage is then left
   *     untouched and unmarked), if it cannot be determined whether there is storage to remove,
   *     or if removing it fails, leaving the dataset half gone; an {@link Error} is passed on as well
   */
  void delete(DatasetId id);

  /**
   * Returns the identifiers of all usable datasets — both currently open and
   * those persisted but not currently held in memory.
   *
   * <p>This is an inventory a consumer can act on: a consumer may iterate the
   * listing — shut each one down, back each one up, migrate each one — without
   * keeping its own bookkeeping alongside. That is not, however, a promise that
   * every identifier named here is one {@link #acquire(DatasetId)} would open at
   * that moment; it reports what an implementation can positively rule out as
   * unusable, and an implementation may still refuse an identifier it did not rule
   * out here. What another caller does concurrently is of course not frozen by
   * this call either way.</p>
   *
   * <p>A deletion leftover, what a {@link #delete(DatasetId)} that failed part-way or a creation
   * that was interrupted left of a dataset, is one case this port does require ruling out: an identifier carrying one is
   * left out here. Whether {@link #acquire(DatasetId)} goes on to accept that
   * identifier once it has cleaned the leftover up itself is not something this
   * listing decides — only that it is not reported as usable while the leftover
   * stands. An implementation that can leave such a leftover behind names it through
   * {@link DatasetMaintenance#listDeletionLeftovers()} instead. A dataset this
   * instance is still creating is not usable yet and is named by neither listing.</p>
   *
   * <p>The listing is all-or-nothing: if the storage cannot be read, or if it cannot be
   * determined whether an identifier carries a deletion leftover, this call
   * fails rather than report that identifier as usable or drop it silently. Entries in
   * the storage that this implementation did not itself create for a dataset are not
   * reported; how reliably it tells them apart is for the implementation to document.</p>
   *
   * @return the identifiers this implementation currently reports as usable;
   *     never {@code null}
   * @throws UncheckedIOException if the storage cannot be listed, or if it cannot be
   *     determined whether an identifier carries a deletion leftover
   */
  Set<DatasetId> list();

  /**
   * Shuts every open dataset down without deleting any storage, for the end of the
   * process (a {@code @PreDestroy} hook, a test tear-down).
   *
   * <p>This belongs on the lifecycle port, not on a port of its own like
   * {@link DatasetMaintenance}: shutting down is the closing end of the lifecycle
   * that {@link #acquire(DatasetId)} opens, the same act as {@link #shutDown(DatasetId)}
   * applied to everything at once. It is not maintenance, which concerns the leftover
   * of something that went wrong.</p>
   *
   * <p>A dataset whose store is still being created by a concurrent
   * {@link #acquire(DatasetId)} is waited for and shut down with the rest, so that no
   * store is left open behind this call. Afterwards the lifecycle remains usable: a later
   * {@code acquire} of the same identifier opens the dataset again — reopening a
   * persisted one, creating an {@code IN_MEMORY} one anew.</p>
   *
   * <p><strong>Last resort — does not honour open leases.</strong> Unlike
   * {@link #shutDown(DatasetId)} and {@link #delete(DatasetId)}, this call tears every
   * store down unconditionally, including ones with an open {@link DatasetHandle};
   * such a handle keeps pointing at the shut-down store, and using it fails with a
   * {@code DatasetStorageException} on every port — it never starts the store again. Call it
   * only when the process is going down anyway, never as a substitute for releasing leases in
   * the normal course of business. Persisted storage stays untouched; the contents of an {@code IN_MEMORY} dataset are lost, as with
   * {@link #shutDown(DatasetId)}. Calling it when nothing is open is a no-op.</p>
   *
   * <p>A backing store that fails to shut down does not stop the others: every open
   * dataset is attempted, and afterwards none of them is held open any more, the
   * failed ones included.</p>
   *
   * @throws RuntimeException if tearing one or more backing stores down fails, thrown
   *     only after every store has been attempted; it is the first failure, with any
   *     further ones attached as suppressed exceptions; an {@link Error} is treated alike
   */
  void shutDownAll();
}
