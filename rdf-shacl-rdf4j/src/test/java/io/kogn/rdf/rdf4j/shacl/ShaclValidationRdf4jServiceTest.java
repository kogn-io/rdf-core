// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.rdf4j.shacl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import io.kogn.rdf.shacl.ShaclReport;
import io.kogn.rdf.shacl.ShaclValidationException;
import io.kogn.rdf.shacl.ValidationOptions;
import io.kogn.rdf.terms.BlankNode;
import io.kogn.rdf.terms.Graph;
import io.kogn.rdf.terms.IRI;
import io.kogn.rdf.terms.RDF;
import io.kogn.rdf.terms.SimpleRdf;

/**
 * A SPARQL query in the shapes graph must not make the validator open a network connection: a
 * query that holds a {@code SERVICE} call ends the validation with a
 * {@link ShaclValidationException}, wherever the call sits in the query, whether or not it is
 * {@code SILENT} and whether or not the data would lead the evaluation to it. The endpoint is a local server that
 * counts the connections made to it.
 */
class ShaclValidationRdf4jServiceTest {

  private static final String EX = "https://example.org/";
  private static final String SH = "http://www.w3.org/ns/shacl#";
  private static final String RDF_NS = "http://www.w3.org/1999/02/22-rdf-syntax-ns#";

  private final RDF rdf = new SimpleRdf();
  private final ShaclValidationRdf4j validation = new ShaclValidationRdf4j();
  private ConnectionCountingServer server;

  /** Where in a query the {@code SERVICE} call sits; {@code %1$s} is the call without its body. */
  enum ServicePlacement {
    ALONE("%1$s { $this ?p ?o }"), //
    JOINED("$this a ?type . %1$s { $this ?p ?o }"), //
    WITHOUT_FREE_VARIABLES("%1$s { $this a <https://example.org/Person> }"), //
    IN_OPTIONAL("$this a ?type . OPTIONAL { %1$s { $this ?p ?o } }"), //
    IN_UNION("{ $this <https://example.org/none> ?o } UNION { %1$s { $this ?p ?o } }"), //
    IN_MINUS("$this a ?type . MINUS { %1$s { $this ?p ?o } }"), //
    IN_SUBSELECT("$this a ?type . { SELECT ?this WHERE { %1$s { ?this ?p ?o } } }"), //
    IN_FILTER_EXISTS("$this a ?type . FILTER EXISTS { %1$s { $this ?p ?o } }"), //
    IN_FILTER_NOT_EXISTS("$this a ?type . FILTER NOT EXISTS { %1$s { $this ?p ?o } }"), //
    IN_ERROR_SWALLOWING_FUNCTION(
        "$this a ?type . BIND(COALESCE(EXISTS { %1$s { $this ?p ?o } }, false) AS ?b) FILTER(?b)"), //
    BEHIND_A_PATTERN_WITHOUT_A_MATCH("$this <https://example.org/none> ?none . %1$s { $this ?p ?o }"), //
    IN_ANOTHER_SERVICE("%1$s { %1$s { $this ?p ?o } }");

    private final String pattern;

    ServicePlacement(final String pattern) {
      this.pattern = pattern;
    }

    String query(final String serviceCall) {
      return "SELECT $this WHERE { " + pattern.formatted(serviceCall) + " }";
    }
  }

  /** Endpoints that are no IRI, which RDF4J turns down before it asks for the service. */
  enum UnusableEndpoint {
    LITERAL_FROM_THE_DATA("$this <https://example.org/endpointLiteral> ?e"), //
    LITERAL("BIND(\"http://127.0.0.1:1/sparql\" AS ?e)"), //
    BLANK_NODE("BIND(BNODE() AS ?e)"), //
    INVALID_IRI("BIND(IRI(\"no scheme\") AS ?e)"), //
    UNBOUND_VARIABLE("");

    private final String binding;

    UnusableEndpoint(final String binding) {
      this.binding = binding;
    }
  }

  static Stream<Arguments> unusableEndpointInEveryCarrier() {
    return Stream.of(UnusableEndpoint.values())
        .flatMap(endpoint -> Stream.of(QueryCarrier.values())
            .flatMap(carrier -> Stream.of("SERVICE", "SERVICE SILENT")
                .map(keyword -> Arguments.of(endpoint, carrier, keyword))));
  }

