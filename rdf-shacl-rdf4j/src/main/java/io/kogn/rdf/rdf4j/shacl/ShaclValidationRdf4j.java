// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.rdf4j.shacl;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

import org.eclipse.rdf4j.common.exception.RDF4JException;
import org.eclipse.rdf4j.model.BNode;
import org.eclipse.rdf4j.model.IRI;
import org.eclipse.rdf4j.model.Literal;
import org.eclipse.rdf4j.model.Model;
import org.eclipse.rdf4j.model.Resource;
import org.eclipse.rdf4j.model.Statement;
import org.eclipse.rdf4j.model.Value;
import org.eclipse.rdf4j.model.impl.LinkedHashModel;
import org.eclipse.rdf4j.model.vocabulary.RDF;
import org.eclipse.rdf4j.model.vocabulary.RDFS;
import org.eclipse.rdf4j.model.vocabulary.RSX;
import org.eclipse.rdf4j.model.vocabulary.SHACL;
import org.eclipse.rdf4j.sail.Sail;
import org.eclipse.rdf4j.sail.SailConnection;
import org.eclipse.rdf4j.sail.memory.MemoryStore;
import org.eclipse.rdf4j.sail.shacl.ShaclValidator;
import org.eclipse.rdf4j.sail.shacl.ast.ShaclUnsupportedException;

import io.kogn.rdf.rdf4j.shacl.internal.GraphModelConverter;
import io.kogn.rdf.shacl.Severity;
import io.kogn.rdf.shacl.ShaclMessage;
import io.kogn.rdf.shacl.ShaclReport;
import io.kogn.rdf.shacl.ShaclResult;
import io.kogn.rdf.shacl.ShaclValidation;
import io.kogn.rdf.shacl.ShaclValidationException;
import io.kogn.rdf.shacl.ValidationOptions;
import io.kogn.rdf.terms.RDFTerm;
import io.kogn.rdf.terms.ReadableGraph;
import io.kogn.rdf.terms.SimpleRdf;

