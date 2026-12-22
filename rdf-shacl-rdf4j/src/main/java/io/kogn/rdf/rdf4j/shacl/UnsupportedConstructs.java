// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.rdf4j.shacl;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.eclipse.rdf4j.model.IRI;
import org.eclipse.rdf4j.model.Literal;
import org.eclipse.rdf4j.model.Model;
import org.eclipse.rdf4j.model.Resource;
import org.eclipse.rdf4j.model.Statement;
import org.eclipse.rdf4j.model.Value;
import org.eclipse.rdf4j.model.vocabulary.DASH;
import org.eclipse.rdf4j.model.vocabulary.RDF;
import org.eclipse.rdf4j.model.vocabulary.RSX;
import org.eclipse.rdf4j.model.vocabulary.SHACL;
import org.eclipse.rdf4j.query.MalformedQueryException;
import org.eclipse.rdf4j.query.QueryLanguage;
import org.eclipse.rdf4j.query.algebra.FunctionCall;
import org.eclipse.rdf4j.query.algebra.TupleExpr;
import org.eclipse.rdf4j.query.algebra.Var;
import org.eclipse.rdf4j.query.algebra.evaluation.function.FunctionRegistry;
import org.eclipse.rdf4j.query.algebra.helpers.AbstractQueryModelVisitor;
import org.eclipse.rdf4j.query.parser.QueryParserUtil;

import io.kogn.rdf.shacl.ShaclValidationException;

/**
 * Rejects a shapes graph that uses a construct RDF4J accepts without evaluating it.
 *
 * <p>For the {@code sh:} and {@code rdf4j-ext:} namespaces the check is a positive list: RDF4J only
 * logs a warning for a predicate it does not know, so a term missing here is rejected rather than
 * let through. A construct counts as used where its term is the <em>predicate</em> of a statement, or
 * the type of a {@code sh:target}; as a subject, an object or a declared type it is merely
 * mentioned, as the SHACL vocabulary itself does with all of them.</p>
 */
final class UnsupportedConstructs {

  /**
   * What RDF4J evaluates: the parameters its {@code ShaclProperties} reads, the path operators, and
   * the properties of {@code sh:sparql} constraints and SPARQL targets. Missing on purpose, though
   * RDF4J reads them: {@code sh:xone} and the repetition path operators, which it then ignores.
   */
  private static final Set<String> EVALUATED = Set.of("alternativePath", "and", "class", "closed", "datatype",
      "deactivated", "declare", "disjoint", "equals", "flags", "hasValue", "ignoredProperties", "in", "inversePath",
      "languageIn", "lessThan", "lessThanOrEquals", "maxCount", "maxExclusive", "maxInclusive", "maxLength", "message",
      "minCount", "minExclusive", "minInclusive", "minLength", "namespace", "node", "nodeKind", "not", "or", "path",
      "pattern", "prefix", "prefixes", "property", "qualifiedMaxCount", "qualifiedMinCount", "qualifiedValueShape",
      "qualifiedValueShapesDisjoint", "select", "severity", "sparql", "target", "targetClass", "targetNode",
      "targetObjectsOf", "targetSubjectsOf", "uniqueLang");

  /** What asks for no validation: descriptions, links between graphs, and the terms of a validation report. */
  private static final Set<String> DESCRIPTIVE = Set.of("annotationProperty", "annotationValue", "annotationVarName",
      "conforms", "defaultValue", "description", "detail", "focusNode", "group", "name", "order", "result",
      "resultAnnotation", "resultMessage", "resultPath", "resultSeverity", "shapesGraph", "shapesGraphWellFormed",
      "sourceConstraint", "sourceConstraintComponent", "sourceShape", "suggestedShapesGraph", "value");

  /**
   * What only declares a component, function, target type or rule. None of it takes part in a
   * validation until something uses the declaration, and that use is rejected: a validator, a
   * {@code sh:target}, a function call in a query, {@code sh:entailment} for the rules.
   */
  private static final Set<String> DECLARATIVE = Set.of("ask", "condition", "construct", "filterShape", "intersection",
      "jsFunctionName", "jsLibrary", "jsLibraryURL", "labelTemplate", "nodes", "object", "optional", "parameter",
      "predicate", "returnType", "rule", "subject", "union", "update");

