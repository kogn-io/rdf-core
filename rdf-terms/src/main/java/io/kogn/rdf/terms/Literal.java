// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.terms;

import java.util.Optional;

/**
 * Represents a Literal value in RDF.
 *
 * <p>Literals contain textual or numeric values and may have an associated language tag
 * or datatype IRI.</p>
 *
 * <h2>Equality</h2>
 *
 * <p>Equality is defined component-wise and is independent of the implementing class.
 * Following the <a href="https://commons.apache.org/proper/commons-rdf/">Commons RDF</a>
 * contract, an implementation's {@link Object#equals(Object)} <strong>must</strong>
 * return {@code true} if and only if the other object is also a {@code Literal} and all
 * three of the following hold:</p>
 *
 * <ul>
 *   <li>their {@link #getLexicalForm()} are equal {@link String}s;</li>
 *   <li>their {@link #getDatatype()} IRIs are equal (see {@link IRI});</li>
 *   <li>their {@link #getLanguageTag()} are equal {@link java.util.Optional}s — both
 *       absent, or both present and equal. A language tag is
 *       lower case ({@link java.util.Locale#ROOT}), so tags that differ only in case
 *       name the same literal: an implementation returns the lower-case form from
 *       {@link #getLanguageTag()} and compares the tags case-insensitively
 *       (RDF 1.1 Concepts: the value space of language tags is lower case).</li>
 * </ul>
 *
 * <p>{@link Object#hashCode()} <strong>must</strong> equal
 * {@code java.util.Objects.hash(getLexicalForm(), getDatatype(), getLanguageTag())}, with the
 * language tag as the {@link java.util.Optional} in lower case that {@link #getLanguageTag()}
 * returns. The formula is fixed, not only the components: equal literals of different
 * implementations share a hash code only if both compute it the same way, and a hash-based
 * {@link Graph} finds a triple only then.</p>
 */
public interface Literal extends RDFTerm {

  /**
   * Returns the lexical form of the literal (the actual string value).
   *
   * @return the lexical form
   */
  String getLexicalForm();

  /**
   * Returns the datatype IRI of this literal.
   *
   * @return the datatype IRI (e.g., xsd:string, xsd:integer)
   */
  IRI getDatatype();

  /**
   * Returns the language tag if present.
   *
   * @return Optional containing the language tag in lower case (e.g., "en", "de", "en-gb"), or empty if
   *     not present
   */
  Optional<String> getLanguageTag();
}
