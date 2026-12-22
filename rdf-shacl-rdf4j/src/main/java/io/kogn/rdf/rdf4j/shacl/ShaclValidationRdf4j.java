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
import org.eclipse.rdf4j.model.vocabulary.DASH;
import org.eclipse.rdf4j.model.vocabulary.RDF;
import org.eclipse.rdf4j.model.vocabulary.RSX;
import org.eclipse.rdf4j.model.vocabulary.SHACL;
import org.eclipse.rdf4j.sail.Sail;
import org.eclipse.rdf4j.sail.SailConnection;
import org.eclipse.rdf4j.sail.memory.MemoryStore;
import org.eclipse.rdf4j.sail.shacl.ShaclValidator;
import org.eclipse.rdf4j.sail.shacl.ast.ShaclUnsupportedException;
import org.eclipse.rdf4j.sail.shacl.results.ValidationReport;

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
 * <h2>RDF4J's proprietary SHACL extensions are switched off</h2>
 *
 * <p>This adapter always builds with {@code setEclipseRdf4jShaclExtensions(false)}, which
 * makes RDF4J's {@code http://rdf4j.org/shacl-extensions#} vocabulary (below:
 * {@code rdf4j-ext:}) inert <em>as a whole</em>: a shapes graph may carry those predicates
 * and gets no error for it, they simply carry no meaning here. Two consequences are worth
 * naming:</p>
 *
 * <ul>
 *   <li>{@code rdf4j-ext:rdfsSubClassReasoning} on a shape does not override
 *       {@link ValidationOptions} for that shape. {@link ValidationOptions} is the sole
 *       authority over reasoning behavior; a shapes graph cannot silently flip a setting the
 *       caller made explicit.</li>
 *   <li>{@code rdf4j-ext:targetShape} selects nothing, so a shape whose <em>only</em> target
 *       is that predicate has no target at all and never fires. The failure mode is a
 *       <strong>silently conforming report</strong>, not an error — shapes that relied on it
 *       have to target with standard SHACL instead ({@code sh:targetClass},
 *       {@code sh:targetNode}, {@code sh:targetSubjectsOf}, {@code sh:targetObjectsOf}).
 *       {@code rdf4j-ext:includeInferredStatements} is inert likewise, though it would change
 *       nothing here anyway: both graphs are loaded into plain in-memory sails with no
 *       inferencer, so there are no inferred statements to include.</li>
 * </ul>
 *
 * <p>Dropping the whole vocabulary is deliberate for a backend-neutral port: a second SHACL
 * engine would not know these predicates, so honoring them here would make identical shapes
 * with identical {@link ValidationOptions} validate differently per backend — exactly the
 * leak the port exists to prevent.</p>
 *
 * <p>RDF4J's DASH data shapes are switched off for the same reason
 * ({@code setDashDataShapes(false)}): DASH targets such as {@code dash:AllSubjectsTarget}
 * select nothing, so a shape whose only target is one of them never fires — again a
 * silently conforming report, not an error. DASH's list-valued {@code dash:hasValueIn} is
 * still checked for well-formedness below, since that check runs over the whole shapes
 * graph.</p>
 *
 * <h2>Every result is reported</h2>
 *
 * <p>RDF4J caps the validation results it reports, by default at 1000 per constraint. This
 * adapter lifts both the per-constraint and the total cap, so {@link ShaclReport#results()}
 * lists every result: a data graph with 1500 violations of one constraint yields 1500
 * results. The report grows with the number of violations; a caller validating large,
 * possibly very broken data holds all of them in memory at once.</p>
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
 * {@code sh:alternativePath}, DASH's {@code dash:hasValueIn}) and every sequence path must be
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
 * allowed.</p>
 *
 * <h2>SHACL Core and SHACL-SPARQL constructs RDF4J does not evaluate are rejected</h2>
 *
 * <p>RDF4J accepts some SHACL constructs without evaluating them: it switches off a property
 * shape whose path holds a repetition, has no validation plan for {@code sh:xone}, and never
 * runs a SHACL-SPARQL constraint component. In each case the report conforms for data the shapes
 * forbid — or, under {@code sh:not}, fails for data they allow. A shapes graph using any of the
 * following is therefore rejected with a {@link ShaclValidationException} before RDF4J sees
 * it:</p>
 *
 * <ul>
 *   <li>a repetition path — {@code sh:zeroOrMorePath}, {@code sh:oneOrMorePath} or
 *       {@code sh:zeroOrOnePath} — at any depth of a path expression, also inside a sequence,
 *       an alternative or an inverse path;</li>
 *   <li>{@code sh:xone}, on a node or a property shape; it is not rewritten into
 *       {@code sh:or}, {@code sh:and} and {@code sh:not};</li>
 *   <li>a SHACL-SPARQL constraint component, i.e. any {@code sh:validator},
 *       {@code sh:nodeValidator} or {@code sh:propertyValidator}.</li>
 * </ul>
 *
 * <p>The check runs over the whole shapes graph, so the construct is rejected wherever it sits —
 * nested in {@code sh:or}, {@code sh:and}, {@code sh:not}, {@code sh:node} or
 * {@code sh:qualifiedValueShape}, or in a statement no shape reaches.
 * SPARQL-based constraints ({@code sh:sparql}) are evaluated and stay allowed, as do sequence,
 * alternative and inverse paths.</p>
 *
 * <p>This list is complete for SHACL Core and the SHACL-SPARQL constraints, the scope of the
 * port's promise. Outside that scope RDF4J still accepts constructs without evaluating them, and
 * this adapter does not reject them; a shape relying on one can yield a <strong>silently
 * conforming report</strong>:</p>
 *
 * <ul>
 *   <li>a SHACL Advanced Features target other than {@code sh:SPARQLTarget} — a value of
 *       {@code sh:target} typed with a custom {@code sh:SPARQLTargetType}, for instance, selects
 *       nothing;</li>
 *   <li>any {@code sh:} predicate RDF4J does not know, such as SHACL-JS ({@code sh:js},
 *       {@code sh:jsValidator}, ...) or the SHACL Advanced Features' {@code sh:expression} —
 *       RDF4J only logs a warning;</li>
 *   <li>DASH, constraints ({@code dash:hasValueIn}, ...) as well as targets, and RDF4J's own
 *       {@code rdf4j-ext:} vocabulary, both switched off as described above.</li>
 * </ul>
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
 * data graph the triple stays untouched; it is plain data there.</p>
 */
public final class ShaclValidationRdf4j implements ShaclValidation {

  /** SHACL (and DASH) parameters whose value RDF4J reads as an RDF list. */
  private static final List<IRI> LIST_PARAMETERS = List.of(SHACL.IN, SHACL.LANGUAGE_IN, SHACL.AND, SHACL.OR, SHACL.XONE,
      SHACL.IGNORED_PROPERTIES, SHACL.ALTERNATIVE_PATH, DASH.hasValueIn);

  /** Term factory for the port-side result terms. */
  private static final SimpleRdf TERMS = new SimpleRdf();

  /** RDF4J's value for "no limit" on the number of validation results. */
  private static final long NO_LIMIT = -1;

  /** Path operators whose operand is itself a path expression. */
  private static final List<IRI> PATH_OPERATORS = List.of(SHACL.INVERSE_PATH, SHACL.ZERO_OR_MORE_PATH,
      SHACL.ONE_OR_MORE_PATH, SHACL.ZERO_OR_ONE_PATH);

  /**
   * Predicates of the SHACL constructs RDF4J accepts without evaluating them: the repetition path
   * operators, {@code sh:xone} and the validator properties of a SHACL-SPARQL constraint
   * component.
   */
  private static final List<IRI> IGNORED_CONSTRUCTS = List.of(SHACL.ZERO_OR_MORE_PATH, SHACL.ONE_OR_MORE_PATH,
      SHACL.ZERO_OR_ONE_PATH, SHACL.XONE, SHACL.VALIDATOR_PROP, SHACL.NODE_VALIDATOR, SHACL.PROPERTY_VALIDATOR);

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
      Model shapesModel = toModel(shapes, "shapes");
      requireWellFormedLists(shapesModel);
      rejectIgnoredConstructs(shapesModel);
      Sail shapesSail = toSail(withoutShapesGraphLinks(shapesModel), services, sails);
      ValidationReport backendReport = ShaclValidator.builder()
          .setRdfsSubClassReasoning(options.rdfsSubClassReasoning())
          .setEclipseRdf4jShaclExtensions(false)
          .setDashDataShapes(false)
          .setValidationResultsLimitPerConstraint(NO_LIMIT)
          .setValidationResultsLimitTotal(NO_LIMIT)
          .withShapes(shapesSail)
          .build()
          .validate(dataSail);
      report = toShaclReport(backendReport);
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
   * Rejects a shapes graph that uses a construct RDF4J would silently ignore, as described on the
   * class. Like the list check, it runs over the whole shapes graph, whether or not a shape reaches
   * the statement.
   */
  private static void rejectIgnoredConstructs(Model shapes) {
    for (IRI construct : IGNORED_CONSTRUCTS) {
      Optional<Resource> user = shapes.filter(null, construct, null).subjects().stream().findFirst();
      if (user.isPresent()) {
        throw new ShaclValidationException("the shapes graph uses " + construct.stringValue() + " (on " + user.get()
            + "), which the RDF4J backend does not evaluate; it would report conformance it never checked", null);
      }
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
    if (shapes.contains(node, RDF.FIRST, null) || shapes.contains(node, RDF.REST, null)) {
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
   * Drops the statements RDF4J reads as a redirection to other shapes graphs, as described on
   * the class: every {@code sh:shapesGraph} triple and every {@code rdf:type} triple naming
   * {@link RSX#DataAndShapesGraphLink}. The remaining {@code rdf4j-ext:} predicates of such a
   * link are inert once its type is gone.
   */
  private static Model withoutShapesGraphLinks(Model shapes) {
    if (!shapes.contains(null, SHACL.SHAPES_GRAPH, null)
        && !shapes.contains(null, RDF.TYPE, RSX.DataAndShapesGraphLink)) {
      return shapes;
    }
    Model copy = new LinkedHashModel(shapes);
    copy.remove(null, SHACL.SHAPES_GRAPH, null);
    copy.remove(null, RDF.TYPE, RSX.DataAndShapesGraphLink);
    return copy;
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

  private static ShaclReport toShaclReport(ValidationReport report) {
    Model model = report.asModel();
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
    Literal literal = (Literal) value;
    return literal.getLanguage()
        .map(tag -> TERMS.createLiteral(literal.getLabel(), tag))
        .orElseGet(() -> TERMS.createLiteral(literal.getLabel(), TERMS.createIRI(literal.getDatatype().stringValue())));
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
    if (message instanceof Literal literal) {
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