  private static final Set<String> ACCEPTED_SHACL_PREDICATES = Stream.of(EVALUATED, DESCRIPTIVE, DECLARATIVE)
      .flatMap(Set::stream)
      .map(SHACL.NAMESPACE::concat)
      .collect(Collectors.toUnmodifiableSet());

  /** The link between graphs, which the adapter drops, and a property of RDF4J's validation reports. */
  private static final Set<String> ACCEPTED_RDF4J_PREDICATES = Set.of(RSX.dataGraph.stringValue(),
      RSX.shapesGraph.stringValue(), RSX.actualPairwisePath.stringValue());

  /**
   * The parameters of the constraint components the DASH vocabulary declares. DASH mixes them with
   * many annotation properties in one namespace, and SHACL gives neither a meaning, so this is a
   * list of what to reject.
   */
  private static final Set<String> DASH_CONSTRAINTS = Stream
      .of("closedByTypes", "coExistsWith", "hasValueIn", "hasValueWithClass", "indexed", "nonRecursive", "reifiableBy",
          "rootClass", "scriptConstraint", "singleLine", "stem", "subSetOf", "symmetric", "uniqueValueForClass",
          "uriStart")
      .map(DASH.NAMESPACE::concat)
      .collect(Collectors.toUnmodifiableSet());

  /** The {@code sh:flags} RDF4J translates; it drops any other without a word. */
  private static final String KNOWN_PATTERN_FLAGS = "[idmsuxU]*";

  private static final Set<String> TRUE = Set.of("true", "1");

  private static final String SHAPES_GRAPH_VARIABLE = "shapesGraph";

  private UnsupportedConstructs() {
  }

  /**
   * Runs the check over the whole shapes graph, whether or not a shape reaches the statement.
   *
   * @throws ShaclValidationException naming the first unsupported construct found
   */
  static void reject(Model shapes) {
    for (Statement statement : shapes) {
      if (!isAccepted(statement.getPredicate())) {
        throw unsupported(statement.getPredicate().stringValue(), statement.getSubject());
      }
    }
    for (Statement statement : shapes.filter(null, SHACL.QUALIFIED_VALUE_SHAPES_DISJOINT, null)) {
      if (isTrue(statement.getObject()) && hasSiblingShapes(shapes, statement.getSubject())) {
        throw unsupported(SHACL.QUALIFIED_VALUE_SHAPES_DISJOINT + " true", statement.getSubject());
      }
    }
    for (Statement statement : shapes.filter(null, SHACL.FLAGS, null)) {
      if (!statement.getObject().stringValue().matches(KNOWN_PATTERN_FLAGS)) {
        throw unsupported(SHACL.FLAGS + " " + statement.getObject(), statement.getSubject());
      }
    }
    for (Statement statement : shapes.filter(null, SHACL.TARGET_PROP, null)) {
      rejectUnsupportedTarget(shapes, statement.getSubject(), statement.getObject());
    }
    for (Value constraint : shapes.filter(null, SHACL.SPARQL, null).objects()) {
      rejectUnsupportedQuery(shapes, constraint);
    }
  }

  /**
   * Whether {@code sh:qualifiedValueShapesDisjoint} makes a difference on {@code shape}: only if a
   * parent has a property shape with another qualified value shape.
   */
  private static boolean hasSiblingShapes(Model shapes, Resource shape) {
    Set<Value> own = shapes.filter(shape, SHACL.QUALIFIED_VALUE_SHAPE, null).objects();
    return shapes.filter(null, SHACL.PROPERTY, shape)
        .subjects()
        .stream()
        .flatMap(parent -> shapes.filter(parent, SHACL.PROPERTY, null).objects().stream())
        .filter(Resource.class::isInstance)
        .flatMap(property -> shapes.filter((Resource) property, SHACL.QUALIFIED_VALUE_SHAPE, null).objects().stream())
        .anyMatch(sibling -> !own.contains(sibling));
  }

  /** Whether {@code value} is a literal RDF4J reads as {@code true}. */
  static boolean isTrue(Value value) {
    return value instanceof Literal literal && TRUE.contains(literal.getLabel().trim());
  }

