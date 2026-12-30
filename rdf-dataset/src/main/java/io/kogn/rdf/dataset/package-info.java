/**
 * Named-graph-addressed dataset ports for RDF store access.
 *
 * <p>This package sits above the pure data-model layer ({@code rdf-terms}) and defines
 * technology-neutral port interfaces that cover the basic operations a dataset consumer
 * needs:</p>
 *
 * <ul>
 *   <li>{@link io.kogn.rdf.dataset.GraphStore} — named-graph-addressed add/remove/clear/snapshot</li>
 *   <li>{@link io.kogn.rdf.dataset.SparqlQuery} — SPARQL SELECT, CONSTRUCT and ASK (read)</li>
 *   <li>{@link io.kogn.rdf.dataset.SparqlUpdate} — SPARQL UPDATE (write)</li>
 *   <li>{@link io.kogn.rdf.dataset.DatasetExport} — serialization of the whole dataset or one
 *       named graph to a byte stream, in one of the {@link io.kogn.rdf.dataset.RdfFormat}
 *       formats (read; not part of the transactional unit of work, see ADR-0013)</li>
 *   <li>{@link io.kogn.rdf.dataset.GraphImport} — parsing of a Turtle document from a byte
 *       stream into a new {@link io.kogn.rdf.terms.Graph}; touches no store</li>
 *   <li>{@link io.kogn.rdf.dataset.PrefixedGraphImport} — the same, together with the prefixes the
 *       document declares, as a {@link io.kogn.rdf.dataset.PrefixedGraph}</li>
 *   <li>{@link io.kogn.rdf.dataset.GraphExport} — writing of an in-memory
 *       {@link io.kogn.rdf.terms.ReadableGraph} as a document to a byte stream, in a format
 *       chosen by media type; touches no store</li>
 *   <li>{@link io.kogn.rdf.dataset.DatasetTransactor} — atomic unit-of-work boundary</li>
 *   <li>{@link io.kogn.rdf.dataset.DatasetTx} — composes {@code GraphStore}, {@code SparqlQuery} and
 *       {@code SparqlUpdate} into one
 *       atomic unit-of-work, plus the transaction-only pattern reads {@code contains} (the
 *       guard read) and {@code match} (the matching triples, observing only the pattern)</li>
 * </ul>
 *
 * <p>Multi-tenant <em>hosting</em> of a pool of stores — open-or-create/shut down/delete/list by
 * an opaque id, with lease-based in-flight protection — is deliberately <strong>not</strong>
 * here: it is a concern of whichever process owns the stores, not an RDF concept, and lives in
 * the separate {@code rdf-dataset-hosting} module ({@code DatasetLifecycle},
 * {@code DatasetHandle}, {@code DatasetId}, {@code DatasetStoreConfig}); see ADR-0009.</p>
 *
 * <h2>Data model: named graphs only — not an RDF 1.1 Dataset</h2>
 *
 * <p>A "dataset" here is a store of <em>named graphs</em>, nothing more. It is deliberately
 * <strong>not</strong> an
 * <a href="https://www.w3.org/TR/rdf11-concepts/#section-dataset">RDF 1.1 dataset</a>:</p>
 *
 * <ul>
 *   <li><strong>No default graph.</strong> The unnamed default graph of the RDF 1.1 model is
 *       not represented. It is intentionally left out (YAGNI) until a consumer needs it.</li>
 *   <li><strong>Graph names are IRIs only.</strong> A named graph is always addressed by an
 *       {@link io.kogn.rdf.terms.IRI}; blank-node graph names are not modelled.</li>
 *   <li><strong>Context-less reads are a union over all named graphs.</strong> A SPARQL read
 *       with no {@code GRAPH} clause (or {@code FROM}/{@code FROM NAMED}) ranges over the
 *       union of all named graphs, <em>not</em> over a default graph. There is no default
 *       graph to fall back to.</li>
 * </ul>
 *
 * <p>All interfaces are purely Java-based; no framework or library annotations are required
 * to implement them. Implementations live in adapter modules (e.g. {@code rdf-dataset-rdf4j}).</p>
 */
package io.kogn.rdf.dataset;
