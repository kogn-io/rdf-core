// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.rdf4j.dataset;

import java.io.OutputStream;
import java.util.Objects;

import org.eclipse.rdf4j.model.Resource;
import org.eclipse.rdf4j.repository.Repository;
import org.eclipse.rdf4j.repository.RepositoryConnection;
import org.eclipse.rdf4j.rio.RDFFormat;
import org.eclipse.rdf4j.rio.RDFWriter;
import org.eclipse.rdf4j.rio.Rio;
import org.eclipse.rdf4j.rio.turtle.TurtleWriterSettings;

import io.kogn.rdf.dataset.DatasetExport;
import io.kogn.rdf.dataset.RdfExportException;
import io.kogn.rdf.dataset.RdfFormat;
import io.kogn.rdf.rdf4j.internal.RDF4JConverters;
import io.kogn.rdf.terms.IRI;

/**
 * RDF4J-based implementation of {@link DatasetExport}.
 *
 * <p>Each operation opens a dedicated {@link RepositoryConnection} from the underlying
 * {@link Repository} and closes it immediately after, following the same pattern as
 * {@link GraphStoreRdf4j} and {@link SparqlQueryRdf4j}.</p>
 *
 * <p><strong>Streamed, not materialised.</strong> The export runs through
 * {@link RepositoryConnection#export(org.eclipse.rdf4j.rio.RDFHandler, Resource...)} into a
 * {@link Rio}-created writer that writes straight to the caller's stream, so a statement is
 * serialized as it is read. No intermediate {@code Model} is built and no SPARQL is
 * evaluated — a dump therefore costs the store's own iteration, not a second copy of the
 * dataset on the heap, which is what makes exporting a dataset larger than memory possible
 * at all.</p>
 *
 * <p><strong>Asserted statements only.</strong> RDF4J's {@code export} reads with
 * {@code includeInferred=false}, so an export shows what was written, not what a
 * reasoning-capable {@link org.eclipse.rdf4j.sail.Sail Sail} would additionally derive. This
 * matches {@link GraphStoreRdf4j#snapshot(IRI)} and diverges from the counts
 * {@code GraphStoreRdf4j} reports, which do fold inferred statements in; the
 * {@code MemoryStore}/{@code NativeStore} configurations this library ships never infer, so
 * the two views coincide today.</p>
 *
 * <p><strong>Literals are written in full.</strong> RDF4J's Turtle and TriG writers abbreviate
 * numbers and booleans by default and normalize them on the way ({@code "042"^^xsd:integer} becomes
 * {@code 42}). That is switched off here, so such a literal is written quoted and with its
 * datatype.</p>
 *
 * <p><strong>Terms RDF4J rejects on write.</strong> A SPARQL update can store them all the same, and
 * the export does not fail on one. RDF4J's writers replace a character of an IRI that the
 * syntax forbids by {@code %} and its hexadecimal code ({@code http://e/a b} becomes
 * {@code http://e/a%20b}, another IRI) and write an
 * invalid language tag as it is, which leaves a document no parser has to accept.</p>
 *
 * <p><strong>Namespaces travel along.</strong> {@code export} hands the writer every
 * namespace declaration the repository knows, so a Turtle or TriG dump carries {@code @prefix}
 * lines for them — including when the export itself contains no statement at all. "An empty
 * document" in the port's contract therefore means a document with no statements, not an
 * empty byte array.</p>
 *
 * <p><strong>Non-transactional.</strong> No transaction is opened: the export is a single
 * statement iteration over one connection, at whatever isolation the store applies to an
 * implicit read ({@code SNAPSHOT_READ} for the {@code MemoryStore}/{@code NativeStore}
 * configurations this library ships). Callers needing a dump that is atomic with other work
 * take a snapshot inside a transaction via {@link io.kogn.rdf.dataset.DatasetTx#snapshot(IRI)}
 * and serialize that; see ADR-0013 for why export is not part of {@code DatasetTx}.</p>
 */
public class DatasetExportRdf4j implements DatasetExport {

  private final Repository repository;

  /**
   * Creates an export port backed by the given RDF4J repository.
   *
   * @param repository the repository to open connections against; must be
   *     initialized — an operation on a repository that is not (shut down, or never initialized)
   *     fails, it does not initialize the repository again
   * @throws NullPointerException if {@code repository} is {@code null}
   */
  public DatasetExportRdf4j(final Repository repository) {
    this.repository = Objects.requireNonNull(repository, "repository must not be null");
  }

  @Override
  public void export(final OutputStream out, final RdfFormat format) {
    requireArguments(out, format);
    format.requireQuadCapable();
    writeTo(out, format);
  }

  @Override
  public void export(final OutputStream out, final RdfFormat format, final IRI namedGraph) {
    requireArguments(out, format);
    writeTo(out, format, RDF4JConverters.toRDF4JIRI(namedGraph));
  }

  private static void requireArguments(final OutputStream out, final RdfFormat format) {
    Objects.requireNonNull(out, "out must not be null");
    Objects.requireNonNull(format, "format must not be null");
  }

  /**
   * Streams the requested contexts into a writer for {@code format}.
   *
   * @param out the caller's stream; written to and flushed by the writer's {@code endRDF},
   *     never closed here — closing it would take that decision away from its owner
   * @param format the neutral format to serialize in
   * @param contexts the named graphs to export; empty means the entire repository, following
   *     RDF4J's own vararg-context convention
   * @throws RdfExportException if the writer cannot write to {@code out}, or the connection fails
   *     while reading the statements to export
   * @throws io.kogn.rdf.dataset.DatasetStorageException if the connection cannot be opened, or
   *     closed after a complete export (see {@link Connections})
   */
  private void writeTo(final OutputStream out, final RdfFormat format, final Resource... contexts) {
    Connections.using(repository, conn -> {
      try {
        final RDFWriter writer = Rio.createWriter(toRDF4JFormat(format), out);
        // on by default, it rewrites numbers and booleans to their canonical form ("042" to 42);
        // the TriG writer extends the Turtle writer, the other two do not know the setting
        writer.getWriterConfig().set(TurtleWriterSettings.ABBREVIATE_NUMBERS, false);
        conn.export(writer, contexts);
        return null;
      } catch (final RuntimeException e) {
        // RDFHandlerException is where Rio wraps the sink's IOException; RepositoryException can
        // surface if the connection itself fails while reading; UnsupportedRDFormatException
        // reaches here directly (it extends RuntimeException, not RDF4JException) when a consumer
        // excludes a Rio writer factory. Caught broadly on purpose: NullPointerException and
        // IllegalArgumentException from argument validation are thrown before this block runs,
        // so a blanket catch here cannot mask them — it only closes the door on RDF4J types, known
        // or not yet encountered, that would otherwise leak through a port whose contract is to
        // keep the backend out of the consumer. Kept as cause so the caller can see what happened.
        throw new RdfExportException("failed to export the dataset as " + format, e);
      }
    });
  }

  /**
   * Maps the port's format to RDF4J's. Exhaustive over {@link RdfFormat} on purpose: adding a
   * constant there must fail this switch to compile rather than fall through to a default.
   *
   * @param format the neutral format
   * @return the equivalent RDF4J format
   */
  private static RDFFormat toRDF4JFormat(final RdfFormat format) {
    return switch (format) {
    case TURTLE -> RDFFormat.TURTLE;
    case NTRIPLES -> RDFFormat.NTRIPLES;
    case TRIG -> RDFFormat.TRIG;
    case NQUADS -> RDFFormat.NQUADS;
    };
  }
}