/**
 * RDF4J-based implementation of {@link ShaclValidation}, wrapping
 * {@link ShaclValidator}.
 *
 * <p>Data and shapes graphs are loaded into transient, in-memory {@link MemoryStore}
 * sails for the duration of a single {@link #validate} call; nothing is persisted and
 * no state is shared across calls, matching the stateless, non-transactional contract
 * of the port.</p>
 *
 * <h2>A shapes graph is evaluated in full or rejected</h2>
 *
 * <p>RDF4J accepts constructs it does not evaluate — at most it logs a warning — and the report then
 * conforms for data the shapes forbid. A shapes graph using such a construct is therefore rejected
 * with a {@link ShaclValidationException} naming it, before RDF4J sees it. Rejected are:</p>
 *
 * <ul>
 *   <li>a repetition path — {@code sh:zeroOrMorePath}, {@code sh:oneOrMorePath} or
 *       {@code sh:zeroOrOnePath} — at any depth of a path expression, also inside a sequence,
 *       an alternative or an inverse path;</li>
 *   <li>{@code sh:xone}, on a node or a property shape; it is not rewritten into
 *       {@code sh:or}, {@code sh:and} and {@code sh:not};</li>
 *   <li>{@code sh:qualifiedValueShapesDisjoint} with the value {@code true}, where a sibling property
 *       shape has another qualified value shape; without one the property has no effect;</li>
 *   <li>{@code sh:flags} with a flag RDF4J does not know ({@code i}, {@code s}, {@code m} and
 *       {@code x} are the ones SPARQL defines);</li>
 *   <li>a SHACL-SPARQL constraint component, i.e. any {@code sh:validator},
 *       {@code sh:nodeValidator} or {@code sh:propertyValidator};</li>
 *   <li>a query of a {@code sh:sparql} constraint or a {@code sh:SPARQLTarget} that calls a function
 *       RDF4J does not know, one declared as {@code sh:SPARQLFunction} included, or that reads
 *       {@code $shapesGraph};</li>
 *   <li>such a query that does not parse or is no {@code SELECT}, whether or not a shape reaches
 *       it;</li>
 *   <li>a {@code sh:sparql} query on a property shape that uses the variable {@code PATH} in any
 *       spelling but {@code $PATH} between two spaces, the only one RDF4J replaces by the path;
 *       {@code ?PATH}, the same variable in SPARQL, would stay unbound and match any predicate;</li>
 *   <li>a {@code sh:SPARQLTarget} query that does not project {@code ?this}, or binds it only in an
 *       {@code OPTIONAL} or in one branch of a {@code UNION}, directly or as a copy of such a variable;
 *       for a row without {@code ?this} RDF4J would report on nodes that are no target;</li>
 *   <li>{@code sh:node} with a property shape, i.e. a shape that has a {@code sh:path}, as its value.
 *       SHACL wants a node shape there, and RDF4J would ignore the path. To follow it, use
 *       {@code sh:property};</li>
 *   <li>{@code sh:or} and {@code sh:alternativePath} with an empty list, which RDF4J takes for
 *       satisfied. An empty {@code sh:and}, {@code sh:in}, {@code sh:languageIn} or
 *       {@code sh:ignoredProperties} is evaluated as SHACL says;</li>
 *   <li>any {@code sh:entailment}: this adapter supports no entailment regime;</li>
 *   <li>a {@code sh:target} not typed {@code sh:SPARQLTarget} — one of a custom
 *       {@code sh:SPARQLTargetType}, a {@code sh:JSTarget}, a DASH target such as
 *       {@code dash:AllSubjectsTarget};</li>
 *   <li>any other {@code sh:} predicate RDF4J does not evaluate, such as {@code sh:js},
 *       {@code sh:expression} and {@code sh:values}, a misspelled one, or one of a later SHACL
 *       version;</li>
 *   <li>a DASH constraint such as {@code dash:hasValueIn} or {@code dash:singleLine}, and RDF4J's own
 *       {@code http://rdf4j.org/shacl-extensions#} predicates {@code targetShape},
 *       {@code rdfsSubClassReasoning} and {@code includeInferredStatements}. RDF4J could evaluate
 *       some of these, but another SHACL engine would not, and
 *       {@link ValidationOptions} alone decides about reasoning; this adapter switches both
 *       vocabularies off.</li>
 * </ul>
 *
 * <p>The check runs over the whole shapes graph, so a construct is rejected wherever it sits —
 * nested in another shape, or in a statement no shape reaches. It is <em>used</em> where its term is
 * the predicate of a statement or the type of a {@code sh:target}. A term that is a subject or an
 * object is only mentioned, so the SHACL vocabulary itself may be merged into the shapes graph. The
 * DASH vocabulary may not: it contains SPARQL validators and shapes with repetition paths.</p>
 *
 * <p>Accepted without taking part in the validation is what SHACL excludes from it: the
 * non-validating properties ({@code sh:name}, {@code sh:description}, {@code sh:order},
 * {@code sh:group}, {@code sh:defaultValue}), the terms of a validation report, and declarations
 * nothing uses, such as a {@code sh:SPARQLFunction} or a target type. {@code sh:rule} belongs here
 * too: only {@code sh:entailment sh:Rules} asks a validation to apply rules. So does
 * {@code sh:resultAnnotation}, whose values {@link ShaclResult} has no place for.</p>
 *
 * <p>What this check cannot tell, and what else to know:</p>
 *
 * <ul>
 *   <li>A predicate outside the {@code sh:} namespace has no meaning in SHACL. Apart from the DASH
 *       constraints and RDF4J's extensions named above, such a predicate is taken for an
 *       annotation, even if another vocabulary means it as a constraint.</li>
 *   <li>SPARQL queries are evaluated as RDF4J does with {@code $this} and {@code $currentShape}
 *       bound. The restrictions SHACL puts on them (no {@code MINUS}, no {@code VALUES}, subqueries
 *       returning {@code $this}, no assignment to it) are not checked.</li>
 *   <li><strong>A report can conform although the data does not, where two focus nodes share a value
 *       node.</strong> RDF4J can lose the result for one of the two if a property shape checks its
 *       value nodes by further property shapes, through {@code sh:property}, {@code sh:node},
 *       {@code sh:and} or {@code sh:or}. Ordinary shapes do that. Example:
 *       {@code sh:or ( [ sh:path ex:addr ; sh:property [ sh:path ex:city ; sh:minCount 1 ] ]
 *       [ sh:path ex:mail ; sh:minCount 1 ] )}, and two persons share an address without a city. If
 *       only the first has an e-mail address, the report conforms, although the second violates the
 *       shape. The same can happen inside {@code sh:qualifiedValueShape} and where one {@code sh:not}
 *       is nested in another. A single {@code sh:not} can instead turn the lost result into a
 *       violation that is none. Outside such constructs the report usually still does not conform, but
 *       lacks the result for one of the focus nodes.
 *       <br>One target node is enough: its value nodes are the focus nodes of the nested property
 *       shapes, and two of them can share a node in turn. Example: {@code sh:property [ sh:path ex:addr ;
 *       sh:qualifiedMinCount 1 ; sh:qualifiedValueShape [ sh:property [ sh:path ex:city ;
 *       sh:property [ sh:path ex:name ; sh:minCount 1 ] ] ] ]}, and one person has two addresses in
 *       the same city, which has no name. Neither address counts, yet the report conforms.
 *       <br>The defect depends on the data and most such shapes graphs are evaluated correctly, so
 *       they are not rejected.</li>
 *   <li>A {@code sh:SPARQLTarget} query that computes {@code ?this} is accepted, though the expression
 *       can fail for a row, such as {@code BIND(IRI(?v) AS ?this)} for a value that makes no IRI, or
 *       an aggregate like {@code MAX} over no match. For a row left without {@code ?this} that way,
 *       RDF4J reports on nodes that are no target, or the validation ends in a
 *       {@link ShaclValidationException}. Conversely, a {@code FILTER} is not taken into account: a
 *       query that binds {@code ?this} in an {@code OPTIONAL} and then drops the other rows by
 *       {@code FILTER(BOUND(?this))} is rejected, though valid. Bind {@code ?this} outside the
 *       {@code OPTIONAL} instead.</li>
 *   <li>{@code owl:imports} is not followed, as described under "Shapes-graph links". That includes
 *       the prefixes of a query: only what the ontology named by {@code sh:prefixes} declares itself
 *       with {@code sh:declare} counts. A prefix it merely imports is unknown, and the query is
 *       rejected.</li>
 *   <li>The query of a {@code sh:SPARQLTarget} cannot have a {@code PREFIX} of its own, since RDF4J
 *       embeds it as a subquery; the validation then fails with RDF4J's message. Declare the prefix
 *       with {@code sh:prefixes} and {@code sh:declare}. A {@code sh:sparql} query may have one.</li>
 * </ul>
 *
 * <h2>Two details RDF4J reads differently from SHACL</h2>
 *
 * <p>A shape that is also a class targets the instances of that class. RDF4J sees this only if the
 * shape is typed {@code rdfs:Class} and {@code sh:NodeShape} or {@code sh:PropertyShape} directly;
 * this adapter follows {@code rdfs:subClassOf} in the shapes graph as well, as SHACL does, so a shape
 * typed {@code owl:Class} fires if the shapes graph says that {@code owl:Class} is a subclass of
 * {@code rdfs:Class}. And a {@code sh:sparql} constraint that is {@code sh:deactivated} is skipped,
 * where RDF4J would still run it.</p>
 *
 * <h2>The number of results is not capped</h2>
 *
 * <p>RDF4J caps the validation results it reports, by default at 1000 per constraint. This
 * adapter lifts both the per-constraint and the total cap, so {@link ShaclReport#results()}
 * lists every result RDF4J finds: a data graph with 1500 violations of one constraint yields 1500
 * results. The ones it loses on a shared value node are described above. The report grows with the
 * number of violations; a caller validating large, possibly very broken data holds all of them in
 * memory at once.</p>
 *
 * <h2>Where RDFS axioms may live</h2>
 *
 * <p>With {@link ValidationOptions#rdfsSubClassReasoning()} enabled, this adapter picks the
 * {@code rdfs:subClassOf} axioms up from <em>either</em> input graph — they may sit with the
 * {@code data} or with the {@code shapes}, and both make a shape targeting a superclass fire
 * on subclass-typed instances. Consumers therefore need not merge ontology axioms into their
 * candidate data. Note the axioms must be present <em>somewhere</em>: without them the option
 * is a silent no-op, as described on {@link ValidationOptions}.</p>
 *
 * <h2>Conformance differs from RDF4J's own {@code ValidationReport.conforms()}</h2>
 *
 * <p>RDF4J's native report considers <em>any</em> reported result — regardless of
 * severity — as non-conforming. This adapter instead computes {@link ShaclReport#conforms()}
 * itself: only {@link Severity#VIOLATION} results make the report non-conforming;
 * {@code sh:Warning} and {@code sh:Info} results are carried in
 * {@link ShaclReport#results()} but never flip {@code conforms} to {@code false}.</p>
 *
 * <h2>Every {@code sh:resultMessage} is mapped</h2>
 *
 * <p>All {@code sh:resultMessage} statements of a validation result reach
 * {@link ShaclResult#messages()} as {@link io.kogn.rdf.shacl.ShaclMessage}s with their
 * language tags intact — a shape carrying one message per language surfaces all of them,
 * and this adapter selects none. Their order is whatever the underlying report model
 * yields (in practice the parse order of the shapes graph) and carries no meaning.</p>
 *
 * <h2>RDF lists in the shapes graph must be well-formed</h2>
 *
 * <p>Every value of a list-valued SHACL parameter ({@code sh:in}, {@code sh:languageIn},
 * {@code sh:and}, {@code sh:or}, {@code sh:xone}, {@code sh:ignoredProperties},
 * {@code sh:alternativePath}) and every sequence path must be
 * a well-formed RDF list: each cell carries exactly one {@code rdf:first} and one
 * {@code rdf:rest}, and following {@code rdf:rest} reaches {@code rdf:nil} without visiting a
 * cell twice. A shapes graph that breaks this is rejected with a
 * {@link ShaclValidationException} before RDF4J sees it — RDF4J itself walks such a list
 * until the heap is exhausted.</p>
 *
 * <p>Likewise a blank-node path expression must not contain itself —
 * {@code _:p sh:inversePath _:p}, or a sequence path listing its own head. Such a shapes
 * graph is rejected the same way: RDF4J recurses into it until the stack overflows. An IRI
 * is always a predicate path, so {@code ex:p sh:inversePath ex:p} is no cycle and stays
 * allowed. A node carrying several path operators at once is rejected too; RDF4J would evaluate
 * only one of them.</p>
 *
 * <h2>{@code SERVICE} is refused</h2>
 *
 * <p>Validation opens no network connection. If a SPARQL query in the shapes graph — of a
 * {@code sh:sparql} constraint or a {@code sh:SPARQLTarget} — holds a {@code SERVICE} call, the run
 * ends with a {@link ShaclValidationException} naming the endpoint, or its variable, as soon as the
 * query is to be evaluated. It does not matter where in the query the call sits, what the endpoint
 * is, or whether the data would lead the evaluation to the call. That includes
 * {@code SERVICE SILENT}: SPARQL would carry on as if the call had matched, and the report would
 * rest on an answer nobody gave. The query of a constraint without a focus node is not evaluated,
 * so it is not refused either. Nor is a call with an empty body ({@code SERVICE <e> {}}): RDF4J's
 * parser drops it, so nothing is left to call or to refuse.</p>
 *
 * <h2>Directional language strings are rejected</h2>
 *
 * <p>The port's terms are RDF 1.1, so a literal with a base direction cannot appear in a report. If a
 * SPARQL query in the shapes graph computes one ({@code STRLANGDIR}) as a focus node or a message,
 * the run ends with a {@link ShaclValidationException} rather than a report on a different term.</p>
 *
 * <h2>Long lists and deep nesting are limited by the stack</h2>
 *
 * <p>RDF4J recurses once or more per entry of an {@code sh:in} list and per level of a path
 * expression, of nested shapes and of a nested expression in a SPARQL query. A shapes graph too
 * long or too deep for the stack of the calling thread is rejected with a
 * {@link ShaclValidationException} whose cause chain ends in the {@link StackOverflowError}. There
 * is no fixed limit: it depends on the stack size of the thread ({@code -Xss}). As an order of
 * magnitude, a 1 MB stack holds an {@code sh:in} list of a thousand entries and a nesting of a few
 * hundred levels. A caller that needs more runs the validation on a thread with a larger stack.</p>
 *
 * <h2>Shapes-graph links are ignored</h2>
 *
 * <p>The shapes to validate against are exactly the {@code shapes} argument. A
 * {@code sh:shapesGraph} triple — or an RDF4J {@code rdf4j-ext:DataAndShapesGraphLink} — inside
 * the shapes graph is therefore dropped before RDF4J reads it: RDF4J would take it as a pointer
 * to another shapes graph and skip every shape in the graph it was handed, reporting any data
 * as conforming. This matters for {@code validate(g, g, options)}, where a data graph naming its
 * shapes graph by {@code sh:shapesGraph}, as SHACL suggests, is also the shapes graph. In the
 * data graph the triple stays untouched; it is plain data there. An {@code owl:imports} is not
 * followed either: a caller whose shapes are spread over several graphs passes their union.</p>
 */
