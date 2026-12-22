// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.rdf4j.shacl;

import static io.kogn.rdf.rdf4j.shacl.TurtleGraphs.EX;
import static io.kogn.rdf.rdf4j.shacl.TurtleGraphs.graph;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.InputStream;
import java.util.Objects;

import org.eclipse.rdf4j.rio.RDFFormat;
import org.eclipse.rdf4j.rio.Rio;
import org.eclipse.rdf4j.sail.shacl.ShaclValidator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import io.kogn.rdf.shacl.ShaclReport;
import io.kogn.rdf.shacl.ShaclResult;
import io.kogn.rdf.shacl.ShaclValidationException;
import io.kogn.rdf.shacl.ValidationOptions;
import io.kogn.rdf.terms.Graph;
import io.kogn.rdf.terms.SimpleRdf;

/**
 * A shapes graph is either evaluated in full or rejected. RDF4J accepts what it does not know and
 * reports conformance, so every construct outside SHACL Core and {@code sh:sparql} it ignores must
 * end in a {@link ShaclValidationException} naming it, while terms that ask for no validation must
 * not get in the way.
 */
class ShaclValidationRdf4jFullEvaluationTest {

  private static final String SH = "http://www.w3.org/ns/shacl#";
  private static final String DASH = "http://datashapes.org/dash#";
  private static final String RSX = "http://rdf4j.org/shacl-extensions#";

  /** A constraint {@code ex:bob} violates, to tell a shape that fires from one that does not. */
  private static final String NAME_REQUIRED = " sh:property [ sh:path ex:name ; sh:minCount 1 ] ";

  /** Two ontologies declaring the same prefix, one with a namespace typed {@code xsd:anyURI}. */
  private static final String TWO_DECLARATIONS = """
      ex:o1 sh:declare [ sh:prefix "ex" ; sh:namespace "https://example.org/" ] .
      ex:o2 sh:declare [ sh:prefix "ex" ; sh:namespace "https://example.org/"^^xsd:anyURI ] .
      """;

  private final ShaclValidationRdf4j validation = new ShaclValidationRdf4j();

  private final Graph person = graph("ex:bob a ex:Person ; ex:knows ex:alice .");

  @ParameterizedTest
  @ValueSource(strings = {"js", "jsValidator", "expression", "values", "entailment", "noSuchTerm"})
  void shaclPredicateTheBackendDoesNotEvaluateIsRejected(final String local) {
    assertRejected("ex:S sh:targetClass ex:Person ; sh:" + local + " ex:value .", SH + local);
  }

  @Test
  void entailmentRegimeOnAnOntologyIsRejected() {
    assertRejected("ex:shapes a owl:Ontology ; sh:entailment sh:Rules . ex:S sh:targetClass ex:Person .",
        SH + "entailment");
  }

  @ParameterizedTest
  @ValueSource(strings = {"closedByTypes true", "coExistsWith ex:name", "hasValueIn ( ex:carol )",
      "hasValueWithClass ex:Person", "indexed true", "nonRecursive true", "reifiableBy ex:Other", "rootClass ex:Person",
      "scriptConstraint ex:script", "singleLine true", "stem \"urn:\"", "subSetOf ex:likes", "symmetric true",
      "uniqueValueForClass ex:Person", "uriStart \"urn:\""})
  void dashConstraintIsRejected(final String constraint) {
    assertRejected("ex:S sh:targetClass ex:Person ; sh:property [ sh:path ex:knows ; dash:" + constraint + " ] .",
        DASH + constraint.split(" ")[0]);
  }

  @ParameterizedTest
  @ValueSource(strings = {"targetShape ex:Other", "rdfsSubClassReasoning true", "includeInferredStatements true"})
  void rdf4jExtensionIsRejected(final String extension) {
    assertRejected("ex:S rsx:" + extension + " ; sh:targetClass ex:Person .", RSX + extension.split(" ")[0]);
  }

