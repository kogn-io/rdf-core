// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.rdf4j.dataset;

import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;

import org.eclipse.rdf4j.model.Resource;
import org.eclipse.rdf4j.model.Statement;
import org.eclipse.rdf4j.model.Value;
import org.eclipse.rdf4j.model.ValueFactory;
import org.eclipse.rdf4j.model.impl.SimpleValueFactory;
import org.eclipse.rdf4j.model.util.Values;
import org.eclipse.rdf4j.rio.RDFWriter;
import org.eclipse.rdf4j.rio.helpers.BasicWriterSettings;
import org.eclipse.rdf4j.rio.ntriples.NTriplesWriter;
import org.eclipse.rdf4j.rio.turtle.TurtleUtil;
import org.eclipse.rdf4j.rio.turtle.TurtleWriter;
import org.eclipse.rdf4j.rio.turtle.TurtleWriterSettings;

import io.kogn.rdf.dataset.GraphExport;
import io.kogn.rdf.dataset.RdfExportException;
import io.kogn.rdf.rdf4j.internal.RDF4JConverters;
import io.kogn.rdf.terms.BlankNode;
import io.kogn.rdf.terms.BlankNodeOrIRI;
import io.kogn.rdf.terms.RDFTerm;
import io.kogn.rdf.terms.ReadableGraph;
import io.kogn.rdf.terms.Triple;

/**
 * RDF4J-based implementation of {@link GraphExport}, writing {@code text/turtle} and
 * {@code application/n-triples}.
 *
 * <p>Like {@link GraphImportRdf4j} it needs no {@code Repository}; it holds no state, and one
 * instance can serve any number of threads.</p>
 *
 * <p><strong>A fixed list of formats.</strong> The writers are created here, not looked up in
 * RDF4J's writer registry: otherwise the formats on offer would depend on the caller's classpath,
 * and untested ones would be among them.</p>
 *
 * <p><strong>Converted completely, then written.</strong> The graph is read once and every term
 * converted before the writer is created, through the conversion {@code GraphStoreRdf4j#add}
 * applies, so a refused term is reported before the first byte. This holds a second copy of the
 * triples in memory for the duration of the call.</p>
 *
 * <p><strong>Own blank node labels.</strong> Blank nodes are labelled {@code b0}, {@code b1}, … in
 * the order they are met. RDF4J's writers escape characters a label may not contain without
 * keeping the results apart: the nodes {@code a b} and {@code a20b} would both become
 * {@code _:a20b}.</p>
 *
 * <p><strong>Literals are written in full.</strong> As in {@link DatasetExportRdf4j}, the Turtle
 * writer's abbreviation of numbers and booleans is switched off, because it normalizes them.</p>
 */
public class GraphExportRdf4j implements GraphExport {

  private static final Map<String, WriterFactory> WRITERS = writers();

  /** Creates the export port; it holds no state. */
  public GraphExportRdf4j() {
    // Stateless: every call creates its own writer.
  }

  private static Map<String, WriterFactory> writers() {
    final Map<String, WriterFactory> writers = new LinkedHashMap<>();
    writers.put("text/turtle", PrefixedTurtleWriter::new);
    writers.put("application/n-triples", (out, prefixes) -> new NTriplesWriter(out));
    return Collections.unmodifiableMap(writers);
  }

  @Override
  public Set<String> mediaTypes() {
    return WRITERS.keySet();
  }

  @Override
  public void write(final OutputStream out, final ReadableGraph graph, final String mediaType,
      final Map<String, String> prefixes) {
    Objects.requireNonNull(out, "out must not be null");
    Objects.requireNonNull(graph, "graph must not be null");
    Objects.requireNonNull(mediaType, "mediaType must not be null");
    Objects.requireNonNull(prefixes, "prefixes must not be null");
    final Map<String, String> prefixesByNamespace = prefixesByNamespace(prefixes);
    final WriterFactory factory = writerFactory(mediaType);
    final List<Statement> statements = new StatementConverter().convert(graph);
    try {
      final RDFWriter writer = factory.create(out, prefixesByNamespace);
      writer.startRDF();
      statements.forEach(writer::handleStatement);
      writer.endRDF();
    } catch (final RuntimeException e) {
      // RDFHandlerException is where RDF4J wraps the sink's IOException. Caught broadly so that no
      // backend type leaks through the port; the arguments were checked and the caller's graph
      // read before this block, so the catch cannot mask a failure of those.
      throw new RdfExportException("failed to write the graph as " + mediaType, e);
    }
  }

  private static WriterFactory writerFactory(final String mediaType) {
    final WriterFactory factory = WRITERS.get(mediaType.toLowerCase(Locale.ROOT));
    if (factory == null) {
      throw new IllegalArgumentException(
          "unknown media type '" + mediaType + "', available: " + String.join(", ", WRITERS.keySet()));
    }
    return factory;
  }