public final class ShaclValidationRdf4j implements ShaclValidation {

  /** SHACL parameters whose value RDF4J reads as an RDF list. */
  private static final List<IRI> LIST_PARAMETERS = List.of(SHACL.IN, SHACL.LANGUAGE_IN, SHACL.AND, SHACL.OR, SHACL.XONE,
      SHACL.IGNORED_PROPERTIES, SHACL.ALTERNATIVE_PATH);

  /** Term factory for the port-side result terms. */
  private static final SimpleRdf TERMS = new SimpleRdf();

  /** RDF4J's value for "no limit" on the number of validation results. */
  private static final long NO_LIMIT = -1;

  /** Path operators whose operand is itself a path expression. */
  private static final List<IRI> PATH_OPERATORS = List.of(SHACL.INVERSE_PATH, SHACL.ZERO_OR_MORE_PATH,
      SHACL.ONE_OR_MORE_PATH, SHACL.ZERO_OR_ONE_PATH);

  /** A path node the well-formedness check is inside of, with the operands it has yet to enter. */
  private record PathWalk(Resource node, Iterator<Value> operands) {
  }

  /** Supplies a fresh, uninitialized sail for each input graph of one validation run. */
  private final Supplier<MemoryStore> sailFactory;

  /** Creates a new RDF4J-backed SHACL validator. */
  public ShaclValidationRdf4j() {
    this(MemoryStore::new);
  }

