# kognio-rdf

[![License: Apache 2.0](https://img.shields.io/badge/License-Apache_2.0-blue.svg)](LICENSE)
[![Build](https://github.com/kogn-io/kognio-rdf/actions/workflows/snapshot.yml/badge.svg)](https://github.com/kogn-io/kognio-rdf/actions/workflows/snapshot.yml)

Technology-agnostic RDF data model, dataset ports and RDF4J backend.
Provides a clean, framework-free abstraction layer over RDF term types and
named-graph dataset operations, with an RDF4J implementation that can be swapped
for any other backend.

Licensed under the [Apache License 2.0](https://www.apache.org/licenses/LICENSE-2.0).

## Modules

| Directory | Maven artifact | Role |
|---|---|---|
| `rdf-terms` | `io.kogn.rdf:rdf-terms` | RDF data model — technology-agnostic term interfaces, graph types and vocabulary constants. Zero external dependencies. |
| `rdf-dataset` | `io.kogn.rdf:rdf-dataset` | Low-level dataset content ports: `GraphStore`, `SparqlQuery` (read), `SparqlUpdate` (write), `DatasetExport` (serialize the dataset or one named graph to a stream, in an `RdfFormat`), `GraphImport` (parse a Turtle document from a stream into a `Graph`, against a base IRI or, for a document of absolute IRIs, without one), `PrefixedGraphImport` (the same, together with the prefixes the document declares), `GraphExport` (write an in-memory graph as a document to a stream, in a format chosen by media type), `DatasetTransactor`, `DatasetTx`. Nothing here presumes the library hosts the store. |
| `rdf-dataset-rdf4j` | `io.kogn.rdf:rdf-dataset-rdf4j` | RDF4J backend implementing the dataset content ports — store-agnostic wrappers over a caller-supplied `Repository`; the Turtle import `GraphImportRdf4j` (with or without the document's prefixes) and the graph export `GraphExportRdf4j` (Turtle, N-Triples) need none. |
| `rdf-dataset-hosting` | `io.kogn.rdf:rdf-dataset-hosting` | Multi-tenant dataset hosting port: `DatasetLifecycle` (open-or-create/shut down/delete/list/shut down all by opaque `DatasetId`, lease-protected; `acquire` returns a leased `DatasetHandle` — an access handle, not an RDF dataset, and reports a store another owner holds locked as `DatasetStoreLockedException`), with `DatasetStoreConfig`; `DatasetMaintenance` (find and clear the deletion leftover of a failed delete or an interrupted creation) beside it. Depends on `rdf-dataset` for the content ports the handle exposes. |
| `rdf-dataset-hosting-rdf4j` | `io.kogn.rdf:rdf-dataset-hosting-rdf4j` | RDF4J backend for the hosting port: builds and owns `MemoryStore`/`NativeStore` repositories and composes the `rdf-dataset-rdf4j` wrappers behind leased handles. |
| `rdf-shacl` | `io.kogn.rdf:rdf-shacl` | Standalone SHACL validation port: `ShaclValidation.validate(data, shapes, options)` over `ReadableGraph`, returning a neutral `ShaclReport`/`ShaclResult`/`ShaclMessage`/`Severity`. Every `sh:message` survives with its language tag — the port selects no language, so a multilingual shape reaches the caller intact. Depends only on `rdf-terms` — no rdf4j. |
| `rdf-shacl-rdf4j` | `io.kogn.rdf:rdf-shacl-rdf4j` | RDF4J backend for the SHACL port (wraps `ShaclValidator`). Store-independent — no dependency on the dataset modules. A shapes graph is evaluated in full or rejected with `ShaclValidationException`: RDF4J would silently skip repetition paths (`sh:zeroOrMorePath`, `sh:oneOrMorePath`, `sh:zeroOrOnePath`), `sh:xone`, sibling shapes under `sh:qualifiedValueShapesDisjoint true`, SHACL-SPARQL constraint components (`sh:validator`, `sh:nodeValidator`, `sh:propertyValidator`), `sh:entailment`, targets other than `sh:SPARQLTarget`, any `sh:` predicate it does not know (`sh:js`, `sh:expression`, ...), DASH constraints, its own `rdf4j-ext:` vocabulary, and queries that do not parse, call an unknown function or read `$shapesGraph`. One known defect of RDF4J remains: where two focus nodes share a value node, or two value nodes of one target node share a node in turn, a report on nested property shapes can conform although the data does not, lack a result, or hold a false violation (inside `sh:not`). Non-validating terms and unused declarations are accepted; `owl:imports` is not followed. `sh:sparql` constraints are evaluated, but validation opens no network connection: a query that holds a `SERVICE` call with a non-empty body, `SILENT` or not, fails with `ShaclValidationException`. So do shapes too long or nested too deep for the stack of the calling thread — see the class Javadoc of `ShaclValidationRdf4j`. |
| `rdf-cid` | `io.kogn.rdf:rdf-cid` | Content-addressed IRI generation: `ContentAddressedIRIGenerator.generateIRI(base, graph)` derives a deterministic RFC 6920 name `ni:///sha3-256;<digest>` from the triples describing the resource `base`, so identical content yields the same identifier regardless of blank node labels or triple order. The procedure is ni-rdf/1 (`procedureTag()` returns that tag, so a caller can record which procedure derived a name), specified byte for byte in [`docs/spec/ni-rdf/v1.md`](docs/spec/ni-rdf/v1.md) with test vectors, so other implementations can derive the same name. Every term goes into the digest in full — a literal with its datatype and language tag, an IRI with its IRI string — except the graph's own base IRI (and its fragments), which goes in as a placeholder so a resource can carry its own identifier. The caller names that base; a graph with a subject that is neither the base nor a fragment of it, or with triples none of them reaches, is rejected rather than silently reduced, and so is a graph whose canonicalization would cost more than the specification's limit. The sole implementation ships with the port (RDFC-1.0 canonicalization, SHA3-256 hash). Depends on `rdf-terms` alone among our modules — no rdf4j — and is the only backend-free module here with a third-party dependency: `com.apicatalog:titanium-rdfc`; the RDF4J adapter modules pull considerably more. `BaseRebaser.rebase(graph, from, to)` renames the base IRI and its `#fragment` IRIs on terms, in every position including the datatype of a literal without a language tag (spec §6), so a resource can be renamed to its own identifier and still verify. |
| `rdf-versioning` | `io.kogn.rdf:rdf-versioning` | Versioning of RDF resources over the caller's `DatasetTx`, on any backend (ADR-0021–0024, ADR-0027, ADR-0032): a mutable draft per proxy IRI, immutable versions named by their CID, and a history of publishes and deletions, kept in fixed named graphs of the library beside the caller's content graph. Port `ResourceVersioning` with its sole implementation `ResourceVersioningNamedGraphs`: `readDraft`/`replaceDraft` read and write a proxy IRI's draft slice (`DraftSlice`) under an optimistic `RevisionToken` (`RevisionConflictException`, `AmbiguousBlankNodeException`); `publish` turns drafts into versions, atomically over several proxy IRIs (`EntryDetails`, `PublishResult`); `readPublished`, `readVersionByCID` and `readVersion` (by sequence number), `history` (`HistoryEntry`, `EntryKind` `PUBLISH`/`TOMBSTONE`) and `publishState` (`PublishState`: never published, published unchanged, published with unpublished changes, deleted) read back; `delete` removes the draft and the published slice and records a tombstone (`EntryDetails`, `DeleteResult`, `versioning:Tombstone`) while history and versions stay. The caller names only its content graph, bound on first use (`ContentGraphMismatchException` on a different one). A second port, `VersioningMaintenance` (implementation `VersioningMaintenanceNamedGraphs`), moves the content graph to another IRI: `moveContentGraph` (ADR-0032). The graph IRIs (`VersioningGraphs`) and the module's own vocabulary (`VocabVersioning`) live only here, never in `rdf-terms`. Depends on `rdf-dataset` and `rdf-cid` only — no rdf4j, no hosting layer. |

These modules were extracted from a larger RDF stack; the `io.kogn.*` group id
reflects that origin. The library itself is deliberately framework- and
application-agnostic, with no ties to any specific product.

## Data model: RDF 1.1

The data model is [RDF 1.1](https://www.w3.org/TR/rdf11-concepts/). The RDF 1.2
extensions have no representation in `rdf-terms`:

- triple terms `<<( s p o )>>`, including the ones the reification syntax
  `<< s p o >>` produces;
- directional language strings (`"…"@en--ltr`, `rdf:dirLangString`).

A dataset hosted by `rdf-dataset-hosting-rdf4j` takes no such content in: a SPARQL
update that would store some fails with a `SparqlEvaluationException`, whether the
content comes from the update itself, a `LOAD`ed document or another graph, and
`SILENT` does not hide it. The same goes for a literal whose language tag ends in
`--ltr` or `--rtl`, as `STRLANG("x", "en--ltr")` creates one: RDF4J's persistent
store would read it back as a directional language string. `SparqlUpdate` documents
what such a literal does in a store that holds one. In `INSERT DATA` or a
`LOAD`ed document, a literal that names `rdf:dirLangString` but has no language tag
is not refused: RDF4J's parser turns it into an `xsd:string` literal before it
reaches the store. A `Repository` you bring yourself, wrapped by
`rdf-dataset-rdf4j`, is not checked: there a SPARQL update stores such content,
and keeping it out is the caller's responsibility. The `rdf-terms`
factories reject `rdf:dirLangString` as a plain datatype, and the RDF4J modules
reject a foreign `Literal` that carries it, wherever one is handed in. The read paths that
convert into the data model — `GraphStore#snapshot`, `SparqlQuery#select` and
`#construct`, the same operations on `DatasetTx`, and `DatasetTx#match` — reject
either extension with an `IllegalStateException`; `GraphImport` rejects a
document holding one with its `RDFImportException` — as it rejects
an ill-typed literal such as `"abc"^^xsd:integer`, by the same rule
`GraphStore#add` applies, so an imported graph can always be stored. A store that already
holds such content keeps working, hosted or not: an update can remove it (`DELETE DATA`,
`DELETE WHERE`), and `DatasetExport` writes the store's content as it is, in RDF 1.2
syntax if the store holds such a term.

A SPARQL update also stores terms that are within the data model but that
`GraphStore#add` rejects on the RDF4J backend, hosted or not: an ill-typed literal, an
invalid language tag (other than one ending in `--ltr` or `--rtl`, see above), an
IRI with a space. Reading one back into a graph —
`snapshot`, `match`, `construct` — fails with an `IllegalStateException` that names the
term; `select` returns it, so a query can find it and an update remove it.

## Consuming snapshots

Releases (`vX.Y.Z`) are published to Maven Central and need no extra
configuration. Development snapshots (`*-SNAPSHOT`) are **not** in Central — they
go to the Central Portal snapshot repository, which consumers must declare
explicitly:

```xml
<repositories>
  <repository>
    <id>central-portal-snapshots</id>
    <name>Central Portal Snapshots</name>
    <url>https://central.sonatype.com/repository/maven-snapshots/</url>
    <releases>
      <enabled>false</enabled>
    </releases>
    <snapshots>
      <enabled>true</enabled>
    </snapshots>
  </repository>
</repositories>
```

The snapshot repository is publicly readable — no credentials are required to
consume it. (Alternatively, declare the same repository in your `settings.xml`
if several projects share these snapshots.)

## Build

Requires JDK 25; Maven itself comes from the pinned `./mvnw` wrapper.

```bash
./mvnw verify
```
