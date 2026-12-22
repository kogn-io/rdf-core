// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.dataset.hosting;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class DatasetIdTest {

  @Test
  void nonBlankValueIsAccepted() {
    DatasetId id = new DatasetId("dataset-1");

    assertThat(id.value()).isEqualTo("dataset-1");
  }

  @Test
  void nullValueIsRejected() {
    assertThatThrownBy(() -> new DatasetId(null)).isExactlyInstanceOf(NullPointerException.class);
  }

  @Test
  void emptyValueIsRejected() {
    assertThatThrownBy(() -> new DatasetId("")).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void blankValueIsRejected() {
    assertThatThrownBy(() -> new DatasetId("  ")).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void idsWithTheSameValueAreEqual() {
    assertThat(new DatasetId("dataset-1")).isEqualTo(new DatasetId("dataset-1"));
  }

  @Test
  void unpairedSurrogateIsRejected() {
    // UTF-8 has no encoding for either of these; a lenient encoder replaces both by '?', so that the two
    // distinct ids would come out as one
    assertThatThrownBy(() -> new DatasetId("a\uD800b")).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new DatasetId("a\uDC00b")).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new DatasetId("a\uDC00\uD800b")).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void surrogatePairIsAccepted() {
    assertThat(new DatasetId("a\uD83D\uDE00b").value()).isEqualTo("a\uD83D\uDE00b");
  }
}