  /**
   * Creates a validator that loads the input graphs into sails from {@code sailFactory}, so a
   * test can reach the failure paths of loading and shutting down a sail.
   */
  ShaclValidationRdf4j(Supplier<MemoryStore> sailFactory) {
    this.sailFactory = Objects.requireNonNull(sailFactory, "sailFactory must not be null");
  }

  @Override
  public ShaclReport validate(ReadableGraph data, ReadableGraph shapes, ValidationOptions options) {
    Objects.requireNonNull(data, "data must not be null");
    Objects.requireNonNull(shapes, "shapes must not be null");
    Objects.requireNonNull(options, "options must not be null");

    List<Sail> sails = new ArrayList<>(2);
    ShaclReport report;
    try {
      report = runValidation(data, shapes, options, sails);
    } catch (RuntimeException | Error e) {
      // A stack overflow can cut RDF4J off between acquiring and releasing a read lock of a
      // MemoryStore, whose shutdown then spins forever. Such a sail holds nothing but heap, so it is
      // left to the garbage collector.
      if (!isStackOverflow(e)) {
        shutDownAfterFailure(sails, e);
      }
      throw e;
    }
    shutDown(sails);
    return report;
  }

  /**
   * Runs one validation; every sail it creates is registered in {@code sails} before it is
   * initialized, so the caller can shut each one down whether the run succeeds or fails.
   */
  private ShaclReport runValidation(ReadableGraph data, ReadableGraph shapes, ValidationOptions options,
      List<Sail> sails) {
    RefusingServiceResolver services = new RefusingServiceResolver();
    ShaclReport report;
    try {
      Sail dataSail = toSail(toModel(data, "data"), services, sails);
      Model shapesModel = asBackendReadsIt(toModel(shapes, "shapes"));
      requireWellFormedLists(shapesModel);
      UnsupportedConstructs.reject(shapesModel);
      Sail shapesSail = toSail(shapesModel, services, sails);
      report = toShaclReport(runBackend(dataSail, shapesSail, options));
    } catch (RuntimeException | Error e) {
      if (isStackOverflow(e)) {
        throw outOfStack(e);
      }
      if (e instanceof RuntimeException) {
        rejectServiceCalls(services, e);
      }
      // ShaclUnsupportedException extends UnsupportedOperationException, not RDF4JException,
      // so it needs its own alternative. RDF4J has only ever been observed handing it over
      // wrapped in a ShaclShapeParsingException; the alternative is the defence against the
      // unwrapped case rather than a path a test can reach.
      if (e instanceof RDF4JException || e instanceof ShaclUnsupportedException) {
        throw new ShaclValidationException("SHACL validation could not be completed: " + e.getMessage(), e);
      }
      throw e;
    }
    rejectServiceCalls(services, null);
    return report;
  }

