// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.rdf4j.dataset;

import org.eclipse.rdf4j.model.util.Values;
import org.eclipse.rdf4j.rio.turtle.TurtleUtil;

/**
 * The one rule for a prefix declaration, shared by export and import, so that what
 * {@link GraphImportRdf4j} reports is what {@link GraphExportRdf4j} accepts.
 */
final class Prefixes {

  private Prefixes() {
  }

  /**
   * Checks a prefix declaration.
   *
   * @param prefix the prefix name without the colon
   * @param namespace the namespace IRI
   * @throws IllegalArgumentException if the prefix name is not valid or the namespace not an absolute IRI
   */
  static void requireValid(final String prefix, final String namespace) {
    if (!isValidName(prefix)) {
      throw new IllegalArgumentException("not a valid prefix name: '" + prefix + "'");
    }
    try {
      Values.iri(namespace);
    } catch (final IllegalArgumentException e) {
      throw new IllegalArgumentException(
          "the namespace of prefix '" + prefix + "' is not an absolute IRI: '" + namespace + "'", e);
    }
  }

  /**
   * Checks a prefix name against the production {@code PN_PREFIX} of Turtle, or for being empty.
   * RDF4J's own {@code TurtleUtil.isPN_PREFIX} is not used: it refuses valid names holding a dot
   * ({@code a.b}) or a character outside the Basic Multilingual Plane.
   */
  private static boolean isValidName(final String prefix) {
    if (prefix.isEmpty()) {
      return true;
    }
    return TurtleUtil.isPN_CHARS_BASE(prefix.codePointAt(0)) && !prefix.endsWith(".")
        && prefix.codePoints().allMatch(c -> TurtleUtil.isPN_CHARS(c) || c == '.');
  }
}
