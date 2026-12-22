// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.dataset.hosting;

import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * Opaque identifier for a dataset within a {@link DatasetLifecycle}.
 *
 * <p>The {@code value} is an <em>opaque</em> key — it identifies a dataset but
 * carries no structural meaning. In particular it is <strong>not</strong> a
 * file-system path: implementations that persist to disk must map the id to a
 * storage location through their own (sanitising) scheme and must never treat
 * the raw value as a path, so that values such as {@code "../etc"} cannot escape
 * the configured storage root.</p>
 *
 * <p>Any non-blank string of well-formed Unicode is a valid id; callers that key datasets by
 * {@code UUID} simply pass {@code uuid.toString()}. A string with an unpaired surrogate is not
 * well-formed: it has no UTF-8 encoding, so a storage scheme that encodes the id could not keep two
 * such ids apart.</p>
 *
 * <p>This type sets no upper length, but an implementation may: the RDF4J implementation,
 * {@code DatasetLifecycleRdf4j}, keeps a {@code PERSISTENT} dataset in a directory named after its id
 * and accepts at most 191 bytes of UTF-8 for it — 191 ASCII characters, fewer if the id holds other
 * ones. {@link DatasetLifecycle} documents how an id an implementation cannot store is refused.</p>
 *
 * @param value the identifier; must not be {@code null}, blank or malformed Unicode
 */
public record DatasetId(String value) {

  /**
   * Validates the identifier.
   *
   * @throws NullPointerException if {@code value} is {@code null}
   * @throws IllegalArgumentException if {@code value} is blank, or holds an unpaired surrogate
   */
  public DatasetId {
    Objects.requireNonNull(value, "datasetId value must not be null");
    if (value.isBlank()) {
      throw new IllegalArgumentException("datasetId value must not be blank");
    }
    if (!StandardCharsets.UTF_8.newEncoder().canEncode(value)) {
      throw new IllegalArgumentException("datasetId value must be well-formed Unicode, without unpaired surrogates");
    }
  }
}