  /**
   * Lets RDF4J validate and returns its report. The port keeps {@link NullPointerException} for a
   * {@code null} argument, so one RDF4J runs into — on a target row without {@code ?this}, say — is
   * translated here, where only RDF4J's code runs.
   */
  private static Model runBackend(Sail data, Sail shapes, ValidationOptions options) {
    try {
      return ShaclValidator.builder()
          .setRdfsSubClassReasoning(options.rdfsSubClassReasoning())
          .setEclipseRdf4jShaclExtensions(false)
          .setDashDataShapes(false)
          .setValidationResultsLimitPerConstraint(NO_LIMIT)
          .setValidationResultsLimitTotal(NO_LIMIT)
          .withShapes(shapes)
          .build()
          .validate(data)
          .asModel();
    } catch (NullPointerException e) {
      throw new ShaclValidationException("SHACL validation could not be completed: " + e.getMessage(), e);
    }
  }

  /** Whether {@code failure} is a stack overflow or was caused by one; RDF4J and its caches wrap them. */
  private static boolean isStackOverflow(Throwable failure) {
    for (Throwable current = failure; current != null; current = current.getCause()) {
      if (current instanceof StackOverflowError) {
        return true;
      }
    }
    return false;
  }

  private static ShaclValidationException outOfStack(Throwable overflow) {
    return new ShaclValidationException(
        "SHACL validation ran out of stack: a list in the shapes graph is too long, or "
            + "its shapes, path expressions or SPARQL queries are nested too deep, for the stack size of this thread",
        overflow);
  }

  /**
   * Fails a run in which a {@code SERVICE} call was refused, whether the refusal ended it in
   * {@code failure} or left a report that must not be handed out.
   */
  private static void rejectServiceCalls(RefusingServiceResolver services, Throwable failure) {
    services.refusedEndpoint().ifPresent(endpoint -> {
      throw new ShaclValidationException("a SPARQL query in the shapes graph calls SERVICE " + endpoint
          + ", which is not available during SHACL validation", failure);
    });
  }

  /**
   * Shuts the sails of a failed run down without letting a second failure replace the first:
   * whatever a shutdown throws is attached to {@code failure} as suppressed.
   */
  private static void shutDownAfterFailure(List<Sail> sails, Throwable failure) {
    for (Sail sail : sails.reversed()) {
      try {
        sail.shutDown();
      } catch (RuntimeException e) {
        failure.addSuppressed(e);
      }
    }
  }

  /**
   * Shuts the sails of a successful run down. Every sail gets its shutdown even if an earlier
   * one fails; a failure is reported as the neutral exception, since no report can be handed out
   * for a run whose backend did not come down cleanly.
   */
  private static void shutDown(List<Sail> sails) {
    ShaclValidationException failure = null;
    for (Sail sail : sails.reversed()) {
      try {
        sail.shutDown();
      } catch (RuntimeException e) {
        if (failure == null) {
          failure = new ShaclValidationException("the backend could not be shut down: " + e.getMessage(), e);
        } else {
          failure.addSuppressed(e);
        }
      }
    }
    if (failure != null) {
      throw failure;
    }
  }

  /**
   * Converts one input graph into an RDF4J model.
   *
   * <p>The conversion is where a term {@code rdf-terms} accepts but RDF4J does not — a
   * literal whose lexical form does not fit its datatype, say — fails, as an
   * {@link IllegalArgumentException} out of RDF4J's validating value factory. That is a
   * backend disagreement about the input, not a defect in the caller's call, so it is
   * translated like any other reason no report can be produced; {@code role} names which
   * of the two graphs was at fault, which the exception itself does not say.</p>
   */
  private static Model toModel(ReadableGraph graph, String role) {
    try {
      return GraphModelConverter.toModel(graph);
    } catch (IllegalArgumentException e) {
      throw new ShaclValidationException("the " + role + " graph could not be handed to the backend: " + e.getMessage(),
          e);
    }
  }