  @Test
  void targetOfACustomTargetTypeIsRejected() {
    assertRejected("""
        ex:PeopleKnowing a sh:SPARQLTargetType ; rdfs:subClassOf sh:Target ;
          sh:parameter [ sh:path ex:known ] ;
          sh:select "SELECT ?this WHERE { ?this <https://example.org/knows> $known }" .
        ex:S sh:target [ a ex:PeopleKnowing ; ex:known ex:alice ] ;""" + NAME_REQUIRED + ".", EX + "PeopleKnowing");
  }

  @ParameterizedTest
  @ValueSource(strings = {SH + "JSTarget", DASH + "AllSubjectsTarget", DASH + "AllObjectsTarget"})
  void targetTheBackendDoesNotEvaluateIsRejected(final String type) {
    assertRejected("ex:S sh:target [ a <" + type + "> ] ;" + NAME_REQUIRED + ".", type);
  }

  @Test
  void targetWithoutATypeIsRejected() {
    assertRejected("ex:S sh:target dash:AllSubjects ;" + NAME_REQUIRED + ".", DASH + "AllSubjects");
  }

  @Test
  void sparqlTargetIsEvaluated() {
    assertBobViolates("ex:S sh:target [ a sh:SPARQLTarget ;"
        + " sh:select \"SELECT ?this WHERE { ?this a <https://example.org/Person> }\" ] ;" + NAME_REQUIRED + ".");
  }

  @Test
  void targetTypeWithoutATargetOfItIsNoUse() {
    assertBobViolates("ex:T a sh:SPARQLTargetType ; sh:labelTemplate \"{$known}\" ; sh:select \"\" ;"
        + " sh:parameter [ sh:path ex:known ; sh:optional true ] . ex:S sh:targetClass ex:Person ;" + NAME_REQUIRED
        + ".");
  }

  @Test
  void disjointQualifiedValueShapesAreRejected() {
    assertRejected("""
        ex:S sh:targetClass ex:Person ;
          sh:property [ sh:path ex:knows ; sh:qualifiedValueShape [ sh:nodeKind sh:IRI ] ;
            sh:qualifiedMinCount 1 ; sh:qualifiedValueShapesDisjoint true ] ;
          sh:property [ sh:path ex:knows ; sh:qualifiedValueShape [ sh:class ex:Person ] ; sh:qualifiedMinCount 0 ] .
        """, SH + "qualifiedValueShapesDisjoint");
  }

  @ParameterizedTest
  @ValueSource(strings = {
      // no sibling to be disjoint with
      "sh:qualifiedValueShapesDisjoint true ] .",
      "sh:qualifiedValueShapesDisjoint false ] ; sh:property [ sh:path ex:knows ;"
          + " sh:qualifiedValueShape [ sh:nodeKind sh:IRI ] ; sh:qualifiedMinCount 1 ] ."})
  void qualifiedValueShapesWithoutADisjointSiblingAreEvaluated(final String rest) {
    assertBobViolates("ex:S sh:targetClass ex:Person ; sh:property [ sh:path ex:knows ;"
        + " sh:qualifiedValueShape [ sh:class ex:Person ] ; sh:qualifiedMinCount 1 ; " + rest);
  }

  @ParameterizedTest
  @ValueSource(strings = {"q", "iq", "g"})
  void patternFlagTheBackendDoesNotKnowIsRejected(final String flags) {
    assertRejected("ex:S sh:targetClass ex:Person ; sh:property [ sh:path ex:knows ; sh:pattern \"a.b\" ; sh:flags \""
        + flags + "\" ] .", SH + "flags");
  }

  @Test
  void patternFlagsAreEvaluated() {
    final Graph shapes = graph(
        "ex:S sh:targetClass ex:Person ; sh:property [ sh:path ex:knows ; sh:pattern \"ALICE$\" ; sh:flags \"smix\" ] .");

    assertThat(validate(shapes).conforms()).isTrue();
  }

  @Test
  void pathNodeWithSeveralOperatorsIsRejected() {
    assertRejected(
        "ex:S sh:targetClass ex:Person ; sh:property [ sh:minCount 1 ;"
            + " sh:path [ sh:inversePath ex:name ; sh:alternativePath ( ex:knows ex:name ) ] ] .",
        "several path operators");
  }

