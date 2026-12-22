// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.rdf4j.shacl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import io.kogn.rdf.shacl.Severity;
import io.kogn.rdf.shacl.ShaclReport;
import io.kogn.rdf.shacl.ShaclResult;
import io.kogn.rdf.shacl.ShaclValidationException;
import io.kogn.rdf.shacl.ValidationOptions;
import io.kogn.rdf.terms.BlankNode;
import io.kogn.rdf.terms.Graph;
import io.kogn.rdf.terms.IRI;
import io.kogn.rdf.terms.RDF;
import io.kogn.rdf.terms.RDFList;
import io.kogn.rdf.terms.SimpleRdf;
import io.kogn.rdf.terms.vocab.VocabRdf;
import io.kogn.rdf.terms.vocab.VocabXsd;

/**
 * Whatever severities the backend reports, a run ends in a report whose {@code conforms} fits its
 * results, although RDF4J itself calls data with a mere warning non-conforming. A shape that
 * refers to itself ends in no report at all.
 */
class ShaclValidationRdf4jReportTest {

  private static final String EX = "https://example.org/";
  private static final String SH = "http://www.w3.org/ns/shacl#";

  private final RDF rdf = new SimpleRdf();
  private final ShaclValidationRdf4j validation = new ShaclValidationRdf4j();

  /** The way a shape refers back to itself. */
  enum Recursion {
    NODE, NOT, AND, OR, NODE_OF_A_PROPERTY, QUALIFIED_VALUE_SHAPE, OVER_A_SECOND_SHAPE
  }

  static List<List<String>> severityCombinations() {
    return List.of(List.of(), List.of("Info"), List.of("Warning"), List.of("Warning", "Info"), List.of("Violation"),
        List.of("Warning", "Violation"), List.of("Info", "Warning", "Violation"));
  }

  @ParameterizedTest
  @MethodSource("severityCombinations")
  void conformsUnlessAResultIsAViolation(final List<String> severities) {
    final Graph shapes = rdf.createGraph();
    for (final String severity : severities) {
      final IRI shape = targetedShape(shapes, severity + "Shape");
      final BlankNode property = rdf.createBlankNode();
      shapes.add(shape, sh("property"), property);
      shapes.add(property, sh("path"), ex("name"));
      shapes.add(property, sh("minCount"), rdf.createLiteral("1", VocabXsd.INTEGER));
      shapes.add(property, sh("severity"), sh(severity));
    }

    final ShaclReport report = validation.validate(data(), shapes, ValidationOptions.defaults());

    assertThat(report.results()).extracting(ShaclResult::severity)
        .containsExactlyInAnyOrderElementsOf(
            severities.stream().map(severity -> Severity.valueOf(severity.toUpperCase(Locale.ROOT))).toList());
    assertThat(report.conforms()).isEqualTo(!severities.contains("Violation"));
  }

  @ParameterizedTest
  @EnumSource(Recursion.class)
  void aRecursiveShapeSurfacesAsTheNeutralValidationException(final Recursion recursion) {
    final Graph shapes = rdf.createGraph();
    final IRI shape = targetedShape(shapes, "Shape");
    switch (recursion) {
    case NODE -> shapes.add(shape, sh("node"), shape);
    case NOT -> shapes.add(shape, sh("not"), shape);
    case AND -> shapes.add(shape, sh("and"), listOf(shapes, shape));
    case OR -> shapes.add(shape, sh("or"), listOf(shapes, shape));
    case NODE_OF_A_PROPERTY -> shapes.add(propertyOf(shapes, shape), sh("node"), shape);
    case QUALIFIED_VALUE_SHAPE -> {
      final BlankNode property = propertyOf(shapes, shape);
      shapes.add(property, sh("qualifiedValueShape"), shape);
      shapes.add(property, sh("qualifiedMinCount"), rdf.createLiteral("1", VocabXsd.INTEGER));
    }
    case OVER_A_SECOND_SHAPE -> {
      shapes.add(shape, sh("node"), ex("Other"));
      shapes.add(ex("Other"), VocabRdf.TYPE, sh("NodeShape"));
      shapes.add(ex("Other"), sh("node"), shape);
    }
    }

    assertThatThrownBy(() -> validation.validate(data(), shapes, ValidationOptions.defaults()))
        .isInstanceOf(ShaclValidationException.class);
  }

  /** The recursion is in the data here, not in the shapes: a node that knows itself is checked as any other. */
  @Test
  void aCycleInTheDataIsNoRecursiveShape() {
    final Graph shapes = rdf.createGraph();
    final BlankNode property = propertyOf(shapes, targetedShape(shapes, "Shape"));
    shapes.add(property, sh("node"), ex("Other"));
    shapes.add(ex("Other"), VocabRdf.TYPE, sh("NodeShape"));

    assertThat(validation.validate(data(), shapes, ValidationOptions.defaults()).conforms()).isTrue();
  }

  private Graph data() {
    final Graph data = rdf.createGraph();
    data.add(ex("bob"), ex("knows"), ex("bob"));
    return data;
  }

  private IRI targetedShape(final Graph shapes, final String local) {
    final IRI shape = ex(local);
    shapes.add(shape, VocabRdf.TYPE, sh("NodeShape"));
    shapes.add(shape, sh("targetNode"), ex("bob"));
    return shape;
  }

  private BlankNode propertyOf(final Graph shapes, final IRI shape) {
    final BlankNode property = rdf.createBlankNode();
    shapes.add(shape, sh("property"), property);
    shapes.add(property, sh("path"), ex("knows"));
    return property;
  }

  private BlankNode listOf(final Graph shapes, final IRI... items) {
    final RDFList list = rdf.createRDFList(Arrays.asList(items));
    list.graph().stream().forEach(shapes::add);
    return list.head();
  }

  private IRI ex(final String local) {
    return rdf.createIRI(EX + local);
  }

  private IRI sh(final String local) {
    return rdf.createIRI(SH + local);
  }
}
