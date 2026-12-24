// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.rdf4j.shacl;

import java.util.LinkedHashSet;
import java.util.List;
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
import org.eclipse.rdf4j.query.algebra.Difference;
import org.eclipse.rdf4j.query.algebra.Extension;
import org.eclipse.rdf4j.query.algebra.ExtensionElem;
import org.eclipse.rdf4j.query.algebra.FunctionCall;
import org.eclipse.rdf4j.query.algebra.Join;
import org.eclipse.rdf4j.query.algebra.LeftJoin;
import org.eclipse.rdf4j.query.algebra.TupleExpr;
import org.eclipse.rdf4j.query.algebra.UnaryTupleOperator;
import org.eclipse.rdf4j.query.algebra.Union;
import org.eclipse.rdf4j.query.algebra.Var;
import org.eclipse.rdf4j.query.algebra.evaluation.function.FunctionRegistry;
import org.eclipse.rdf4j.query.algebra.helpers.AbstractQueryModelVisitor;
import org.eclipse.rdf4j.query.parser.ParsedQuery;
import org.eclipse.rdf4j.query.parser.ParsedTupleQuery;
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

  private static final String PATH_VARIABLE = "PATH";

  /** The only spelling of the variable {@code PATH} RDF4J replaces by the path of the property shape. */
  private static final String REPLACED_PATH = " $PATH ";

  /** Stands in for the path when a query is parsed for the check. */
  private static final String ANY_PATH = " <urn:path> ";

  private static final String THIS_VARIABLE = "this";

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
    for (IRI parameter : List.of(SHACL.OR, SHACL.ALTERNATIVE_PATH)) {
      for (Resource subject : shapes.filter(null, parameter, RDF.NIL).subjects()) {
        throw unsupported(parameter + " with an empty list", subject);
      }
    }
    for (Statement statement : shapes.filter(null, SHACL.NODE, null)) {
      if (statement.getObject() instanceof Resource shape && isPropertyShape(shapes, shape)) {
        throw unsupported(SHACL.NODE + " with the property shape " + shape + " as its value", statement.getSubject());
      }
    }
    for (Statement statement : shapes.filter(null, SHACL.TARGET_PROP, null)) {
      rejectUnsupportedTarget(shapes, statement.getSubject(), statement.getObject());
    }
    for (Statement statement : shapes.filter(null, SHACL.SPARQL, null)) {
      if (statement.getObject() instanceof Resource constraint) {
        rejectUnsupportedConstraint(shapes, statement.getSubject(), constraint);
      }
    }
  }

  private static boolean isPropertyShape(Model shapes, Resource shape) {
    return shapes.contains(shape, SHACL.PATH, null);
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
    for (Value select : shapes.filter(node, SHACL.SELECT, null).objects()) {
      TupleExpr query = checkedQuery(prefixes(shapes, node) + select.stringValue(), node, false);
      if (!alwaysBinds(query, THIS_VARIABLE)) {
        throw rejected("the target query of " + node + " does not bind ?" + THIS_VARIABLE
            + " in every row, as far as its patterns tell; for a row without it the RDF4J backend would report on"
            + " nodes that are no target");
      }
    }
  }

  /**
   * Whether every row of {@code query} has a value for {@code name}. A plain copy of a variable is as
   * good as that variable. Any other expression counts as one that has a value, though it can fail on
   * a row; a {@code FILTER} that drops the rows without a value is not taken into account.
   */
  private static boolean alwaysBinds(TupleExpr query, String name) {
    if (!(query instanceof Extension) && query.getAssuredBindingNames().contains(name)) {
      return true;
    }
    return switch (query) {
    case Extension extension -> extensionBinds(extension, name);
    case Union union -> alwaysBinds(union.getLeftArg(), name) && alwaysBinds(union.getRightArg(), name);
    case Join join -> alwaysBinds(join.getLeftArg(), name) || alwaysBinds(join.getRightArg(), name);
    case LeftJoin join -> alwaysBinds(join.getLeftArg(), name);
    case Difference minus -> alwaysBinds(minus.getLeftArg(), name);
    case UnaryTupleOperator operator -> query.getBindingNames().contains(name) && alwaysBinds(operator.getArg(), name);
    default -> false;
    };
  }

  private static boolean extensionBinds(Extension extension, String name) {
    for (ExtensionElem element : extension.getElements()) {
      if (name.equals(element.getName())) {
        if (!(element.getExpr() instanceof Var source)) {
          return true;
        }
        if (!name.equals(source.getName())) {
          return source.hasValue() || alwaysBinds(extension, source.getName());
        }
      }
    }
    return alwaysBinds(extension.getArg(), name);
  }

  /**
   * On a property shape RDF4J replaces the path placeholder in the text of the query. Elsewhere
   * {@code PATH} is a variable like any other.
   */
  private static void rejectUnsupportedConstraint(Model shapes, Resource shape, Resource constraint) {
    boolean onPath = isPropertyShape(shapes, shape);
    for (Value select : shapes.filter(constraint, SHACL.SELECT, null).objects()) {
      String query = prefixes(shapes, constraint) + select.stringValue();
      checkedQuery(onPath ? query.replace(REPLACED_PATH, ANY_PATH) : query, constraint, onPath);
    }
  }

  /**
   * Returns the parsed {@code query} of {@code user}, or rejects it if it does not parse, is no
   * {@code SELECT}, reads {@code $shapesGraph}, calls a function RDF4J does not know or, with
   * {@code onPath}, still holds the variable {@code PATH}. RDF4J leaves these variables unbound, and
   * an unknown function in a {@code FILTER} is an expression error, so the query quietly finds
   * something else than it asks for.
   */
  private static TupleExpr checkedQuery(String query, Resource user, boolean onPath) {
    ParsedQuery parsed;
    try {
      parsed = QueryParserUtil.parseQuery(QueryLanguage.SPARQL, query, null);
    } catch (MalformedQueryException e) {
      throw new ShaclValidationException("the SPARQL query of " + user + " does not parse: " + e.getMessage(), e);
    }
    if (!(parsed instanceof ParsedTupleQuery)) {
      throw rejected("the sh:select of " + user + " is no SELECT query");
    }
    parsed.getTupleExpr().visit(new QueryCheck(user, onPath));
    return parsed.getTupleExpr();
  }

  /**
   * The declarations {@code user} refers to. As RDF4J reads them, the same prefix declared twice with
   * the same namespace is one declaration; with two namespaces the query does not parse.
   */
  private static String prefixes(Model shapes, Resource user) {
    Set<String> prologue = new LinkedHashSet<>();
    for (Value owner : shapes.filter(user, SHACL.PREFIXES, null).objects()) {
      for (Value declaration : owner instanceof Resource node
          ? shapes.filter(node, SHACL.DECLARE, null).objects()
          : List.<Value>of()) {
        if (declaration instanceof Resource node) {
          String prefix = firstValue(shapes, node, SHACL.PREFIX_PROP);
          prologue.add("PREFIX " + prefix + ": <" + firstValue(shapes, node, SHACL.NAMESPACE_PROP) + ">\n");
        }
      }
    }
    return String.join("", prologue);
  }

  private static String firstValue(Model shapes, Resource subject, IRI predicate) {
    return shapes.filter(subject, predicate, null).objects().stream().map(Value::stringValue).findFirst().orElse("");
  }

  private static ShaclValidationException unsupported(String construct, Resource user) {
    return rejected("the shapes graph uses " + construct + " (on " + user
        + "), which the RDF4J backend does not evaluate; it could report conformance it never checked");
  }

  private static ShaclValidationException rejected(String reason) {
    return new ShaclValidationException(reason, null);
  }

  /** Looks for what RDF4J cannot answer in the query of {@code user}. */
  private static final class QueryCheck extends AbstractQueryModelVisitor<RuntimeException> {

    private final Resource user;
    private final boolean onPath;

    QueryCheck(Resource user, boolean onPath) {
      this.user = user;
      this.onPath = onPath;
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
      if (onPath && PATH_VARIABLE.equals(variable.getName())) {
        throw unsupported("the SPARQL variable PATH other than as $PATH between two spaces", user);
      }
    }
  }
}