  /** RDF4J tells the cells of a sequence from an operator by order of lookup, and drops the other one. */
  @Test
  void sequenceThatIsAlsoAPathOperatorIsRejected() {
    assertRejected(
        "ex:S sh:targetClass ex:Person ; sh:property [ sh:minCount 1 ;"
            + " sh:path [ rdf:first ex:knows ; rdf:rest ( ex:name ) ; sh:inversePath ex:knows ] ] .",
        "several path operators");
  }

  /** {@code sh:node} takes a node shape; RDF4J reads any shape there as one and drops the path. */
  @ParameterizedTest
  @ValueSource(strings = {"sh:node ex:P .", "sh:property [ sh:path ex:knows ; sh:node ex:P ] .",
      "sh:not [ sh:node ex:P ] ."})
  void nodeConstraintOnAPropertyShapeIsRejected(final String constraint) {
    assertRejected(
        "ex:P a sh:PropertyShape ; sh:path ex:knows ; sh:in ( ex:bob ) . ex:S sh:targetClass ex:Person ; " + constraint,
        SH + "node");
  }

  /** The other shape-expecting parameters take a property shape as well, and RDF4J follows its path. */
  @ParameterizedTest
  @ValueSource(strings = {"sh:property ex:P", "sh:and ( ex:P )", "sh:or ( ex:P )",
      "sh:not [ sh:path ex:knows ; sh:in ( ex:alice ) ]",
      "sh:property [ sh:path [ sh:inversePath ex:none ] ; sh:maxCount 0 ] ; sh:and ( [ sh:node [ sh:property ex:P ] ] )"})
  void propertyShapeIsEvaluatedWhereAnyShapeIsExpected(final String constraint) {
    assertBobViolates("ex:P a sh:PropertyShape ; sh:path ex:knows ; sh:in ( ex:bob ) . ex:S sh:targetClass ex:Person ; "
        + constraint + " .");
  }

  @ParameterizedTest
  @ValueSource(strings = {"sh:or ()", "sh:not [ sh:or () ]", "sh:property [ sh:path ex:knows ; sh:or () ]",
      "sh:property [ sh:path ex:knows ; sh:qualifiedMinCount 1 ; sh:qualifiedValueShape [ sh:or () ] ]"})
  void emptyOrIsRejected(final String constraint) {
    assertRejected("ex:S sh:targetClass ex:Person ; " + constraint + " .", SH + "or");
  }

  /** SHACL wants at least two members; RDF4J takes the path without any for one that matches. */
  @Test
  void emptyAlternativePathIsRejected() {
    assertRejected(
        "ex:S sh:targetClass ex:Person ; sh:property [ sh:path [ sh:alternativePath () ] ; sh:minCount 1 ] .",
        SH + "alternativePath");
  }

  @ParameterizedTest
  @ValueSource(strings = {"sh:in ()", "sh:not [ sh:and () ]", "sh:closed true ; sh:ignoredProperties ()",
      "sh:property [ sh:path ex:knows ; sh:in () ]", "sh:property [ sh:path ex:knows ; sh:languageIn () ]"})
  void emptyListWithAMeaningIsEvaluated(final String constraint) {
    assertBobViolates("ex:S sh:targetClass ex:Person ; " + constraint + " .");
  }

  @ParameterizedTest
  @ValueSource(strings = {"sh:and ()", "sh:not [ sh:in () ]", "sh:not [ sh:path ex:knows ; sh:languageIn () ]",
      "sh:not [ sh:closed true ; sh:ignoredProperties () ]"})
  void emptyListWithAMeaningCanBeSatisfied(final String constraint) {
    assertThat(validate(graph("ex:S sh:targetClass ex:Person ; " + constraint + " .")).conforms()).isTrue();
  }

