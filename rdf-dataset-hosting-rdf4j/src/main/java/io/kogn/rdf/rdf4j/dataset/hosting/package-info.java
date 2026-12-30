/**
 * RDF4J-backed implementation of the {@code rdf-dataset-hosting} port.
 *
 * <p>{@link io.kogn.rdf.rdf4j.dataset.hosting.DatasetLifecycleRdf4j} implements
 * {@link io.kogn.rdf.dataset.hosting.DatasetLifecycle}: it builds and owns the backing
 * RDF4J {@code Repository} for each dataset (a {@code MemoryStore} for {@code IN_MEMORY},
 * a {@code NativeStore} for {@code PERSISTENT}), enforces lease-based in-flight protection,
 * and hands out leased {@link io.kogn.rdf.dataset.hosting.DatasetHandle}s that never expose an
 * RDF4J type.</p>
 *
 * <p>The content ports behind each handle are the store-agnostic wrappers from
 * {@code rdf-dataset-rdf4j} ({@code GraphStoreRdf4j}, {@code SparqlQueryRdf4j},
 * {@code SparqlUpdateRdf4j}, {@code DatasetExportRdf4j}, {@code DatasetTransactorRdf4j}),
 * composed over the {@code Repository} this module constructs. Hosting is thus the only
 * part of the RDF4J backend that assembles a concrete store; the content adapters merely
 * wrap a caller-supplied one (see ADR-0009).</p>
 *
 * <h2>Hosted datasets stay within RDF 1.1</h2>
 *
 * <p>A store built here refuses to take in an RDF 1.2 triple term or directional language string,
 * which the data model cannot represent (see {@link io.kogn.rdf.terms}). An update that would store
 * one fails with a {@link io.kogn.rdf.dataset.SparqlEvaluationException}: an insert, a {@code LOAD}
 * of a document that holds one, an {@code ADD}, {@code COPY} or {@code MOVE} of a graph that does.
 * {@code SILENT} does not hide the failure. Outside a transaction such an update changes nothing;
 * inside {@link io.kogn.rdf.dataset.DatasetTransactor#inTransaction} the exception rolls the unit
 * of work back, and a caller that catches it there and lets the transaction commit keeps what the
 * update wrote before the refusal, as with any other failed update.</p>
 *
 * <p>A literal whose language tag ends in {@code --ltr} or {@code --rtl}, as
 * {@code STRLANG("x", "en--ltr")} creates one, is refused as a directional language string, because
 * a {@code NativeStore} reads it back as one. The endings count in lower case only, as in
 * RDF4J.</p>
 *
 * <p>Only adding is refused. A persistent dataset that already holds such content opens; the
 * content can be exported and removed ({@code DELETE}, {@code CLEAR},
 * {@link io.kogn.rdf.dataset.GraphStore#clear}), while reading it into the data model fails with an
 * {@link IllegalStateException}. For a language tag as above, {@link io.kogn.rdf.dataset.SparqlUpdate}
 * names the limits of removing and reading it. A {@code Repository} the caller builds and hands to the wrappers of
 * {@code rdf-dataset-rdf4j} is not checked.</p>
 *
 * <p>A term that is RDF 1.1 but that {@link io.kogn.rdf.dataset.GraphStore#add} rejects, such as an
 * ill-typed literal, is not refused in an update; see {@link io.kogn.rdf.dataset.SparqlUpdate} for
 * reading it back.</p>
 */
package io.kogn.rdf.rdf4j.dataset.hosting;