  /** The place in a shapes graph that carries the query. */
  enum QueryCarrier {
    NODE_SHAPE_CONSTRAINT, PROPERTY_SHAPE_CONSTRAINT, SPARQL_TARGET
  }

  static Stream<Arguments> serviceInEveryPlacementAndCarrier() {
    return Stream.of(ServicePlacement.values())
        .flatMap(placement -> Stream.of(QueryCarrier.values())
            .flatMap(carrier -> Stream.of("SERVICE", "SERVICE SILENT")
                .map(keyword -> Arguments.of(placement, carrier, keyword))));
  }

  static Stream<Arguments> focusNodeAsEndpointInEveryPlacement() {
    return Stream.of(ServicePlacement.values())
        .flatMap(placement -> Stream.of("endpoint", "endpointLiteral", "endpointBlankNode")
            .flatMap(property -> Stream.of("SERVICE", "SERVICE SILENT")
                .map(keyword -> Arguments.of(placement, property, keyword))));
  }

  @BeforeEach
  void startServer() throws IOException {
    server = new ConnectionCountingServer();
  }

  @AfterEach
  void closeServer() throws IOException {
    server.close();
  }

  @ParameterizedTest
  @MethodSource("serviceInEveryPlacementAndCarrier")
  void serviceCallIsRefusedWithoutAConnection(final ServicePlacement placement, final QueryCarrier carrier,
      final String keyword) throws IOException {
    final String query = placement.query(keyword + " <" + server.endpoint() + ">");

    assertRefused(shapesWith(carrier, query), ValidationOptions.defaults());
  }

  /**
   * RDF4J binds {@code $this} before it evaluates a query, so a focus node that is a literal or a
   * blank node becomes a constant endpoint no service can exist for.
   */
  @ParameterizedTest
  @MethodSource("focusNodeAsEndpointInEveryPlacement")
  void focusNodeAsEndpointIsRefusedWhateverItIs(final ServicePlacement placement, final String targetedProperty,
      final String keyword) throws IOException {
    final Graph shapes = rdf.createGraph();
    final BlankNode constraint = rdf.createBlankNode();
    shapes.add(ex("EndpointShape"), a(), sh("NodeShape"));
    shapes.add(ex("EndpointShape"), sh("targetObjectsOf"), ex(targetedProperty));
    shapes.add(ex("EndpointShape"), sh("sparql"), constraint);
    shapes.add(constraint, sh("select"), rdf.createLiteral(placement.query(keyword + " $this")));

    assertRefusedNamingService(shapes, ValidationOptions.defaults());
    assertThat(server.stopAndCount()).isZero();
  }

  @ParameterizedTest
  @EnumSource(QueryCarrier.class)
  void endpointTakenFromTheDataIsRefusedWithoutAConnection(final QueryCarrier carrier) throws IOException {
    final String query = "SELECT $this WHERE { $this <https://example.org/endpoint> ?e . SERVICE SILENT ?e { $this ?p ?o } }";

    assertRefusedNamingService(shapesWith(carrier, query), ValidationOptions.defaults());
    assertThat(server.stopAndCount()).isZero();
  }

  @ParameterizedTest
  @MethodSource("unusableEndpointInEveryCarrier")
  void serviceCallWithAnEndpointThatIsNoIRIIsRefusedToo(final UnusableEndpoint endpoint, final QueryCarrier carrier,
      final String keyword) {
    final String query = "SELECT $this WHERE { $this a ?type . " + endpoint.binding + " " + keyword
        + " ?e { $this ?p ?o } }";

    assertRefusedNamingService(shapesWith(carrier, query), ValidationOptions.defaults());
  }

  @Test
  void anEndpointThatIsNoIRIDoesNotTurnIntoAConformingReport() {
    final String call = "$this <https://example.org/endpointLiteral> ?e";
    final String query = "SELECT $this WHERE { " + call + " MINUS { " + call
        + " . SERVICE SILENT ?e { $this ?p ?o } } }";

    assertRefusedNamingService(shapesWith(QueryCarrier.NODE_SHAPE_CONSTRAINT, query), ValidationOptions.defaults());
  }