  /** The same prefix declared twice is one declaration, as RDF4J reads it, and no reason to skip the check. */
  @ParameterizedTest
  @ValueSource(strings = {"FILTER(ex:fn(?t))", "GRAPH $shapesGraph { $currentShape ?p ?o }"})
  void queryWithAPrefixDeclaredTwiceIsChecked(final String pattern) {
    assertRejected(
        TWO_DECLARATIONS + "ex:S sh:targetClass ex:Person ; sh:sparql [ sh:prefixes ex:o1, ex:o2 ;"
            + " sh:select \"SELECT $this WHERE { $this a ?t " + pattern + " }\" ] .",
        pattern.startsWith("FILTER") ? EX + "fn" : "$shapesGraph");
  }

  @Test
  void queryWithAPrefixDeclaredTwiceIsEvaluated() {
    assertBobViolates(TWO_DECLARATIONS + "ex:S sh:targetClass ex:Person ; sh:sparql [ sh:prefixes ex:o1, ex:o2 ;"
        + " sh:select \"SELECT $this WHERE { $this a ex:Person }\" ] .");
  }

  /** Not even RDF4J would see this query, as no shape reaches it. */
  @Test
  void queryThatDoesNotParseIsRejected() {
    assertRejected("ex:S sh:targetClass ex:Person . ex:Unused sh:sparql [ sh:select \"SELECT $this WHERE {\" ] .",
        "does not parse");
  }

  /** An {@code ASK} holds where a validator holds; read as a constraint, it would mean the opposite. */
  @ParameterizedTest
  @ValueSource(strings = {"ASK { $this ?p ?o }", "CONSTRUCT { $this a ?o } WHERE { $this a ?o }"})
  void queryThatIsNoSelectIsRejected(final String query) {
    assertRejected("ex:S sh:targetClass ex:Person ; sh:sparql [ sh:select \"" + query + "\" ] .", "no SELECT query");
  }

  /** {@code ?PATH} is the same variable as {@code $PATH}, but RDF4J replaces the latter alone. */
  @ParameterizedTest
  @ValueSource(strings = {"$this ?PATH ?v", "$this $PATH ?v . $this ?PATH ?w", "$this ?PATH ?v FILTER(?v != $PATH )"})
  void pathVariableTheBackendDoesNotReplaceIsRejected(final String pattern) {
    assertRejected("ex:S sh:targetClass ex:Person ; sh:property [ sh:path ex:name ; sh:sparql [ sh:select"
        + " \"SELECT $this WHERE { FILTER NOT EXISTS { " + pattern + " } }\" ] ] .", "PATH");
  }

  @Test
  void pathVariableIsReplacedByThePath() {
    assertBobViolates("ex:S sh:targetClass ex:Person ; sh:property [ sh:path ex:name ; sh:sparql [ sh:select"
        + " \"SELECT $this WHERE { FILTER NOT EXISTS { $this $PATH ?v } }\" ] ] .");
  }

  /** Only a property shape has a path; elsewhere {@code PATH} is a variable like any other. */
  @ParameterizedTest
  @ValueSource(strings = {"sh:sparql [ sh:select \"SELECT $this WHERE { $this ?PATH ?v }\" ]",
      "sh:target [ a sh:SPARQLTarget ; sh:select \"SELECT ?this WHERE { ?this ?PATH ?v }\" ] ; sh:in ()"})
  void pathVariableOutsideAPropertyShapeIsEvaluated(final String user) {
    assertBobViolates("ex:S sh:targetNode ex:bob ; " + user + " .");
  }

  @ParameterizedTest
  @ValueSource(strings = {"SELECT ?that WHERE { ?that ?p ?o }", "SELECT ?this WHERE { ?that ?p ?o }",
      "SELECT ?this WHERE { ?that a ?t OPTIONAL { ?that <https://example.org/boss> ?this } }",
      "SELECT ?this WHERE { { ?this a ?t } UNION { ?that a ?t } }",
      "SELECT (?y AS ?this) WHERE { ?x a ?t OPTIONAL { ?x <https://example.org/boss> ?y } }",
      "SELECT ?this WHERE { ?x a ?t OPTIONAL { ?x <https://example.org/boss> ?y } BIND(?y AS ?z) BIND(?z AS ?this) }",
      "SELECT ?this WHERE { ?x a ?t { SELECT ?x WHERE { ?x a ?t BIND(?x AS ?this) } } }",
      "SELECT ?this WHERE { VALUES (?this ?o) { (UNDEF 1) (<https://example.org/bob> 2) } }", "ASK { ?this ?p ?o }"})
  void targetQueryThatCanLeaveThisUnboundIsRejected(final String query) {
    assertRejected("ex:S sh:target [ a sh:SPARQLTarget ; sh:select \"" + query + "\" ] ;" + NAME_REQUIRED + ".",
        query.startsWith("ASK") ? "no SELECT query" : "?this");
  }