  /**
   * Checks the caller's prefixes and turns them around for the writer, which looks a prefix up by
   * its namespace.
   *
   * @param prefixes prefix names mapped to namespace IRIs
   * @return namespace IRIs mapped to prefix names; of several prefixes for one namespace, the first
   * @throws NullPointerException if a prefix or namespace is {@code null}
   * @throws IllegalArgumentException if a prefix name is not valid or a namespace not an absolute IRI
   */
  private static Map<String, String> prefixesByNamespace(final Map<String, String> prefixes) {
    final Map<String, String> byNamespace = new LinkedHashMap<>();
    prefixes.forEach((prefix, namespace) -> {
      Objects.requireNonNull(prefix, "a prefix must not be null");
      Objects.requireNonNull(namespace, () -> "the namespace of prefix '" + prefix + "' must not be null");
      if (!isValidPrefix(prefix)) {
        throw new IllegalArgumentException("not a valid prefix name: '" + prefix + "'");
      }
      requireAbsoluteIRI(prefix, namespace);
      byNamespace.putIfAbsent(namespace, prefix);
    });
    return byNamespace;
  }

  /**
   * Checks a prefix name against the production {@code PN_PREFIX} of Turtle, or for being empty.
   * RDF4J's own {@code TurtleUtil.isPN_PREFIX} is not used: it refuses valid names holding a dot
   * ({@code a.b}) or a character outside the Basic Multilingual Plane.
   */
  private static boolean isValidPrefix(final String prefix) {
    if (prefix.isEmpty()) {
      return true;
    }
    return TurtleUtil.isPN_CHARS_BASE(prefix.codePointAt(0)) && !prefix.endsWith(".")
        && prefix.codePoints().allMatch(c -> TurtleUtil.isPN_CHARS(c) || c == '.');
  }

  private static void requireAbsoluteIRI(final String prefix, final String namespace) {
    try {
      Values.iri(namespace);
    } catch (final IllegalArgumentException e) {
      throw new IllegalArgumentException(
          "the namespace of prefix '" + prefix + "' is not an absolute IRI: '" + namespace + "'", e);
    }
  }

  /** Creates the RDF4J writer of one format. */
  @FunctionalInterface
  private interface WriterFactory {

    /**
     * Creates a writer for one document.
     *
     * @param out the caller's stream
     * @param prefixesByNamespace the checked prefixes, by namespace IRI
     * @return the writer, not started
     */
    RDFWriter create(OutputStream out, Map<String, String> prefixesByNamespace);
  }

  /** Converts the triples of one graph, giving each of its blank nodes a label of our own. */
  private static final class StatementConverter {

    private final ValueFactory values = SimpleValueFactory.getInstance();
    private final Map<String, Resource> blankNodes = new HashMap<>();

    List<Statement> convert(final ReadableGraph graph) {
      final List<Statement> statements = new ArrayList<>();
      try (Stream<Triple> triples = graph.stream()) {
        triples.forEachOrdered(triple -> statements.add(values.createStatement(toResource(triple.getSubject()),
            RDF4JConverters.toRDF4JIRI(triple.getPredicate()), toValue(triple.getObject()))));
      }
      return statements;
    }

    private Resource toResource(final BlankNodeOrIRI term) {
      return term instanceof BlankNode blankNode ? toLabelled(blankNode) : RDF4JConverters.toRDF4JResource(term);
    }

    private Value toValue(final RDFTerm term) {
      if (term instanceof BlankNode blankNode) {
        return toLabelled(blankNode);
      }
      final Value value = RDF4JConverters.toRDF4JValue(term);
      // RDF4J refuses an unpaired surrogate in an IRI, but not in a literal, where the UTF-8
      // encoder would replace it with '?'
      if (value.isLiteral() && holdsUnpairedSurrogate(value.stringValue())) {
        throw new IllegalArgumentException("literal holds an unpaired surrogate: " + value);
      }
      return value;
    }

    private Resource toLabelled(final BlankNode blankNode) {
      final String reference = Objects.requireNonNull(blankNode.uniqueReference(),
          "blank node identifier must not be null");
      return blankNodes.computeIfAbsent(reference, key -> values.createBNode("b" + blankNodes.size()));
    }

    private static boolean holdsUnpairedSurrogate(final String text) {
      // codePoints() combines each surrogate pair, so a surrogate left over is unpaired
      return text.codePoints().anyMatch(c -> c >= Character.MIN_SURROGATE && c <= Character.MAX_SURROGATE);
    }
  }

  /**
   * RDF4J's Turtle writer, declaring exactly the prefixes it is given. The usual way in,
   * {@code handleNamespace}, renames a prefix {@code TurtleUtil.isPN_PREFIX} wrongly refuses, such
   * as {@code a.b}, so the checked prefixes go straight into the table {@code startRDF} declares.
   */
  private static final class PrefixedTurtleWriter extends TurtleWriter {

    PrefixedTurtleWriter(final OutputStream out, final Map<String, String> prefixesByNamespace) {
      super(out);
      namespaceTable.putAll(prefixesByNamespace);
      // on by default, it rewrites numbers and booleans to their canonical form ("042" to 42)
      set(TurtleWriterSettings.ABBREVIATE_NUMBERS, false);
      // off by default, but a system property can switch it on, and it buffers and nests recursively
      set(BasicWriterSettings.INLINE_BLANK_NODES, false);
    }
  }
}