  /** The data has no named graph, so whatever a {@code GRAPH} pattern holds, it matches nothing. */
  @Test
  void graphPatternsKeepTheirMeaning() {
    final Graph shapes = shapesWith(QueryCarrier.NODE_SHAPE_CONSTRAINT,
        "SELECT $this WHERE { $this a ?type . GRAPH ?g { BIND(1 AS ?one) } }");

    final ShaclReport report = validation.validate(data(), shapes, ValidationOptions.defaults());

    assertThat(report.results()).isEmpty();
  }

  @ParameterizedTest
  @EnumSource(QueryCarrier.class)
  void serviceCallIsRefusedUnderSubClassReasoningToo(final QueryCarrier carrier) throws IOException {
    final String query = ServicePlacement.JOINED.query("SERVICE SILENT <" + server.endpoint() + ">");

    assertRefused(shapesWith(carrier, query), new ValidationOptions(true));
  }

  @Test
  void aRefusedServiceCallDoesNotAffectTheNextValidation() {
    final Graph refused = shapesWith(QueryCarrier.NODE_SHAPE_CONSTRAINT,
        ServicePlacement.ALONE.query("SERVICE SILENT <" + server.endpoint() + ">"));
    final Graph local = shapesWith(QueryCarrier.NODE_SHAPE_CONSTRAINT, "SELECT $this WHERE { $this a ?type }");
    assertThatThrownBy(() -> validation.validate(data(), refused, ValidationOptions.defaults()))
        .isInstanceOf(ShaclValidationException.class);

    final ShaclReport report = validation.validate(data(), local, ValidationOptions.defaults());

    assertThat(report.results()).hasSize(1);
  }

  private void assertRefused(final Graph shapes, final ValidationOptions options) throws IOException {
    assertThatThrownBy(() -> validation.validate(data(), shapes, options)).isInstanceOf(ShaclValidationException.class)
        .hasMessageContaining("SERVICE")
        .hasMessageContaining(server.endpoint());
    assertThat(server.stopAndCount()).isZero();
  }

  private void assertRefusedNamingService(final Graph shapes, final ValidationOptions options) {
    assertThatThrownBy(() -> validation.validate(data(), shapes, options)).isInstanceOf(ShaclValidationException.class)
        .hasMessageContaining("calls SERVICE");
  }

  private Graph data() {
    final Graph data = rdf.createGraph();
    data.add(ex("bob"), a(), ex("Person"));
    data.add(ex("bob"), ex("endpoint"), rdf.createIRI(server.endpoint()));
    data.add(ex("bob"), ex("endpointLiteral"), rdf.createLiteral(server.endpoint()));
    data.add(ex("bob"), ex("endpointBlankNode"), rdf.createBlankNode());
    return data;
  }

  private Graph shapesWith(final QueryCarrier carrier, final String query) {
    final Graph shapes = rdf.createGraph();
    final IRI shape = ex("PersonShape");
    final BlankNode carrierNode = rdf.createBlankNode();
    shapes.add(shape, a(), sh("NodeShape"));
    shapes.add(carrierNode, sh("select"), rdf.createLiteral(query));
    switch (carrier) {
    case NODE_SHAPE_CONSTRAINT -> {
      shapes.add(shape, sh("targetClass"), ex("Person"));
      shapes.add(shape, sh("sparql"), carrierNode);
    }
    case PROPERTY_SHAPE_CONSTRAINT -> {
      final BlankNode property = rdf.createBlankNode();
      shapes.add(shape, sh("targetClass"), ex("Person"));
      shapes.add(shape, sh("property"), property);
      shapes.add(property, sh("path"), ex("name"));
      shapes.add(property, sh("sparql"), carrierNode);
    }
    case SPARQL_TARGET -> {
      shapes.add(shape, sh("target"), carrierNode);
      shapes.add(carrierNode, a(), sh("SPARQLTarget"));
      shapes.add(shape, sh("nodeKind"), sh("Literal"));
    }
    }
    return shapes;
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