  @ParameterizedTest
  @ValueSource(strings = {"SELECT * WHERE { ?this a ?t }", "SELECT DISTINCT $this WHERE { $this a ?t }",
      "SELECT $this WHERE { $this a ?t } LIMIT 5", "SELECT (?x AS ?this) WHERE { ?x a ?t }",
      "SELECT ?this WHERE { ?x a ?t BIND(?x AS ?this) }",
      "SELECT ?this WHERE { VALUES ?this { <https://example.org/bob> } }",
      "SELECT ?this WHERE { ?this a ?t } GROUP BY ?this HAVING(COUNT(?t) > 0)",
      "SELECT ?this WHERE { ?x a ?t BIND(?x AS ?this) MINUS { ?x <https://example.org/none> ?t } }",
      "SELECT (SAMPLE(?x) AS ?this) WHERE { ?x a ?t }",
      "SELECT ?this WHERE { ?x a ?t BIND(?x AS ?y) BIND(?y AS ?this) }",
      "SELECT (?x AS ?y) (?y AS ?this) WHERE { ?x a ?t }", "SELECT ?this WHERE { ?x a ?t BIND(IRI(STR(?x)) AS ?this) }",
      "SELECT ?this WHERE { { ?x a ?u BIND(?x AS ?this) } ?x a ?t }",
      "SELECT ?this WHERE { ?x a ?t BIND(?x AS ?this) OPTIONAL { ?x <https://example.org/boss> ?o } }",
      "SELECT ?this WHERE { ?x a ?t } GROUP BY (?x AS ?this)",
      "SELECT ?this WHERE { { ?this a ?t } UNION { ?x a ?t BIND(?x AS ?this) } }",
      "SELECT ?this WHERE { { SELECT ?this WHERE { ?this a ?t } } OPTIONAL { ?this ?p ?o } }",
      "SELECT ?this WHERE { ?this <https://example.org/none>* ?o . ?this a ?t }",
      "SELECT ?this WHERE { ?this (<https://example.org/knows>|<https://example.org/likes>)+ ?o }"})
  void targetQueryThatBindsThisIsEvaluated(final String query) {
    assertBobViolates("ex:S sh:target [ a sh:SPARQLTarget ; sh:select \"" + query + "\" ] ;" + NAME_REQUIRED + ".");
  }

  /** {@code sh:SPARQLFunction} is what declares such a function; RDF4J fails the FILTER on it instead. */
  @ParameterizedTest
  @ValueSource(strings = {"sh:sparql [ sh:select", "sh:target [ a sh:SPARQLTarget ; sh:select"})
  void queryCallingAFunctionTheBackendDoesNotKnowIsRejected(final String user) {
    assertRejected("ex:isKnown a sh:SPARQLFunction ; sh:returnType xsd:boolean ; sh:parameter [ sh:path ex:node ] ;"
        + " sh:ask \"ASK { ?any ?knows $node }\" . ex:S sh:targetClass ex:Person ; " + user
        + " \"SELECT $this WHERE { $this ex:knows ?o FILTER(ex:isKnown(?o)) }\" ; sh:prefixes ex:shapes ] ."
        + " ex:shapes sh:declare [ sh:prefix \"ex\" ; sh:namespace \"https://example.org/\" ] .", EX + "isKnown");
  }

  @Test
  void queryThatOnlyParsesWithItsPathIsCheckedToo() {
    assertRejected("ex:S sh:targetClass ex:Person ; sh:property [ sh:path ex:knows ; sh:sparql [ sh:select"
        + " \"SELECT $this WHERE { $this $PATH / <https://example.org/p> ?o FILTER(<https://example.org/fn>(?o)) }\" ] ] .",
        EX + "fn");
  }