  /**
   * Rejects a shapes graph whose list-valued parameters or sequence paths are not
   * well-formed RDF lists, or whose path expressions are cyclic, as described on the class.
   *
   * <p>The check runs over the whole shapes graph, not just the shapes RDF4J would pick up,
   * so a stray malformed {@code sh:in} that no shape reaches is rejected too.</p>
   */
  private static void requireWellFormedLists(Model shapes) {
    Set<Resource> checkedPaths = new HashSet<>();
    for (IRI parameter : LIST_PARAMETERS) {
      for (Statement statement : shapes.filter(null, parameter, null)) {
        listElements(shapes, statement.getObject(), parameter);
        if (SHACL.ALTERNATIVE_PATH.equals(parameter)) {
          requireWellFormedPath(shapes, statement.getSubject(), checkedPaths);
        }
      }
    }
    for (Value path : shapes.filter(null, SHACL.PATH, null).objects()) {
      requireWellFormedPath(shapes, path, checkedPaths);
    }
  }

  /**
   * Walks one path expression. Only a blank node is expanded, as RDF4J does: an IRI is
   * always a predicate path, whatever triples it carries itself. A blank node carrying
   * {@code rdf:first} or {@code rdf:rest} is a sequence path and must be a well-formed list;
   * the elements of a sequence or {@code sh:alternativePath} list and the operands of the
   * other path operators are walked in turn — every constructor RDF4J's
   * {@code Path.buildPath} descends into. A path expression that contains itself is
   * rejected: {@code enclosing} holds the nodes the walk is currently inside of. A node
   * reached twice without being its own operand — the same path shared by two alternatives,
   * say — is no cycle; {@code checked} holds the nodes already walked in full, so such
   * sharing is checked once. The walk keeps its own stack, so its depth is not limited by the
   * thread's.
   */
  private static void requireWellFormedPath(Model shapes, Value path, Set<Resource> checked) {
    Set<Resource> enclosing = new HashSet<>();
    Deque<PathWalk> walks = new ArrayDeque<>();
    enterPath(shapes, path, enclosing, checked).ifPresent(walks::push);
    while (!walks.isEmpty()) {
      PathWalk walk = walks.peek();
      if (walk.operands().hasNext()) {
        enterPath(shapes, walk.operands().next(), enclosing, checked).ifPresent(walks::push);
      } else {
        walks.pop();
        enclosing.remove(walk.node());
        checked.add(walk.node());
      }
    }
  }

  /** Starts the walk of {@code path}, or returns empty if it is no node to expand or already checked. */
  private static Optional<PathWalk> enterPath(Model shapes, Value path, Set<Resource> enclosing,
      Set<Resource> checked) {
    if (!(path instanceof BNode node) || checked.contains(node)) {
      return Optional.empty();
    }
    if (!enclosing.add(node)) {
      throw new ShaclValidationException(
          "the shapes graph holds a cyclic path expression: " + node + " is an operand of itself", null);
    }
    return Optional.of(new PathWalk(node, pathOperands(shapes, node).iterator()));
  }

  private static List<Value> pathOperands(Model shapes, BNode node) {
    List<Value> operands = new ArrayList<>();
    boolean sequence = shapes.contains(node, RDF.FIRST, null) || shapes.contains(node, RDF.REST, null);
    long operators = shapes.filter(node, null, null).stream().filter(ShaclValidationRdf4j::isPathOperator).count();
    if (operators + (sequence ? 1 : 0) > 1) {
      throw new ShaclValidationException("the shapes graph holds a path expression with several path operators on one "
          + "node, " + node + "; the RDF4J backend would evaluate only one of them", null);
    }
    if (sequence) {
      operands.addAll(listElements(shapes, node, SHACL.PATH));
    }
    for (Value alternatives : shapes.filter(node, SHACL.ALTERNATIVE_PATH, null).objects()) {
      operands.addAll(listElements(shapes, alternatives, SHACL.ALTERNATIVE_PATH));
    }
    for (IRI operator : PATH_OPERATORS) {
      operands.addAll(shapes.filter(node, operator, null).objects());
    }
    return operands;
  }

  private static boolean isPathOperator(Statement statement) {
    return SHACL.ALTERNATIVE_PATH.equals(statement.getPredicate()) || PATH_OPERATORS.contains(statement.getPredicate());
  }

  private static List<Value> listElements(Model shapes, Value head, IRI parameter) {
    List<Value> elements = new ArrayList<>();
    Set<Resource> cells = new HashSet<>();
    Value current = head;
    while (!RDF.NIL.equals(current)) {
      if (!(current instanceof Resource cell)) {
        throw malformedList(parameter, head, "a list cell is the literal " + current);
      }
      if (!cells.add(cell)) {
        throw malformedList(parameter, head, "it is cyclic, cell " + cell + " is reached twice");
      }
      Set<Value> firsts = shapes.filter(cell, RDF.FIRST, null).objects();
      Set<Value> rests = shapes.filter(cell, RDF.REST, null).objects();
      if (firsts.size() != 1 || rests.size() != 1) {
        throw malformedList(parameter, head, "cell " + cell + " has " + firsts.size() + " rdf:first and " + rests.size()
            + " rdf:rest values instead of exactly one each");
      }
      elements.add(firsts.iterator().next());
      current = rests.iterator().next();
    }
    return elements;
  }

