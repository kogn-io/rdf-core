// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.rdf4j;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.eclipse.rdf4j.model.Literal;
import org.eclipse.rdf4j.model.impl.LinkedHashModel;
import org.eclipse.rdf4j.model.impl.SimpleValueFactory;
import org.eclipse.rdf4j.model.util.Values;
import org.junit.jupiter.api.Test;

/**
 * An RDF 1.2 directional language string has no counterpart in the port data model; the wrappers
 * reject it when they are created instead of dropping the direction.
 */
class RDF4JDirectionalLiteralTest {

  private static final String EX = "http://example.org/";

  private static Literal directional() {
    return SimpleValueFactory.getInstance().createLiteral("x", "en", Literal.BaseDirection.LTR);
  }

  @Test
  void literalIsRejectedOnCreation() {
    assertThatThrownBy(() -> new RDF4JLiteral(directional())).isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("directional language string");
  }

  @Test
  void tripleIsRejectedOnCreation() {
    assertThatThrownBy(() -> new RDF4JTriple(Values.iri(EX + "s"), Values.iri(EX + "p"), directional()))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("directional language string");
  }

  @Test
  void graphOverAModelHoldingOneIsRejectedWhenStreamed() {
    final LinkedHashModel model = new LinkedHashModel();
    model.add(Values.iri(EX + "s"), Values.iri(EX + "p"), directional());
    final RDF4JGraph graph = new RDF4JGraph(model);

    assertThatThrownBy(() -> graph.stream().toList()).isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("directional language string");
  }
}