  @Test
  void queryCallingBuiltInFunctionsIsEvaluated() {
    assertBobViolates("ex:S sh:targetClass ex:Person ; sh:sparql [ sh:select \"SELECT $this WHERE { $this ?p ?o"
        + " FILTER(CONTAINS(<http://www.w3.org/2001/XMLSchema#string>(?o), 'alice') && isIRI(?o)) }\" ] .");
  }

  @Test
  void queryReadingTheShapesGraphIsRejected() {
    assertRejected("ex:S sh:targetClass ex:Person ; sh:sparql [ sh:select"
        + " \"SELECT $this WHERE { GRAPH $shapesGraph { $currentShape ?p ?o } }\" ] .", "$shapesGraph");
  }

  @Test
  void deactivatedSparqlConstraintIsSkipped() {
    final Graph shapes = graph("ex:S sh:targetClass ex:Person ; sh:sparql [ sh:deactivated true ;"
        + " sh:select \"SELECT $this WHERE { $this ?p ?o }\" ] .");

    assertThat(validate(shapes).conforms()).isTrue();
  }

  @Test
  void sparqlConstraintThatIsNotDeactivatedIsEvaluated() {
    assertBobViolates("ex:S sh:targetClass ex:Person ; sh:sparql [ sh:deactivated false ;"
        + " sh:select \"SELECT $this WHERE { $this <https://example.org/knows> ?o }\" ] .");
  }

  @ParameterizedTest
  @ValueSource(strings = {"ex:Person a rdfs:Class, sh:NodeShape ;",
      "owl:Class rdfs:subClassOf rdfs:Class . ex:Person a owl:Class, sh:NodeShape ;",
      "ex:ShapeClass rdfs:subClassOf ex:Mid . ex:Mid rdfs:subClassOf rdfs:Class, sh:NodeShape . ex:Person a ex:ShapeClass ;"})
  void shapeThatIsAClassTargetsItsInstances(final String personShape) {
    assertBobViolates(personShape + NAME_REQUIRED + ".");
  }

  /** SHACL only knows what the shapes graph says, and here it does not say that owl:Class is an rdfs:Class. */
  @Test
  void shapeOfAnUnrelatedTypeTargetsNothing() {
    assertThat(validate(graph("ex:Person a owl:Class, sh:NodeShape ;" + NAME_REQUIRED + ".")).conforms()).isTrue();
  }

  @Test
  void rulesAreNoPartOfAValidationWithoutTheRulesEntailmentRegime() {
    assertBobViolates("ex:S sh:targetClass ex:Person ;" + NAME_REQUIRED + "; sh:rule [ a sh:TripleRule ;"
        + " sh:condition [ sh:class ex:Person ] ; sh:subject sh:this ; sh:predicate ex:name ;"
        + " sh:object [ sh:nodes [ sh:path ex:knows ] ; sh:filterShape [ sh:nodeKind sh:IRI ] ] ] .");
  }

