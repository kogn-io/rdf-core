// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.dataset.hosting;

import java.util.Set;

/**
 * Maintenance of deletion leftovers: find the identifiers that carry what a failed
 * {@link DatasetLifecycle#delete(DatasetId)} or an interrupted creation left behind, and clear it away.
 *
 * <p>A delete can fail with the dataset half gone, and a process can die with a dataset half created,
 * its on-create hook not finished. Either way what is left is no dataset and only good for being
 * deleted: a <em>deletion leftover</em>.
 * {@link DatasetLifecycle} then refuses the identifier and leaves it out of
 * {@link DatasetLifecycle#list()}, so through that port the
 * leftover is invisible, and the only way to retry the cleanup is an
 * {@link DatasetLifecycle#acquire(DatasetId) acquire} — which, once the cleanup succeeds,
 * creates and seeds a new dataset. This port is for a caller that has to account for the leftover
 * instead: a deletion obligation it must meet, a maintenance run.</p>
 *
 * <p>It is a port of its own rather than more methods on {@link DatasetLifecycle}: clearing up
 * a deletion leftover is maintenance, not working with a dataset, and a consumer that never runs
 * maintenance never sees it (see ADR-0018). An implementation of {@link DatasetLifecycle} that can
 * leave a deletion leftover behind implements this port alongside it, and both views must be taken from the
 * same instance — they describe one pool of datasets.</p>
 */
public interface DatasetMaintenance {

  /**
   * Returns the identifiers that carry nothing but a deletion leftover, what a
   * failed {@link DatasetLifecycle#delete(DatasetId)} or an interrupted creation left behind.
   *
   * <p>{@link DatasetLifecycle#acquire(DatasetId)} never opens what is under these identifiers — it
   * refuses them, or creates the dataset anew — and {@link DatasetLifecycle#list()} leaves them out;
   * the two listings never overlap. A dataset that is still being created, by this instance or by
   * another owner of the same storage, is in neither. What another caller does concurrently is not frozen by this call.</p>
   *
   * <p>The result is all-or-nothing: if the storage cannot be read, this call fails rather than
   * return a partial set, which a caller could not tell from a complete one.</p>
   *
   * @return the identifiers carrying a deletion leftover; never {@code null}
   * @throws RuntimeException if the storage cannot be read
   */
  Set<DatasetId> listDeletionLeftovers();

  /**
   * Clears away the deletion leftover under {@code id}, what a failed
   * {@link DatasetLifecycle#delete(DatasetId)} or an interrupted creation left behind, creating
   * nothing in its place.
   *
   * <p>Afterwards the identifier is an unknown one again: the next
   * {@link DatasetLifecycle#acquire(DatasetId)} creates and seeds a fresh dataset, as for any
   * identifier never seen before.</p>
   *
   * <p>This call only ever removes a deletion leftover. An intact dataset under {@code id} — open or merely
   * persisted — is refused with an {@link IllegalStateException} and left alone: getting rid of a
   * dataset is {@link DatasetLifecycle#delete(DatasetId)}, the one path that guards against open
   * leases. An identifier carrying neither a dataset nor a deletion leftover is not an error; it is reported as
   * {@link DatasetCleanupOutcome#NOTHING_TO_CLEAR}.</p>
   *
   * <p>If the cleanup fails again, this call exits with the backend's exception and the identifier
   * stays barred, still named by {@link #listDeletionLeftovers()}; the caller may retry later.</p>
   *
   * @param id the dataset identifier; must not be {@code null}
   * @return what was done under {@code id}; never {@code null}
   * @throws NullPointerException if {@code id} is {@code null}
   * @throws IllegalArgumentException if this implementation cannot store a dataset under {@code id}
   * @throws IllegalStateException if {@code id} names an intact dataset, or something the
   *     implementation cannot tell from one; {@link DatasetLifecycle#delete(DatasetId)} removes either
   * @throws DatasetStoreLockedException if another owner of the same storage is still creating or
   *     deleting the dataset; its storage is left untouched
   * @throws RuntimeException if clearing the leftover fails, or if it cannot be determined what is
   *     stored under {@code id}
   */
  DatasetCleanupOutcome clearDeletionLeftover(DatasetId id);
}