  private static ShaclValidationException malformedList(IRI parameter, Value head, String reason) {
    return new ShaclValidationException(
        "the shapes graph holds a malformed RDF list as a value of " + parameter + " (list " + head + "): " + reason,
        null);
  }

  /**
   * Returns the shapes graph with the few statements changed RDF4J reads differently from SHACL, as
   * described on the class: the links to other shapes graphs and the deactivated
   * {@code sh:sparql} constraints are dropped, and a shape that is a class names itself as its
   * {@code sh:targetClass}. The remaining {@code rdf4j-ext:} predicates of a graph link carry no
   * meaning once its type is gone.
   */
  private static Model asBackendReadsIt(Model shapes) {
    Model result = new LinkedHashModel(shapes);
    result.remove(null, SHACL.SHAPES_GRAPH, null);
    result.remove(null, RDF.TYPE, RSX.DataAndShapesGraphLink);
    for (Statement statement : shapes.filter(null, SHACL.SPARQL, null)) {
      if (statement.getObject() instanceof Resource constraint && shapes.filter(constraint, SHACL.DEACTIVATED, null)
          .objects()
          .stream()
          .anyMatch(UnsupportedConstructs::isTrue)) {
        result.remove(statement.getSubject(), SHACL.SPARQL, constraint);
      }
    }
    Set<Resource> shapesByType = instances(shapes, SHACL.NODE_SHAPE);
    shapesByType.addAll(instances(shapes, SHACL.PROPERTY_SHAPE));
    for (Resource shapeClass : instances(shapes, RDFS.CLASS)) {
      if (shapeClass instanceof IRI && shapesByType.contains(shapeClass)) {
        result.add(shapeClass, SHACL.TARGET_CLASS, shapeClass);
      }
    }
    return result;
  }

  /** The SHACL instances of {@code type}: the nodes typed with it or with a subclass, at any depth. */
  private static Set<Resource> instances(Model shapes, IRI type) {
    Set<Resource> instances = new HashSet<>();
    Set<Resource> classes = new HashSet<>(Set.of(type));
    Deque<Resource> pending = new ArrayDeque<>(classes);
    while (!pending.isEmpty()) {
      Resource current = pending.pop();
      instances.addAll(shapes.filter(null, RDF.TYPE, current).subjects());
      for (Resource subclass : shapes.filter(null, RDFS.SUBCLASSOF, current).subjects()) {
        if (classes.add(subclass)) {
          pending.push(subclass);
        }
      }
    }
    return instances;
  }

  private Sail toSail(Model model, RefusingServiceResolver services, List<Sail> sails) {
    MemoryStore sail = sailFactory.get();
    sails.add(sail);
    sail.setEvaluationStrategyFactory(new ServiceRefusingStrategyFactory(services));
    sail.init();
    try (SailConnection connection = sail.getConnection()) {
      connection.begin();
      for (Statement statement : model) {
        connection.addStatement(statement.getSubject(), statement.getPredicate(), statement.getObject());
      }
      connection.commit();
    }
    return sail;
  }

  private static ShaclReport toShaclReport(Model model) {
    List<ShaclResult> results = model.filter(null, RDF.TYPE, SHACL.VALIDATION_RESULT)
        .subjects()
        .stream()
        .map(resultId -> toShaclResult(model, resultId))
        .toList();
    boolean conforms = results.stream().noneMatch(result -> result.severity() == Severity.VIOLATION);
    return new ShaclReport(conforms, results);
  }

  private static ShaclResult toShaclResult(Model model, Resource resultId) {
    RDFTerm focusNode = firstObject(model, resultId, SHACL.FOCUS_NODE).map(ShaclValidationRdf4j::toTerm)
        .orElseThrow(() -> new ShaclValidationException(
            "the backend reported a validation result without sh:focusNode: " + resultId, null));
    String path = firstObject(model, resultId, SHACL.RESULT_PATH).map(resultPath -> toPropertyPath(model, resultPath))
        .orElse(null);
    Value severityValue = firstObject(model, resultId, SHACL.RESULT_SEVERITY).orElse(SHACL.VIOLATION);
    IRI severityIRI = severityValue instanceof IRI iri ? iri : SHACL.VIOLATION;
    List<ShaclMessage> messages = model.filter(resultId, SHACL.RESULT_MESSAGE, null)
        .stream()
        .map(Statement::getObject)
        .map(ShaclValidationRdf4j::toShaclMessage)
        .toList();
    return new ShaclResult(focusNode, path, toSeverity(severityIRI), TERMS.createIRI(severityIRI.stringValue()),
        messages);
  }

  private static RDFTerm toTerm(Value value) {
    if (value instanceof IRI iri) {
      return TERMS.createIRI(iri.stringValue());
    }
    if (value instanceof BNode bnode) {
      return TERMS.createBlankNode(bnode.getID());
    }
    Literal literal = requireNoDirection((Literal) value);
    return literal.getLanguage()
        .map(tag -> TERMS.createLiteral(literal.getLabel(), tag))
        .orElseGet(() -> TERMS.createLiteral(literal.getLabel(), TERMS.createIRI(literal.getDatatype().stringValue())));
  }