  private static boolean isAccepted(IRI predicate) {
    String name = predicate.stringValue();
    if (name.startsWith(SHACL.NAMESPACE)) {
      return ACCEPTED_SHACL_PREDICATES.contains(name);
    }
    if (name.startsWith(RSX.NAMESPACE)) {
      return ACCEPTED_RDF4J_PREDICATES.contains(name);
    }
    return !DASH_CONSTRAINTS.contains(name);
  }

  /** RDF4J evaluates a target only if it is typed {@code sh:SPARQLTarget} itself; a subclass does not count. */
  private static void rejectUnsupportedTarget(Model shapes, Resource shape, Value target) {
    if (!(target instanceof Resource node)) {
      return;
    }
    Set<Value> types = shapes.filter(node, RDF.TYPE, null).objects();
    if (!types.contains(SHACL.SPARQL_TARGET)) {
      throw unsupported(SHACL.TARGET_PROP + " " + node + " of type " + types, shape);
    }
    rejectUnsupportedQuery(shapes, node);
  }

  /**
   * Rejects a query of {@code user} that reads {@code $shapesGraph} or calls a function RDF4J does
   * not know. RDF4J leaves the variable unbound, and an unknown function in a {@code FILTER} is an
   * expression error, so either way the query quietly finds nothing. A query that does not parse is
   * left to RDF4J, which fails on it.
   */
  private static void rejectUnsupportedQuery(Model shapes, Value user) {
    if (!(user instanceof Resource node)) {
      return;
    }
    for (Value select : shapes.filter(node, SHACL.SELECT, null).objects()) {
      parse(prefixes(shapes, node) + select.stringValue()).ifPresent(query -> query.visit(new QueryCheck(node)));
    }
  }

  /** Parses {@code query}, with {@code $PATH} replaced as RDF4J does if it does not parse without. */
  private static Optional<TupleExpr> parse(String query) {
    for (String candidate : List.of(query, query.replace(" $PATH ", " <urn:path> "))) {
      try {
        return Optional.of(QueryParserUtil.parseQuery(QueryLanguage.SPARQL, candidate, null).getTupleExpr());
      } catch (MalformedQueryException e) {
        // the next candidate, or RDF4J itself, which reports the malformed query
      }
    }
    return Optional.empty();
  }

  private static String prefixes(Model shapes, Resource user) {
    StringBuilder prologue = new StringBuilder();
    for (Value owner : shapes.filter(user, SHACL.PREFIXES, null).objects()) {
      for (Value declaration : owner instanceof Resource node
          ? shapes.filter(node, SHACL.DECLARE, null).objects()
          : List.<Value>of()) {
        if (declaration instanceof Resource node) {
          String prefix = firstValue(shapes, node, SHACL.PREFIX_PROP);
          prologue.append("PREFIX " + prefix + ": <" + firstValue(shapes, node, SHACL.NAMESPACE_PROP) + ">\n");
        }
      }
    }
    return prologue.toString();
  }

  private static String firstValue(Model shapes, Resource subject, IRI predicate) {
    return shapes.filter(subject, predicate, null).objects().stream().map(Value::stringValue).findFirst().orElse("");
  }

  private static ShaclValidationException unsupported(String construct, Resource user) {
    return new ShaclValidationException("the shapes graph uses " + construct + " (on " + user
        + "), which the RDF4J backend does not evaluate; it would report conformance it never checked", null);
  }

  /** Looks for what RDF4J cannot answer in the query of {@code user}. */
  private static final class QueryCheck extends AbstractQueryModelVisitor<RuntimeException> {

    private final Resource user;

    QueryCheck(Resource user) {
      this.user = user;
    }

    @Override
    public void meet(FunctionCall call) {
      if (!FunctionRegistry.getInstance().has(call.getURI())) {
        throw unsupported("the SPARQL function " + call.getURI(), user);
      }
      super.meet(call);
    }

    @Override
    public void meet(Var variable) {
      if (SHAPES_GRAPH_VARIABLE.equals(variable.getName())) {
        throw unsupported("the SPARQL variable $" + SHAPES_GRAPH_VARIABLE, user);
      }
    }
  }
}