  @Test
  void richShapesGraphIsEvaluated() {
    assertBobViolates("""
        ex:shapes a owl:Ontology ; rdfs:label "People"@en ; owl:versionInfo "1.0" ; owl:imports sh: ;
          sh:suggestedShapesGraph ex:more ; sh:shapesGraph ex:shapes ;
          sh:declare [ a sh:PrefixDeclaration ; sh:prefix "ex" ; sh:namespace "https://example.org/"^^xsd:anyURI ] .
        ex:Person a owl:Class ; rdfs:subClassOf owl:Thing ; rdfs:comment "Somebody"@en .
        ex:name a owl:DatatypeProperty ; rdfs:domain ex:Person ; rdfs:range xsd:string .
        ex:Main a sh:PropertyGroup ; rdfs:label "Main"@en ; sh:order 0 .
        ex:PersonShape a sh:NodeShape ; rdfs:label "Person shape" ; rdfs:isDefinedBy ex:shapes ;
          dash:abstract true ; dash:propertyRole dash:LabelRole ; ex:maintainer "Jane" ;
          sh:targetClass ex:Person ; sh:targetNode ex:bob ; sh:targetSubjectsOf ex:knows ; sh:targetObjectsOf ex:boss ;
          sh:severity sh:Violation ; sh:message "Not a person"@en, "Keine Person"@de ; sh:deactivated false ;
          sh:closed false ; sh:ignoredProperties ( rdf:type ) ;
          sh:property ex:PersonShape-name ;
          sh:property [ sh:path ( ex:knows [ sh:inversePath ex:knows ] ) ; sh:minCount 0 ; sh:maxCount 9 ;
            sh:node [ sh:nodeKind sh:IRI ] ] ;
          sh:property [ sh:path [ sh:alternativePath ( ex:knows ex:likes ) ] ; sh:class ex:Person ;
            sh:deactivated true ] ;
          sh:sparql [ a sh:SPARQLConstraint ; sh:message "{$this} knows itself" ; sh:prefixes ex:shapes ;
            sh:select "SELECT $this WHERE { $this ex:knows $this }" ] .
        ex:PersonShape-name a sh:PropertyShape ; sh:path ex:name ; sh:name "name"@en ; sh:description "Full name"@en ;
          sh:order 1 ; sh:group ex:Main ; sh:defaultValue "Bob" ; dash:editor dash:TextFieldEditor ;
          dash:viewer dash:LiteralViewer ;
          sh:datatype xsd:string ; sh:minCount 1 ; sh:minLength 1 ; sh:maxLength 99 ; sh:pattern "^B" ; sh:flags "i" .
        """);
  }

  @Test
  void validationReportInTheShapesGraphIsNoConstruct() {
    assertBobViolates("ex:S sh:targetClass ex:Person ;" + NAME_REQUIRED + """
        . [] a sh:ValidationReport ; sh:conforms false ; sh:shapesGraphWellFormed true ; sh:result [
          a sh:ValidationResult ; sh:focusNode ex:bob ; sh:value 1 ; sh:resultPath ex:name ; sh:resultMessage "m" ;
          sh:resultSeverity sh:Violation ; sh:sourceShape ex:S ; sh:sourceConstraint ex:c ; sh:detail ex:d ;
          sh:sourceConstraintComponent sh:MinCountConstraintComponent ] .
        """);
  }

  /** The SHACL vocabulary names every unsupported construct, but as a definition, not as a use. */
  @Test
  void shaclVocabularyMergedIntoTheShapesGraphIsNoUseOfItsTerms() throws IOException {
    final Graph shapes = shaclVocabulary();
    graph("ex:S sh:targetClass ex:Person ;" + NAME_REQUIRED + ".").stream().forEach(shapes::add);

    assertThat(shapes.stream(new SimpleRdf().createIRI(SH + "js"), null, null)).isNotEmpty();
    assertThat(validate(shapes).results()).extracting(ShaclResult::focusNode)
        .containsExactly(new SimpleRdf().createIRI(EX + "bob"));
  }

  private static Graph shaclVocabulary() throws IOException {
    try (InputStream in = ShaclValidator.class.getResourceAsStream("/shacl-sparql-inference/shaclVocabulary.ttl")) {
      return TurtleGraphs.toGraph(Rio.parse(Objects.requireNonNull(in), "", RDFFormat.TURTLE));
    }
  }

  private void assertRejected(final String shapes, final String construct) {
    final Graph shapesGraph = graph(shapes);
    assertThatThrownBy(() -> validate(shapesGraph)).isInstanceOf(ShaclValidationException.class)
        .hasMessageContaining(construct);
  }

  private void assertBobViolates(final String shapes) {
    final ShaclReport report = validate(graph(shapes));

    assertThat(report.conforms()).isFalse();
    assertThat(report.results()).extracting(ShaclResult::focusNode).containsOnly(new SimpleRdf().createIRI(EX + "bob"));
  }

  private ShaclReport validate(final Graph shapes) {
    return validation.validate(person, shapes, ValidationOptions.defaults());
  }
}