  /**
   * Returns {@code literal}, or rejects it if it carries a base direction, which the port's terms
   * cannot express. No input graph holds one, but a query in the shapes graph can compute one.
   */
  private static Literal requireNoDirection(Literal literal) {
    if (literal.getBaseDirection() != Literal.BaseDirection.NONE) {
      throw new ShaclValidationException("a SPARQL query in the shapes graph computed " + literal
          + ", an RDF 1.2 directional language string the port data model does not support", null);
    }
    return literal;
  }

  /**
   * Renders an {@code sh:resultPath} value in SPARQL property path syntax. Composite
   * operators are parenthesized wherever precedence requires it, so the output parses
   * back to the same path.
   */
  static String toPropertyPath(Model model, Value path) {
    if (path instanceof IRI iri) {
      return "<" + iri.stringValue() + ">";
    }
    if (!(path instanceof Resource node)) {
      throw new IllegalStateException("sh:resultPath value is a literal, not a path expression: " + path);
    }
    Optional<Value> inverse = firstObject(model, node, SHACL.INVERSE_PATH);
    if (inverse.isPresent()) {
      return "^" + operand(model, inverse.get());
    }
    Optional<Value> alternative = firstObject(model, node, SHACL.ALTERNATIVE_PATH);
    if (alternative.isPresent()) {
      List<Value> alternatives = listItems(model, alternative.get());
      if (alternatives.isEmpty()) {
        final boolean emptyList = RDF.NIL.equals(alternative.get());
        throw new IllegalStateException("sh:alternativePath of node " + node
            + (emptyList ? " is an empty list" : " is not a list: " + alternative.get()));
      }
      return String.join("|", alternatives.stream().map(item -> toPropertyPath(model, item)).toList());
    }
    Optional<Value> zeroOrMore = firstObject(model, node, SHACL.ZERO_OR_MORE_PATH);
    if (zeroOrMore.isPresent()) {
      return operand(model, zeroOrMore.get()) + "*";
    }
    Optional<Value> oneOrMore = firstObject(model, node, SHACL.ONE_OR_MORE_PATH);
    if (oneOrMore.isPresent()) {
      return operand(model, oneOrMore.get()) + "+";
    }
    Optional<Value> zeroOrOne = firstObject(model, node, SHACL.ZERO_OR_ONE_PATH);
    if (zeroOrOne.isPresent()) {
      return operand(model, zeroOrOne.get()) + "?";
    }
    List<Value> items = listItems(model, node);
    if (items.isEmpty()) {
      throw new IllegalStateException(
          "sh:resultPath node " + node + " is neither a known path expression nor a non-empty list");
    }
    return String.join("/", items.stream().map(item -> sequenceItem(model, item)).toList());
  }

  private static String operand(Model model, Value path) {
    String rendered = toPropertyPath(model, path);
    return path instanceof IRI ? rendered : "(" + rendered + ")";
  }

  private static String sequenceItem(Model model, Value path) {
    String rendered = toPropertyPath(model, path);
    return isAlternative(model, path) ? "(" + rendered + ")" : rendered;
  }

  private static boolean isAlternative(Model model, Value path) {
    return path instanceof Resource node && firstObject(model, node, SHACL.ALTERNATIVE_PATH).isPresent();
  }

  private static List<Value> listItems(Model model, Value head) {
    List<Value> items = new ArrayList<>();
    Value current = head;
    Set<Value> seen = new HashSet<>();
    while (current instanceof Resource node && !RDF.NIL.equals(node) && seen.add(node)) {
      firstObject(model, node, RDF.FIRST).ifPresent(items::add);
      current = firstObject(model, node, RDF.REST).orElse(null);
    }
    return items;
  }

  /**
   * Maps one {@code sh:resultMessage} object, keeping its language tag.
   *
   * <p>A tag reported as blank is mapped to {@code null} here rather than handed on.
   * That is not a disagreement with {@link ShaclMessage}, which <em>rejects</em> a blank
   * tag: the type stays strict because {@code ""} is not a language, and this boundary
   * maps to "untagged" beforehand so a backend artifact would degrade to an untagged
   * message instead of throwing out of a validation run. RDF4J does not produce such a
   * literal — an {@code rdf:langString} with an empty tag is not constructible through
   * Rio — so no test reaches this branch; it guards the port's invariant against a
   * backend that behaves differently, at no cost.</p>
   */
  private static ShaclMessage toShaclMessage(Value message) {
    if (message instanceof Literal messageLiteral) {
      Literal literal = requireNoDirection(messageLiteral);
      String language = literal.getLanguage().filter(tag -> !tag.isBlank()).orElse(null);
      return new ShaclMessage(literal.getLabel(), language);
    }
    return ShaclMessage.untagged(message.stringValue());
  }

  private static Severity toSeverity(Value severityIRI) {
    if (SHACL.WARNING.equals(severityIRI)) {
      return Severity.WARNING;
    }
    if (SHACL.INFO.equals(severityIRI)) {
      return Severity.INFO;
    }
    return Severity.VIOLATION;
  }

  private static Optional<Value> firstObject(Model model, Resource subject, IRI predicate) {
    return model.filter(subject, predicate, null).stream().map(Statement::getObject).findFirst();
  }
}
