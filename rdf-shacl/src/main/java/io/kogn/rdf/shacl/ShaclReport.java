// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.shacl;

import java.util.List;
import java.util.Objects;

/**
 * The outcome of validating a data graph against a set of SHACL shapes.
 *
 * <p>Only {@link Severity#VIOLATION} results affect {@link #conforms()}:
 * {@code sh:Warning} and {@code sh:Info} results are carried in {@link #results()} for
 * inspection but never make an otherwise-conforming report fail.</p>
 *
 * @param conforms {@code true} if and only if no {@link ShaclResult} in {@link #results()} has
 *     {@link Severity#VIOLATION} severity
 * @param results the reported results, one per {@code sh:ValidationResult}; never
 *     {@code null}, possibly empty
 */
public record ShaclReport(boolean conforms, List<ShaclResult> results) {

  /**
   * Validates and defensively copies the report.
   *
   * @throws NullPointerException if {@code results} is {@code null} or contains {@code null}
   * @throws IllegalArgumentException if {@code conforms} is {@code true} while {@code results}
   *     contains a {@link Severity#VIOLATION}, or {@code false} while it contains none
   */
  public ShaclReport {
    Objects.requireNonNull(results, "results must not be null");
    results = List.copyOf(results);
    final boolean violated = results.stream().anyMatch(result -> result.severity() == Severity.VIOLATION);
    if (conforms && violated) {
      throw new IllegalArgumentException("conforms must be false when results contain a VIOLATION");
    }
    if (!conforms && !violated) {
      throw new IllegalArgumentException("conforms must be true when results contain no VIOLATION");
    }
  }
}
