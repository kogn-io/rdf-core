// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.rdf4j.shacl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.eclipse.rdf4j.sail.NotifyingSailConnection;
import org.eclipse.rdf4j.sail.SailException;
import org.eclipse.rdf4j.sail.memory.MemoryStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import io.kogn.rdf.shacl.ShaclReport;
import io.kogn.rdf.shacl.ShaclValidationException;
import io.kogn.rdf.shacl.ValidationOptions;
import io.kogn.rdf.terms.BlankNode;
import io.kogn.rdf.terms.Graph;
import io.kogn.rdf.terms.IRI;
import io.kogn.rdf.terms.RDF;
import io.kogn.rdf.terms.RDFTerm;
import io.kogn.rdf.terms.SimpleRdf;

/**
 * Valid but very long or deeply nested shapes exhaust the stack RDF4J recurses on. The caller must
 * see that as a {@link ShaclValidationException}, not as an {@link Error}. The validations run on
 * a thread with a small stack of a fixed size, so the outcome does not depend on the default.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class ShaclValidationRdf4jStackOverflowTest {

  private static final String EX = "https://example.org/";
  private static final String SH = "http://www.w3.org/ns/shacl#";
  private static final String RDF_NS = "http://www.w3.org/1999/02/22-rdf-syntax-ns#";
  private static final String XSD_NS = "http://www.w3.org/2001/XMLSchema#";
  private static final long STACK_SIZE_BYTES = 512L * 1024;
  private static final int LIST_LENGTH = 10_000;
  private static final int NESTING_DEPTH = 5_000;

  private final RDF rdf = new SimpleRdf();
  private final ShaclValidationRdf4j validation = new ShaclValidationRdf4j();

  /** Loads the backend's classes on a full stack: a class whose initializer overflows stays unusable. */
  @BeforeEach
  void loadBackend() {
    assertOrdinaryShapesStillApply();
  }

  @Test
  void longInListSurfacesAsTheNeutralValidationException() {
    final Graph shapes = personShape();
    final BlankNode property = propertyShape(shapes, ex("status"));
    shapes.add(property, sh("in"), inList(shapes, LIST_LENGTH));

    assertStackOverflowIsTranslated(shapes);
  }

  @Test
  void deeplyNestedPathSurfacesAsTheNeutralValidationException() {
    final Graph shapes = personShape();
    final BlankNode property = propertyShape(shapes, nestedInversePath(shapes, ex("knows")));
    shapes.add(property, sh("minCount"), integer("1"));

    assertStackOverflowIsTranslated(shapes);
  }

  @Test
  void deeplyNestedShapeSurfacesAsTheNeutralValidationException() {
    final Graph shapes = personShape();
    RDFTerm nested = rdf.createBlankNode();
    shapes.add((BlankNode) nested, sh("nodeKind"), sh("IRI"));
    for (int i = 0; i < NESTING_DEPTH; i++) {
      final BlankNode outer = rdf.createBlankNode();
      shapes.add(outer, sh("not"), nested);
      nested = outer;
    }
    shapes.add(ex("PersonShape"), sh("not"), nested);

    assertStackOverflowIsTranslated(shapes);
  }

  @Test
  void deeplyNestedSparqlExpressionSurfacesAsTheNeutralValidationException() {
    final Graph shapes = personShape();
    final BlankNode constraint = rdf.createBlankNode();
    shapes.add(ex("PersonShape"), sh("sparql"), constraint);
    shapes.add(constraint, sh("select"), rdf.createLiteral("SELECT $this WHERE { $this a ?type FILTER("
        + "(1+".repeat(NESTING_DEPTH) + "1" + ")".repeat(NESTING_DEPTH) + " > 0) }"));

    assertThatThrownBy(() -> validateOnSmallStack(shapes)).isInstanceOf(ShaclValidationException.class)
        .hasMessageContaining("SPARQL")
        .hasRootCauseInstanceOf(StackOverflowError.class);
    assertOrdinaryShapesStillApply();
  }

  @Test
  void cycleBelowADeeplyNestedPathIsStillDiagnosed() {
    final Graph shapes = personShape();
    final BlankNode cyclic = rdf.createBlankNode();
    shapes.add(cyclic, sh("inversePath"), cyclic);
    propertyShape(shapes, nestedInversePath(shapes, cyclic));

    assertThatThrownBy(() -> validateOnSmallStack(shapes)).isInstanceOf(ShaclValidationException.class)
        .hasMessageContaining("cyclic path");
  }

  @Test
  void stackOverflowWrappedInAnotherErrorIsTranslated() {
    final Error failure = new Error(new StackOverflowError());

    assertThatThrownBy(() -> validateWithBackendFailingWith(failure)).isInstanceOf(ShaclValidationException.class)
        .hasCause(failure);
  }

  /** A lock the overflow left behind would make the shutdown of a real store spin forever. */
  @Test
  void sailsOfARunThatOverflowedTheStackAreNotShutDown() {
    final AtomicBoolean shutDown = new AtomicBoolean();
    final ShaclValidationRdf4j failing = new ShaclValidationRdf4j(() -> new MemoryStore() {
      @Override
      public NotifyingSailConnection getConnection() {
        throw new SailException(new StackOverflowError());
      }

      @Override
      public void shutDown() {
        shutDown.set(true);
        super.shutDown();
      }
    });

    assertThatThrownBy(() -> failing.validate(data(), personShape(), ValidationOptions.defaults()))
        .isInstanceOf(ShaclValidationException.class)
        .hasMessageContaining("stack");
    assertThat(shutDown).isFalse();
  }

  @Test
  void otherErrorsAreNotTranslated() {
    final OutOfMemoryError outOfMemory = new OutOfMemoryError("simulated");
    final Error wrapped = new Error(outOfMemory);

    assertThatThrownBy(() -> validateWithBackendFailingWith(outOfMemory)).isSameAs(outOfMemory);
    assertThatThrownBy(() -> validateWithBackendFailingWith(wrapped)).isSameAs(wrapped);
  }

  private void assertStackOverflowIsTranslated(final Graph shapes) {
    assertThatThrownBy(() -> validateOnSmallStack(shapes)).isInstanceOf(ShaclValidationException.class)
        .hasRootCauseInstanceOf(StackOverflowError.class);
    assertOrdinaryShapesStillApply();
  }

  private void assertOrdinaryShapesStillApply() {
    final Graph shapes = personShape();
    final BlankNode property = propertyShape(shapes, nestedPath(shapes, ex("status")));
    shapes.add(property, sh("in"), inList(shapes, 2));

    final ShaclReport report = validation.validate(data(), shapes, ValidationOptions.defaults());

    assertThat(report.results()).hasSize(1);
  }

  private ShaclReport validateOnSmallStack(final Graph shapes) throws Throwable {
    final FutureTask<ShaclReport> run = new FutureTask<>(
        () -> validation.validate(data(), shapes, ValidationOptions.defaults()));
    new Thread(null, run, "small-stack", STACK_SIZE_BYTES).start();
    try {
      return run.get();
    } catch (ExecutionException e) {
      throw e.getCause();
    }
  }

  private void validateWithBackendFailingWith(final Error failure) {
    final ShaclValidationRdf4j failing = new ShaclValidationRdf4j(() -> new MemoryStore() {
      @Override
      public NotifyingSailConnection getConnection() {
        throw failure;
      }
    });
    failing.validate(data(), personShape(), ValidationOptions.defaults());
  }

  /** bob has a status no {@link #inList list} holds. */
  private Graph data() {
    final Graph data = rdf.createGraph();
    data.add(ex("bob"), a(), ex("Person"));
    data.add(ex("bob"), ex("status"), rdf.createLiteral("unlisted"));
    return data;
  }

  private Graph personShape() {
    final Graph shapes = rdf.createGraph();
    shapes.add(ex("PersonShape"), a(), sh("NodeShape"));
    shapes.add(ex("PersonShape"), sh("targetClass"), ex("Person"));
    return shapes;
  }

  private BlankNode propertyShape(final Graph shapes, final RDFTerm path) {
    final BlankNode property = rdf.createBlankNode();
    shapes.add(ex("PersonShape"), sh("property"), property);
    shapes.add(property, sh("path"), path);
    return property;
  }

  /** {@code ^(^path)}, which selects the same values as {@code path}. */
  private RDFTerm nestedPath(final Graph shapes, final RDFTerm path) {
    return inverse(shapes, inverse(shapes, path));
  }

  private RDFTerm nestedInversePath(final Graph shapes, final RDFTerm innermost) {
    RDFTerm path = innermost;
    for (int i = 0; i < NESTING_DEPTH; i++) {
      path = inverse(shapes, path);
    }
    return path;
  }

  private BlankNode inverse(final Graph shapes, final RDFTerm path) {
    final BlankNode node = rdf.createBlankNode();
    shapes.add(node, sh("inversePath"), path);
    return node;
  }

  private RDFTerm inList(final Graph shapes, final int length) {
    RDFTerm rest = rdf.createIRI(RDF_NS + "nil");
    for (int i = 0; i < length; i++) {
      final BlankNode cell = rdf.createBlankNode();
      shapes.add(cell, rdf.createIRI(RDF_NS + "first"), rdf.createLiteral("status-" + i));
      shapes.add(cell, rdf.createIRI(RDF_NS + "rest"), rest);
      rest = cell;
    }
    return rest;
  }

  private RDFTerm integer(final String value) {
    return rdf.createLiteral(value, rdf.createIRI(XSD_NS + "integer"));
  }

  private IRI ex(final String local) {
    return rdf.createIRI(EX + local);
  }

  private IRI sh(final String local) {
    return rdf.createIRI(SH + local);
  }

  private IRI a() {
    return rdf.createIRI(RDF_NS + "type");
  }
}
