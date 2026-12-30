# Architecture

A lean, outward-facing overview of how kognio-rdf is put together. For the
reasoning behind individual decisions see the [Architecture Decision
Records](docs/adr/).

## What it is

kognio-rdf is a backend-agnostic RDF layer built on a pure data model, with three
independent port families above it — dataset access, SHACL validation and
content-addressed identifiers. The first two each have an RDF4J backend
implementing them; the third needs none. Nothing above the RDF4J modules is tied
to a particular store: the ports are the contract, RDF4J is one adapter behind
them.

## Building blocks

```
rdf-terms  ◄──────  rdf-dataset  ◄──────────  rdf-dataset-rdf4j
data model          content ports             content adapter
(no dependencies)   (contracts)               (wraps a Repository)
    ▲                    ▲                          ▲
    │                    │                          │
    │            rdf-dataset-hosting  ◄──  rdf-dataset-hosting-rdf4j
    │            hosting port               hosting adapter
    │            (registry, leases)         (builds the store,
    │                                        composes the wrappers)
    │
    ├──────────  rdf-shacl    ◄──────  rdf-shacl-rdf4j
    │            validation port       RDF4J adapter
    │            (no rdf4j)           (wraps ShaclValidator)
    │
    └──────────  rdf-cid  ◄─────────────  rdf-versioning
                 content-addressing port   versioning port
                 + its implementation      + its implementation
                 (no rdf4j, no adapter)    (also on rdf-dataset;
                                            no rdf4j, no hosting)
```

Dependencies point left only: `rdf-dataset` depends on `rdf-terms`;
`rdf-dataset-rdf4j` depends on both. Nothing depends on the content adapter —
callers program against the ports.

Hosting is a third, optional arm above the content ports. `rdf-dataset-hosting`
depends on `rdf-dataset` (for the five content-port types a handle exposes) and
`rdf-terms`; its RDF4J adapter `rdf-dataset-hosting-rdf4j` depends on
`rdf-dataset-hosting` **and** on `rdf-dataset-rdf4j` — it builds the backing
store and composes the content-adapter wrappers behind a leased handle. A
consumer that wires an adapter for a store this library does not host stays on
`rdf-dataset` alone and never sees the hosting vocabulary (ADR-0009).

The port families are siblings, not layers: `rdf-shacl` and `rdf-cid` each
depend on `rdf-terms` alone and know nothing about datasets, so validation and
content addressing are usable without a store and a store is usable without
either. Validation is not wired into the dataset write path: a caller validates
before it writes, inside its own transaction. ADR-0007 explains why validation
stands alone. `rdf-cid` differs from the other two
families in one respect: it has no adapter, because its algorithm is arithmetic
over the data model rather than a call into a store (ADR-0014).

`rdf-versioning` is the one module that combines two families: it depends on
`rdf-dataset` and `rdf-cid` and nothing else of ours, runs inside the caller's
`DatasetTx` on any backend, and knows nothing about hosting (ADR-0021). Like
`rdf-cid` it carries its own implementation, as plain logic over those ports.

| Module | Artifact | Role |
|---|---|---|
| `rdf-terms` | `io.kogn.rdf:rdf-terms` | The RDF data model: term interfaces (`IRI`, `BlankNode`, `Literal`, `RDFTerm`), the graph family (`Triple`, `ReadableGraph`, `Graph`, `RDFList`), the `RDF` factory and standard-vocabulary constants. Deliberately dependency-free. |
| `rdf-dataset` | `io.kogn.rdf:rdf-dataset` | Technology-neutral dataset content ports: `GraphStore`, `SparqlQuery`, `SparqlUpdate`, `DatasetExport` (with `RdfFormat`), `GraphImport`, `PrefixedGraphImport`, `GraphExport`, `DatasetTransactor`/`DatasetTx` (and `BindingSet`). Interfaces only — no backend, and no presumption that the library hosts the store. |
| `rdf-dataset-rdf4j` | `io.kogn.rdf:rdf-dataset-rdf4j` | RDF4J implementation of the content ports — store-agnostic wrappers over a caller-supplied `Repository` (the Turtle import and the graph export need none). No RDF4J type appears in a public signature, except the caller-supplied `Repository` the dataset wrappers take by design and the `internal` package ([ADR-0026](docs/adr/0026-rdf4j-adapter-public-surface.md)). |
| `rdf-dataset-hosting` | `io.kogn.rdf:rdf-dataset-hosting` | Multi-tenant dataset hosting port: `DatasetLifecycle` with `DatasetHandle`, `DatasetId`, `DatasetStoreConfig` and `DatasetStoreLockedException` (a dataset whose store another owner holds locked); `DatasetMaintenance` for the deletion leftover of a failed delete or an interrupted creation. Depends on `rdf-dataset` for the content-port types a handle exposes. Interfaces only — no backend. |
| `rdf-dataset-hosting-rdf4j` | `io.kogn.rdf:rdf-dataset-hosting-rdf4j` | RDF4J implementation of the hosting port. Builds and owns `MemoryStore`/`NativeStore` repositories and composes the `rdf-dataset-rdf4j` wrappers behind leased handles. |
| `rdf-shacl` | `io.kogn.rdf:rdf-shacl` | Technology-neutral SHACL validation port: `ShaclValidation.validate(data, shapes, options)` over `ReadableGraph`, returning `ShaclReport`/`ShaclResult`/`ShaclMessage`/`Severity` plus `ValidationOptions`. Interfaces and value objects only — no backend, and no dependency on the dataset ports. |
| `rdf-shacl-rdf4j` | `io.kogn.rdf:rdf-shacl-rdf4j` | RDF4J implementation of the SHACL port, wrapping `ShaclValidator`. Store-independent: it does not depend on `rdf-dataset` or its adapter. |
| `rdf-cid` | `io.kogn.rdf:rdf-cid` | Content-addressed IRI generation port: `ContentAddressedIRIGenerator.generateIRI(base, graph)` over `ReadableGraph`, returning a deterministic RFC 6920 name `ni:///sha3-256;<digest>` (procedure ni-rdf/1, whose tag `procedureTag()` returns as a value) derived from the triples describing the resource `base` — every term in full, datatype and language tag included, except the graph's own base IRI, which goes in as a placeholder so a resource can carry its own identifier — for a graph whose IRI subjects are that base or its fragments. Unlike the other port families it carries its own implementation, `ContentAddressedIRIGeneratorSexpr` — there is no backend to swap. `BaseRebaser` renames the base and its fragments (spec §6). No dependency on the dataset ports. |
| `rdf-versioning` | `io.kogn.rdf:rdf-versioning` | Versioning of RDF resources over the caller's `DatasetTx` (ADR-0021–0024, ADR-0027, ADR-0032): a mutable draft per proxy IRI, immutable versions named by their CID, and a history of publishes and deletions, kept in fixed named graphs of the library beside the caller's content graph. Port `ResourceVersioning` with its sole implementation `ResourceVersioningNamedGraphs`: `readDraft`/`replaceDraft` read and write a proxy IRI's draft slice (`DraftSlice`) under an optimistic `RevisionToken` (`RevisionConflictException`, `AmbiguousBlankNodeException`); `publish` turns drafts into versions, atomically over several proxy IRIs (`EntryDetails`, `PublishResult`); `readPublished`, `readVersionByCID` and `readVersion` (by sequence number), `history` (`HistoryEntry`, `EntryKind` `PUBLISH`/`TOMBSTONE`) and `publishState` (`PublishState`: never published, published unchanged, published with unpublished changes, deleted) read back; `delete` removes the draft and the published slice and records a tombstone (`EntryDetails`, `DeleteResult`, `versioning:Tombstone`) while history and versions stay. The caller names only its content graph, bound on first use (`ContentGraphMismatchException` on a different one). A second port, `VersioningMaintenance` (implementation `VersioningMaintenanceNamedGraphs`), moves the content graph to another IRI: `moveContentGraph` (ADR-0032). The graph IRIs (`VersioningGraphs`) and the module's own vocabulary (`VocabVersioning`) live only here, never in `rdf-terms`. Depends on `rdf-dataset` and `rdf-cid` only — no backend, no hosting. |

(Directory name = artifact id; the Java packages are `io.kogn.rdf.*`.)

**Null arguments.** The ports, their implementations and the value objects of
`rdf-dataset`, `rdf-dataset-hosting`, `rdf-shacl`, `rdf-cid` and
`rdf-versioning` (with their RDF4J modules) report `null` for a required
argument the same way
([ADR-0029](docs/adr/0029-null-arguments-raise-nullpointerexception.md)): as a
`NullPointerException` (`Objects.requireNonNull`, Effective Java item 49),
raised before the backend is touched and outside every translation region, so a
`null` never surfaces as a port exception such as `SparqlEvaluationException`,
`DatasetStorageException` or `RdfExportException`. A value that is not `null`
but invalid — empty, blank, of the wrong form — is an `IllegalArgumentException`
or the exception the port documents for it. Where `null` is a legal value the
signature says so (a wildcard of `DatasetTx#match`, the untagged language of a
`ShaclMessage`, the empty list of `RDF#createRDFList`). A `null` *inside* the
graph handed to `rdf-cid` is not an argument but a broken term, and is reported
with the spec's failure code `[UNSUPPORTED_TERM]`. The `rdf-terms` data model
is not covered method by method: the `RDF` factory documents and throws
`NullPointerException`, the term and graph interfaces (`Graph`, `Literal`, …)
state no rule for `null` per method, and what an implementation of them does
with one is not part of this convention.

## The data model (`rdf-terms`)

A pure-Java representation of the RDF abstract syntax, modelled after the
[Apache Commons RDF](https://commons.apache.org/proper/commons-rdf/) API but
without depending on it or any framework. Terms are value types
(`record`-based); the `RDF` interface is the factory entry point and extends the
minimal `IRIFactory` so callers that only mint IRIs need nothing more
([ADR-0001](docs/adr/0001-irifactory-minimal-interface.md)). Keeping this module
free of dependencies is a deliberate design goal
([ADR-0002](docs/adr/0002-terms-dependency-free-data-model.md)).

The two `RDF` implementations, the dependency-free `SimpleRdf` and the RDF4J
backend, hold one term contract in two places. Creation rejects the arguments
the `@throws` of the `RDF` factory methods list (`null`, IRIs that are not
absolute, empty language tags and blank node labels, `rdf:langString` and
`rdf:dirLangString` as a plain datatype). `ntriplesString()` throws
`IllegalArgumentException` for a term it cannot write as N-Triples (an IRI with
a forbidden character, a malformed language tag or blank node label, an
unpaired UTF-16 surrogate), and otherwise emits the same RDF 1.1 N-Triples in
both, escaped, so a consumer that writes N-Triples from it gets valid output
whichever backend produced the term. Both factories take a term of another
implementation by value, under the same rules as their own `create*` methods, so
code that creates terms with one factory sees the same rejections with the other.
What is stricter on the RDF4J side is adding: `RDF4JGraph.add` and the stores
reject an IRI RDF4J cannot parse, an ill-typed literal, an invalid language tag
and an invalid blank node identifier, which `SimpleGraph` accepts. The `hashCode` formulas of the terms and of
`Triple` are part of their interfaces, so implementations mix in one hash-based
graph.

## The dataset ports (`rdf-dataset`)

Small, single-purpose ports that cover what a dataset consumer needs, split by
concern:

- **`GraphStore`** — named-graph-addressed `add`/`remove`/`clear`/`snapshot`/`count`.
- **`SparqlQuery`** — non-transactional `SELECT`/`CONSTRUCT`/`ASK`
  (`DESCRIBE` is not supported).
- **`SparqlUpdate`** — SPARQL 1.1 Update. Both SPARQL ports — and the same
  operations on `DatasetTx` — fail with neutral exceptions only:
  `MalformedSparqlException` for a string that does not parse,
  `SparqlEvaluationException` for a well-formed one the backend could not carry
  out (an unreachable `SERVICE` endpoint, a `LOAD` that cannot fetch its
  source), each with the backend's own signal kept as cause. A valid query of
  another form than the operation runs (an `ASK` handed to `select`) is a defect
  of the call and an `IllegalArgumentException`. The graph
  operations — `GraphStore`, hence `DatasetTx` too, plus `DatasetTx#contains`
  and `DatasetTx#match` and the commit in `DatasetTransactor#inTransaction` — have the same kind of
  neutral type, `DatasetStorageException`: an I/O failure, a store that is shut
  down or locked, a failed read, a failed commit that is not a lost race, with
  the backend's signal as cause. A store that cannot be opened for a call is this
  type on every port, the SPARQL ports and `DatasetExport` included, and so is a
  connection that cannot be closed after the operation succeeded: the message
  says that it did, and a write has been applied then. If the operation failed
  too, its own exception is the one thrown and the failed close is attached as
  suppressed. What stays outside that translation are
  defects of the call or of the stored content, which keep their own types and are not worth a retry: a
  term that cannot be converted, a `NullPointerException` for a `null` argument,
  an `IllegalArgumentException` for an empty or blank SPARQL string or a query of
  the wrong form, and the `IllegalStateException` for an RDF 1.2 triple term or directional language
  string in a stored graph that the data model cannot represent, or for a term an
  update stored although `GraphStore#add` rejects it, such as an ill-typed literal: `snapshot`,
  `match` and `construct` name it in the message, `select` returns it as it is. (An RDF 1.2 term in a
  document handed to `GraphImport` is different: the document is the input, not
  the store's state, and it fails like any other unreadable document, with
  `RDFImportException`.)
  Every operation of a `DatasetTx` kept
  past the end of its transaction, the SPARQL ones as well as the graph ones,
  fails with an `IllegalStateException`, deliberately neither of the two neutral
  types, so retry logic keyed to them does not retry a programming error.
- **Update scope.** An update without a `GRAPH` clause or `WITH` lands in the
  default graph, which none of the other ports can read back, so every update
  names its target graph. The delete side is wider than the insert side: a
  graph-less `DELETE DATA`, `DELETE WHERE` or `DELETE {…} WHERE {…}` template
  removes every matching triple from each named graph that holds it (and from
  the default graph). `GraphStore#count()` counts the default graph too, so it
  can exceed the sum of `count(graph)` over the named graphs.
- **`DatasetExport`** — serialization to a byte stream: the whole dataset (only
  in a quad-capable `RdfFormat` — TriG or N-Quads — since a triple-only format
  would flatten the named graphs and silently lose which statement came from
  where) or a single named graph (any format). Where
  `GraphStore#snapshot(IRI)` returns an in-memory graph, this produces a
  document. The stream stays the caller's: it is written to and
  flushed, never closed, and a failure to write, or to read the open store,
  surfaces as the neutral `RdfExportException`. Deliberately *not* part of `DatasetTx`
  ([ADR-0013](docs/adr/0013-standalone-dataset-export-port.md)): a dump streams
  at the pace of the caller's sink and would hold a transaction open for that
  span while observing the whole store, and a dump cannot act as the
  optimistic-concurrency guard that price buys. For a snapshot atomic with other
  work, take `DatasetTx#snapshot(IRI)` inside the transaction and serialize it
  afterwards with `GraphExport`.
- **`GraphImport`** — the reading direction for a single document: a Turtle
  document from a byte stream into a new, caller-owned `Graph`, resolving
  relative references against an absolute base IRI. A second form takes no base
  and assumes none: for a document of absolute IRIs, such as bundled shapes, a
  relative reference resolves only against the document's own absolute `@base`
  and is rejected otherwise, never turned into a relative or made-up IRI; every
  other rule below holds for both forms. It touches no store, so it
  is not part of `DatasetTx` or of a hosting handle; to store the result, hand it
  to `GraphStore#add`. The stream stays the caller's: read, never closed, and
  decoded as strict UTF-8. Blank nodes are scoped to one call, so two imports
  never share one. The import is as strict as the store: a literal is accepted
  exactly when `GraphStore#add` would accept it, by the same rule, so an
  ill-typed literal (`"abc"^^xsd:integer`) or one with an invalid language tag
  (`"x"@abcdefghi`) is rejected and an imported graph can always be stored; an
  accepted literal keeps its lexical form. Content the data model cannot hold is
  rejected, not altered to fit. Every failure of these kinds — a syntax error,
  bytes that are not UTF-8, an RDF 1.2 triple term or directional language
  string, an `rdf:langString` without a tag, an ill-typed literal or invalid
  language tag, a failing stream — surfaces as the neutral `RDFImportException`, and
  no partial graph is handed out. Turtle only for
  now; a further format is meant to arrive as a further operation, and a quad
  format (TriG, N-Quads) needs a result other than a single `Graph`.
- **`PrefixedGraphImport`** — `GraphImport` for a caller that also needs the
  prefixes the document declares: one pass returns a `PrefixedGraph`, the graph
  and a map from prefix to namespace, in the form `GraphExport` takes. The last
  declaration of a prefix counts, a relative namespace is resolved against the
  base in force where it is declared, and a declaration `GraphExport` would
  refuse fails the import. It is a port of its own, not an operation of
  `GraphImport`: an existing implementation of that port could only refuse it at
  run time.
- **`GraphExport`** — the way back: an in-memory `ReadableGraph` (a snapshot, a
  `CONSTRUCT` result, a slice of one resource) as a document to a byte stream. It
  touches no store. The format is a media type out of the implementation's
  `mediaTypes()`, always including `text/turtle`, and not an `RdfFormat`: that enum
  is the closed list `DatasetExport` promises, over which callers may switch
  exhaustively. A graph has no prefixes, so the caller passes them; they shorten
  the document and never change its triples. A literal keeps its lexical form,
  distinct blank nodes stay distinct whatever their identifiers, so the document
  reads back as an isomorphic graph. An IRI or literal the store would refuse or
  that holds an unpaired surrogate, an invalid prefix or an unknown media type is an
  `IllegalArgumentException` before the first byte. The stream stays the caller's,
  and a failure while writing is an `RdfExportException`, as for `DatasetExport`.
- **`DatasetTransactor`** / **`DatasetTx`** — an atomic, all-or-nothing
  unit-of-work (`inTransaction(work)`; roll back on any `RuntimeException` or
  `Error` the work throws — the adapter catches `Throwable` itself rather than
  relying on the backend connection rolling back at close time). `DatasetTx`
  composes `GraphStore`, `SparqlQuery` and `SparqlUpdate`
  ([ADR-0011](docs/adr/0011-datasettx-composes-content-ports.md)): every
  operation those three ports declare, called through a `DatasetTx`,
  participates in the same transaction instead of each being its own implicit,
  single-operation transaction the way it is when one of those ports is used
  directly. `DatasetTx` adds two operations of its own, both statement patterns
  with `null` as wildcard. `contains(graph, s, p, o)` is a guard read stated as
  a pattern rather than as a query, so a backend can answer it from its own
  pattern lookup instead of through query evaluation — the longer path, and the
  one on which a backend can lose the conflict. `match(graph, s, p, o)` returns
  the matching triples and observes only the pattern, where `snapshot` observes
  the whole named graph; a read of a few subjects of a concurrently written
  graph states them as patterns there instead of exporting the graph. Clearing
  or dropping a whole named graph is the exception, depending on the store: on
  RDF4J's `NativeStore` a concurrent `clear` of the graph (or a SPARQL `CLEAR`/
  `DROP` of it) conflicts with every pattern read in it, matched or not, while
  the `MemoryStore` lets a pattern the clear did not touch commit. On both
  stores, clearing any one graph makes a concurrent read across all graphs (an
  `ask` with `GRAPH ?g { … }`) fail with a conflict at commit, while a read
  bound to another graph commits. A SPARQL `CLEAR ALL`/`DROP ALL`
  fails a concurrent `contains`/`count`/`ask` read of the cleared data on both
  stores (RDF4J 6.1.0's `NativeStore` missed it; 6.2.0-M2 does not). On a
  `NativeStore` a conflict can also come without any opposing writer when other
  threads read outside transactions; retry every conflict there.
  Optimistic-concurrency guards belong here, not in `ask` — see the "Limits"
  notes on `DatasetTransactorRdf4j`. The
  loser of such a race fails at commit with the port's neutral
  `ConcurrencyConflictException`, so a caller can catch and retry without
  naming a backend exception type. Not every operation observes the same
  amount of the graph, though: `add`/`remove` conflict only on the individual
  triples they touch (each is checked and mutated one triple at a time via a
  pattern lookup), while `contains`/`match`/`count`/`snapshot`/`ask`/`select` conflict on
  whatever they read — up to the whole named graph for a wildcard `count` or
  `snapshot` — because a caller that already read that much is meant to lose the
  race against a concurrent writer to it, the same way a `contains` guard is
  meant to. `add`/`remove` used to fall into the whole-graph case too, sampling
  the graph's size before and after the write; that made two transactions
  adding disjoint triples to the same named graph conflict almost every time,
  a false conflict rather than a real one, since neither transaction read
  anything the other wrote ([ADR-0012](docs/adr/0012-per-triple-conflict-surface-for-add-remove.md)).
  That holds for writers of *disjoint* triples. Two writers of the *same*
  triple get whatever the backend's isolation gives them: both may commit and
  both may report it inserted (or removed), so deltas of concurrent writers must
  not be summed; the port promises neither a conflict nor an exact delta there
  ([ADR-0020](docs/adr/0020-delta-and-conflict-promise-holds-for-disjoint-writers.md)).

Every query and update method on `SparqlQuery`, `SparqlUpdate` and `DatasetTx`
also has a `Map<String, RDFTerm>` bindings overload
([ADR-0010](docs/adr/0010-sparql-parameter-binding.md)): each entry substitutes
its value for the same-named `?variable` before the operation runs, so a caller
assembling a query around an external value binds it instead of concatenating
it into the SPARQL string — closing a SPARQL-injection and escaping gap the
`String`-only methods left open. The `String`-only overloads are unchanged and
remain the right choice when there is nothing to bind.

Hosting a pool of datasets — open-or-create / shut down / delete / list, addressed
by an opaque id — is deliberately not one of these ports; it is a separate
concern in `rdf-dataset-hosting` (see below).

`SELECT` results are rows of `BindingSet`, which lives in this module rather than
in the data model
([ADR-0003](docs/adr/0003-bindingset-in-dataset-layer.md)).

### Named graphs only — not an RDF 1.1 dataset

A "dataset" here is a store of *named graphs*, nothing more. It is intentionally
**not** an [RDF 1.1 dataset](https://www.w3.org/TR/rdf11-concepts/#section-dataset):
there is no unnamed default graph, graph names are always IRIs (never blank
nodes), and a context-less SPARQL read ranges over the *union* of all named
graphs rather than a default graph. The default graph is left out until a
consumer needs it.

## The RDF4J adapter (`rdf-dataset-rdf4j`)

Implements the content ports on top of an RDF4J `Repository`, without leaking
RDF4J types to callers ([ADR-0005](docs/adr/0005-rdf4j-backend-for-dataset-ports.md),
scope corrected by [ADR-0026](docs/adr/0026-rdf4j-adapter-public-surface.md)).
The statement holds for every public type except the `Repository` that the
dataset wrappers take by design (`GraphStoreRdf4j(Repository)` and the like) and
the `internal` package, which is not public API. The term adapters in
`io.kogn.rdf.rdf4j` (`RDF4JIRI`, `RDF4JLiteral`, `RDF4JBlankNode`, `RDF4JTriple`,
`RDF4JGraph`, `RDF4JFactory`) are `final`; they are created through
`RDF4JFactory` (or `RDF4JIRI.of`), and `PublicApiStructureTest` pins that no
public member names an RDF4J type:

- `GraphStoreRdf4j` / `SparqlQueryRdf4j` / `SparqlUpdateRdf4j` /
  `DatasetExportRdf4j` / `DatasetTransactorRdf4j` (with the package-private
  `DatasetTxRdf4j`) each wrap a *caller-supplied* `Repository` and are
  store-agnostic — hand them an initialized `Repository` from anywhere and they
  work. They never initialize it themselves: on a repository that is shut down
  (or was never initialized) every operation fails with a
  `DatasetStorageException` instead of starting the store again. A query of the
  wrong form is told apart from a failed evaluation only where the `Repository`
  parses a query while preparing it, as every `SailRepository` does; a
  `SPARQLRepository` sends it to its endpoint unparsed. The adapters do not
  build a store; assembling one is the hosting adapter's job (below).
- `DatasetExportRdf4j` streams: `RepositoryConnection#export` feeds a `Rio`
  writer that writes straight to the caller's stream, so no intermediate `Model`
  is built and a dataset larger than memory can still be dumped. The Turtle and
  TriG writers' abbreviation of numbers and booleans is switched off, because it
  normalizes them and a literal has to keep its lexical form. The four
  writers that serve `RdfFormat` are resolved through `Rio`'s `ServiceLoader`
  registry. Their modules are runtime dependencies, except `rdf4j-rio-turtle`
  and `rdf4j-rio-ntriples`: they are compile dependencies, the first for that setting
  and for `GraphImportRdf4j` (below), both for `GraphExportRdf4j` (below).
- `GraphImportRdf4j` needs no `Repository`: it runs a
  subclass of RDF4J's `TurtleParser` (so `rdf4j-rio-turtle` is a compile
  dependency) that refuses directional language strings and a tagless
  `rdf:langString` before RDF4J rewrites them to `xsd:string`, and refuses a
  literal the store would refuse by running it through the conversion
  `GraphStoreRdf4j#add` applies (`RDF4JConverters.toRDF4JValue`, RDF4J's
  validating literal creation). It adds each statement to the result as it is
  reported, rejecting an RDF 1.2 term with the same check the read paths use. The
  result is a backend-free `SimpleGraph`, so it carries no RDF4J type. The
  class implements `PrefixedGraphImport` too, checking each prefix declaration by the
  rule `GraphExportRdf4j` applies, because RDF4J's parser does not check prefix
  names. All operations share this one path; a form without a base hands the
  parser no base at all (`null`, not an empty string), and the parser then
  refuses a relative reference no absolute `@base` resolves as a fatal error
  with its line.
- `GraphExportRdf4j` needs no `Repository` either. It writes Turtle and N-Triples
  with RDF4J's writers, created directly from a fixed list instead of looked up in
  `Rio`'s registry, so the formats on offer do not depend on the caller's
  classpath. The graph is read once and converted completely before the writer is
  created, IRIs and literals through the conversion `GraphStoreRdf4j#add` applies;
  that is what lets it refuse a term before the first byte. Blank nodes get labels
  of its own (`b0`, `b1`, …), because RDF4J's writers map different identifiers to
  one label (`a b` and `a20b` to `_:a20b`). Prefixes are checked against the
  Turtle grammar here and handed to a subclass of `TurtleWriter`, since the
  writer itself renames valid names such as `a.b`.
- Foreign term implementations are accepted throughout via `RDF4JConverters`:
  with RDF4J's validating value factory for the stores, `GraphExportRdf4j` and
  `RDF4JGraph.add`, and with the plain one, checking only what the `RDF` contract
  names, for `RDF4JFactory` and for lookups and removals in an `RDF4JGraph`,
  so the adapter is a genuine portability layer rather than an RDF4J-only island
  ([ADR-0004](docs/adr/0004-converter-based-interop.md)).

## Dataset hosting (`rdf-dataset-hosting`, `rdf-dataset-hosting-rdf4j`)

Owning a *pool* of stores is a separate concern from reading and writing one:
`rdf-dataset-hosting` is the port for it and `rdf-dataset-hosting-rdf4j` its
RDF4J backend ([ADR-0009](docs/adr/0009-dataset-hosting-module-split.md)). The
port is deliberately kept off the content-port path, because hosting — a
registry, leasing, eviction, seeding, a storage root, on-disk deletion — is a
concern of whatever process owns the stores, not an RDF concept, and is
structurally unconstructible for a store this library does not host.

`DatasetLifecycle` is pure mechanism: a dataset is obtained through
`acquire(DatasetId)`, which returns a leased `DatasetHandle`; while any lease is
open the backing store cannot be evicted (`shutDown`) or deleted (`delete`). Any
idle/TTL *policy* lives with the consumer. `DatasetStoreConfig` carries only
backend-neutral knobs (persistence); engine
specifics never enter the port layer. For that reason `DatasetHandle` is named
"handle", not "dataset": it is a short-lived, leased session onto the store —
not a value-typed RDF dataset — that exposes the content ports and must be closed
to release its lease.

Settled semantics worth knowing before consuming it:

- **A persistent lifecycle owns its storage location exclusively.** It caches
  each dataset's store and holds it open, and the backing engine locks the
  directory. Two lifecycles over the same storage root do not share the physical
  store — the second one's `acquire` of the same dataset fails with
  `DatasetStoreLockedException`, the hosting port's subtype of
  `rdf-dataset`'s `DatasetStorageException`, with the engine's lock signal as
  cause, so a consumer can tell the user "another process holds this dataset"
  without importing an engine type. That call takes no lease, runs no on-create
  hook and removes nothing. Construct one lifecycle per storage location and
  share it across every logical repository that reads or writes
  there; that is also what makes cross-repository reads within a dataset possible
  at all. The lock is process-held, so a second JVM over the same directory fails
  the same way — no in-process arrangement avoids it. On POSIX systems a process
  that merely opens and closes RDF4J's lock file releases its own lock on the store. As a
  precaution, the adapter tries to refuse a second lifecycle of the same process before
  that happens; this is no guarantee and no substitute for the one lifecycle per
  storage location.
- **`DatasetLifecycleRdf4j` is the sole builder and owner of the `Repository`**
  (a `MemoryStore` for `IN_MEMORY`, a `NativeStore` for `PERSISTENT`); it is
  never handed out. The content ports behind each handle are the `rdf-dataset-rdf4j`
  wrappers, composed over that `Repository`.
  The class is `final`: the on-disk layout, the creation and deletion markers and the
  delete walk live in the package-private `DatasetStorage`, which a test replaces
  through a package-private constructor instead of subclassing the lifecycle
  ([ADR-0028](docs/adr/0028-hosting-port-names.md)).
- **A handle exposes all five content ports, `DatasetExport` among them.** Since
  the lifecycle never hands out its `Repository`, the accessor is the only way a
  hosted dataset can be serialized at all — which is why it was added even though
  a new abstract method on `DatasetHandle` breaks every implementation of that
  interface ([ADR-0013](docs/adr/0013-standalone-dataset-export-port.md) records
  the port design and named this gap while it was still open). The guard against
  a closed handle is checked when the export call starts, so closing a handle
  does not abort a dump already streaming — it only drops the lease that was
  keeping the store from being evicted underneath it.
- **A hosted store takes in no RDF 1.2 terms.** The RDF4J adapter wraps the store
  it builds in a sail (`RDF11Sail`) that refuses to add a statement whose object is
  a triple term or a directional language string, or a literal whose language tag
  ends in `--ltr` or `--rtl` (`STRLANG("x", "en--ltr")`), which a `NativeStore` reads
  back as a directional language string. It is the one place every write
  passes — `INSERT DATA`, `INSERT … WHERE`, `LOAD`, `ADD`/`COPY`/`MOVE` — and the
  one that exists only where this library builds the store: the content adapters
  over a caller-supplied `Repository` check nothing on write. The caller sees a
  `SparqlEvaluationException`, like for any other well-formed update the store
  cannot carry out: whether an update is refused can depend on a loaded document or
  on what the store holds, not only on the call. `SILENT` does not hide it, since a
  swallowed refusal would commit a half-done `COPY SILENT`. Only adding is checked, so
  a persistent dataset that already holds such content opens, exports it and lets
  it be removed.
- **In-flight protection is per-dataset lease counting under a lock**,
  closing the time-of-check-to-time-of-use race between acquisition and
  eviction/deletion. The lock is the bin lock of a `ConcurrentHashMap`, not one per
  dataset: creating, shutting down or deleting one dataset can delay the same calls
  for another one, mostly one in the same bin. Enforcement reaches the accessors too: each of
  `graphStore()`/`sparqlQuery()`/`sparqlUpdate()`/`datasetExport()`/`transactor()`
  returns a thin,
  per-handle wrapper that throws `IllegalStateException` once *that* handle is
  closed, while the underlying shared instance keeps working for any other open
  handle on the same dataset. `shutDownAll()`, a method of the `DatasetLifecycle` port, is the deliberate exception — a
  last-resort teardown that does not consult lease counts, logging a warning
  naming any dataset still leased before tearing everything down regardless.
- **`shutDown` reports which of three things it did** (`DatasetShutdownOutcome`),
  rather than evicting silently: the dataset was shut down, it still has open
  leases and the call was a no-op, or the lifecycle was not holding it at all.
  That last case is not an
  error — an already-evicted or merely persisted identifier is exactly what a
  sweep runs into, and `list()` reports persisted-but-not-open datasets too, so it
  cannot be reconstructed from a second call. The distinction is what lets a
  consumer's idle/TTL policy retry only when a lease is genuinely held, count an
  eviction it really performed, and treat an identifier already gone as done
  ([ADR-0015](docs/adr/0015-three-valued-dataset-close-outcome.md)). A failed
  teardown of the backing store still exits with the backend's exception instead
  of an outcome.
- **`shutDown` is eviction only for a `PERSISTENT` store; for `IN_MEMORY` it
  destroys.** The resume half of eviction — drop the store, re-`acquire` later,
  find the data — needs storage to resume *from*, and an `IN_MEMORY` dataset has
  none: shutting it down discards its contents, and the next `acquire` builds an empty
  store and re-runs the on-create hook, the same outcome as `delete`. The
  "one-time" in the hook's contract is therefore scoped to the store, not to the
  `DatasetId`. This matters because the port invites a consumer to write one
  generic idle/TTL policy against it: applied uniformly, that policy resumes
  cheaply against `PERSISTENT` and silently wipes `IN_MEMORY`. Documented rather
  than prevented — refusing or no-op'ing the call would break the callers relying
  on today's behaviour, and there is no third *behaviour* to offer.
- **A creation that is interrupted does not leave an acquirable dataset.** If the
  process is killed while the on-create hook is seeding, nothing rolls the
  creation back. The dataset's directory therefore carries a `.creating` file
  from before the store writes anything until the hook has succeeded; if the file
  cannot be written, the creation fails. A directory still carrying it after a
  restart is treated like the deletion leftover of a failed delete below. While the
  lifecycle itself is creating a dataset, neither of its listings names it. Before
  such a leftover is cleared away, RDF4J's own lock on the store is asked for: if
  another owner holds it, `acquire`, `delete` and `clearDeletionLeftover` fail with
  `DatasetStoreLockedException` and touch nothing; if that cannot be determined, they
  fail with an `UncheckedIOException` and touch nothing either. That is a precaution, not
  coordination: one lifecycle per storage location stays the contract, and the class
  Javadoc of `DatasetLifecycleRdf4j` names what the lock does not cover. A dataset
  without the file is intact, whatever version wrote it. The marker covers the death of the process; after a power
  failure a dataset's content is as durable as the `NativeStore` makes it.
- **A `delete` that fails does not leave an acquirable dataset.** Removing a
  persistent dataset's storage is a directory walk, so it can fail in the middle
  and leave a deletion leftover behind — a directory that is no longer empty and would
  otherwise be opened as an existing dataset, skipping the on-create hook and
  handing the consumer something that is neither the old dataset nor a fresh one.
  The failure is logged at `ERROR` as well as rethrown, and marks the identifier
  as carrying a deletion leftover — every failed delete marks it this way,
  regardless of how far the on-disk teardown got, even one that failed on its
  very first file. The mark is a `.deleting` file written inside the dataset's
  own directory before the teardown starts and removed as the last thing in it, so
  it survives a process restart and a second `DatasetLifecycleRdf4j` instance over
  the same storage root, not just the instance that attempted the delete; an
  in-process set is the fallback for when writing that file itself fails. An empty
  directory, all that is left if only its own removal fails, counts as a leftover
  without a mark. The next `acquire` first retries the
  cleanup: it succeeds and the dataset is created and seeded afresh, or it fails
  again and `acquire` refuses the identifier with an `IllegalStateException` for
  as long as the leftover is there. `list` leaves the identifier out meanwhile,
  even though its directory still exists — the listing reports what an
  implementation can rule out, not a promise that every remaining identifier is
  one `acquire` would open at that moment.
- **A deletion leftover is maintained through a port of its own**,
  `DatasetMaintenance`, which `DatasetLifecycleRdf4j` implements alongside
  `DatasetLifecycle` ([ADR-0018](docs/adr/0018-dataset-maintenance-port.md)).
  `listDeletionLeftovers` names exactly the identifiers `list` leaves out for
  their leftover — read from the storage, so it finds them after a
  restart too — and fails as a whole rather than return a partial set if the
  storage root cannot be read. `clearDeletionLeftover` retries the cleanup
  *without* creating anything in place of the leftover, which is what a
  maintenance run wants and `acquire` cannot give it; it refuses an intact
  dataset, open or merely persisted, because removing one is `delete`, the only
  path that guards against open leases. An identifier carrying neither is
  reported as `NOTHING_TO_CLEAR`, not as an error, and a cleanup that fails again
  rethrows and leaves the identifier barred. It is a separate port rather than
  more methods on `DatasetLifecycle` because clearing up a deletion leftover is
  maintenance, not working with a dataset, and a consumer that never runs
  maintenance never sees it.
- **Storage that cannot be determined fails, it is not guessed.** Every operation
  that looks at the storage — `list`, `listDeletionLeftovers`, `acquire`, `delete`,
  `clearDeletionLeftover` — throws `UncheckedIOException` when it cannot tell
  whether the storage root, a dataset's directory or one of its markers exists,
  rather than take what it cannot examine for absent: a `delete` that returns has
  left nothing behind, and a listing that returns is complete. Neither
  holds for a symbolic link in place of a dataset's directory, which is not
  supported: `delete` does not follow it, so the files stay in its target, and while
  the target is missing no listing names the dataset. Nor can an unmounted volume below the
  storage root be told from an empty location: `delete` returns normally, both
  listings are empty, and `acquire` may create a new dataset below the mount point,
  although the old ones are back once the volume is mounted. `list()` skips
  directories under the storage root that are not datasets (strict UTF-8 decoding, `DatasetId` validation and a
  round trip back to the directory name); a foreign directory whose name
  happens to be a valid encoded id is still listed (as a leftover if it is empty),
  a documented limit.
  `shutDownAll()` waits for a first creation that is still running, and the
  instance stays usable afterwards.
- **The opaque `DatasetId` is Base64url-encoded into a single directory
  segment**, so values like `"../etc"` cannot escape the storage root. The mapping
  is injective because `DatasetId` rejects malformed Unicode (unpaired surrogates).
  A segment has to fit a file name of 255 bytes, so a `PERSISTENT` lifecycle
  accepts ids of at most 191 bytes in UTF-8 and refuses longer ones with an
  `IllegalArgumentException`; the port itself sets no length limit.

## SHACL validation (`rdf-shacl`, `rdf-shacl-rdf4j`)

A standalone validation port: `ShaclValidation.validate(data, shapes, options)`
takes two `ReadableGraph`s and answers with a `ShaclReport`
([ADR-0007](docs/adr/0007-standalone-shacl-validation-port.md)). It is
non-transactional and stateless — it validates a *candidate* graph before a
write rather than constraining a store, which suits the single-writer case where
one adapter owns every write. A transactional variant (RDF4J's `ShaclSail` on the
write path) is a different tool for shared stores and is not what this is.

Settled semantics worth knowing before consuming it:

- **Conformance is recomputed, not taken from RDF4J.** Only `Severity.VIOLATION`
  makes a report non-conforming; `sh:Warning` and `sh:Info` results are carried
  in `results()` but never flip `conforms`. RDF4J's own report treats *any*
  result as non-conforming, so the adapter deliberately diverges from it.
- **Messages are handed over whole.** `ShaclResult.messages()` carries every
  `sh:resultMessage` as a `ShaclMessage(text, language)` with its tag intact,
  and the port picks none of them: a language fallback chain is a deployment
  decision and belongs where that context exists. The list order is a parse-order
  artifact of the shapes graph and carries no meaning — select by tag, not by
  position. Tags are lower-cased so that selection actually works.
- **A result carries its terms as they are.** `ShaclResult.focusNode()` is an
  `RDFTerm`, so a literal focus node keeps its kind and datatype and is not
  confused with an IRI of the same text. `path()` is rendered in SPARQL property
  path syntax (`<iri>`, `^`, `/`, `|`, `*`, `+`, `?`), not as a blank node
  label, and is `null` for a shape without a path. `severity()` is the closed
  `Severity` enum; `severityIRI()` is the reported `sh:resultSeverity` IRI next
  to it, so a custom severity can keep its identity on a backend that reports
  it. The RDF4J backend reports a custom severity as `sh:Violation`, so there
  `severityIRI` is `sh:Violation` as well.
- **RDFS subclass reasoning is opt-in** (`ValidationOptions.rdfsSubClassReasoning`,
  default off), and a silent no-op if no `rdfs:subClassOf` axioms are present in
  either graph.
- **A shapes graph is evaluated in full or rejected.** RDF4J accepts constructs
  it does not evaluate and reports conformance, so the adapter checks the shapes
  graph first and throws `ShaclValidationException` naming the construct. For the
  `sh:` namespace the check is a positive list of predicates: what RDF4J
  evaluates, what asks for no validation (`sh:name`, `sh:order`, report terms),
  and declarations that do nothing until something uses them. Everything else —
  repetition paths, `sh:xone`, validators, `sh:entailment`, SHACL-JS,
  `sh:expression`, a misspelled term — is rejected, as are targets other than
  `sh:SPARQLTarget`, queries that do not parse or call an unknown function, and
  the few cases where RDF4J evaluates a known term wrongly without a word, such as
  an empty `sh:or` or `sh:node` on a property shape. A term counts as
  used where it is a predicate or the type of a target, so the SHACL vocabulary
  may be part of the shapes graph. The class Javadoc of `ShaclValidationRdf4j`
  holds the full list and what the check cannot tell
  ([ADR-0030](docs/adr/0030-shapes-graph-evaluated-in-full-or-rejected.md)).
- **RDF4J's proprietary SHACL extensions and DASH are switched off**, so
  `ValidationOptions` alone decides reasoning behaviour, and identical shapes do
  not validate differently per backend. Shapes using
  `http://rdf4j.org/shacl-extensions#` predicates, DASH constraints or DASH
  targets are rejected; target with standard SHACL instead.
- **The shapes are exactly the `shapes` argument.** A `sh:shapesGraph` triple or
  an `rdf4j-ext:DataAndShapesGraphLink` inside the shapes graph is dropped before
  RDF4J reads it; RDF4J would follow it to another shapes graph and skip every
  shape it was handed. This matters for `validate(g, g, options)`, where a data
  graph naming its shapes graph is also the shapes graph. In the data graph the
  triple is plain data and stays. `owl:imports` is not followed.
- **The number of results is not capped.** RDF4J caps results at 1000 per constraint by
  default; the adapter lifts that cap and the total one. The price
  is memory: a run over badly broken data holds every result at once.
- **A report can conform although the data does not, where two focus nodes share a
  value node.** RDF4J can lose the result for one of them if a property shape
  checks its value nodes by further property shapes, which ordinary shapes do.
  Inside `sh:or`, `sh:qualifiedValueShape` or two nested `sh:not` the report can then
  conform wrongly; elsewhere it lacks a result, and inside `sh:not` it can also
  hold a violation that is none. One target node is enough if two of its value nodes
  share a node in turn. The defect depends on the data, so such shapes are not
  rejected; the class Javadoc has examples.
- **Validation opens no network connection.** A shapes graph may come from an
  untrusted source, so a SPARQL query in it that holds a `SERVICE` call ends the run
  with `ShaclValidationException` before any part of the query is evaluated. The
  query is refused as a whole, whether or not the data would lead to the call:
  under `SERVICE SILENT` or in an expression such as `COALESCE`, RDF4J would
  swallow the refusal of the single call and report on an answer nobody gave. Only
  a call with an empty body (`SERVICE <e> {}`) passes: RDF4J's parser drops it.
- **A run that yields no report at all fails with the port's neutral
  `ShaclValidationException`** — an unparsable shapes graph, a construct the
  backend does not support, a term it rejects. A malformed RDF list or a cyclic
  blank-node path expression in the shapes graph is rejected the same way before
  RDF4J sees it, since RDF4J would exhaust the heap or the stack on it (an IRI is
  always a predicate path, so `ex:p sh:inversePath ex:p` is no cycle). Valid
  shapes can still be too long or nested too deep for the stack RDF4J recurses on;
  that `StackOverflowError` is translated as well. The adapter translates no other
  `Error`, but RDF4J may wrap one, an `OutOfMemoryError` for instance, in an
  exception of its own, which then arrives translated with the `Error` in its cause
  chain. The exception is the counterpart to the dataset ports'
  `ConcurrencyConflictException`: the caller handles a broken input without naming
  a backend exception type, with the backend's own signal kept as `cause`. A *non-conforming* data graph is not
  this — that is a normal run reporting `conforms() == false`.

`rdf-shacl-rdf4j` wraps RDF4J's `ShaclValidator` and loads both graphs into
transient in-memory sails per call. It depends on `rdf-terms` and `rdf-shacl`
only — never on the dataset modules — so validation and storage stay separable.

## Content-addressed identifiers (`rdf-cid`)

`ContentAddressedIRIGenerator.generateIRI(base, graph)` derives a deterministic
RFC 6920 name `ni:///sha3-256;<digest>` from the triples describing the resource
`base`, so the same content always mints the same identifier and re-importing a
dataset is detectable without keeping a ledger of what was imported before
([ADR-0014](docs/adr/0014-content-addressed-iri-module.md),
[ADR-0019](docs/adr/0019-content-addressed-iri-as-ni-name.md)). The derivation is
the procedure **ni-rdf/1**, specified byte for byte in
[`docs/spec/ni-rdf/v1.md`](docs/spec/ni-rdf/v1.md) with test vectors in
[`vectors/v1.json`](docs/spec/ni-rdf/vectors/v1.json); the specification is
normative and this module is one implementation of it. It replaces the graph's
own name with a placeholder, checks a cost bound, canonicalizes the graph with
RDFC-1.0 (SHA-256), serializes the result into a sorted, length-prefixed
S-expression tagged `ni-rdf/1` — blank nodes under their own kind tag with the
canonical label RDFC-1.0 assigns them — and hashes it with SHA3-256.

Two things callers need to know before persisting the result anywhere:

- **The caller names the resource by its base IRI** — an IRI without a `#`
  fragment, passed in and never inferred from the triples
  ([ADR-0017](docs/adr/0017-content-addressed-iri-takes-the-base.md)). Every IRI
  subject must be the base or a fragment IRI of it (`<base#part>`, compared on
  the IRI string before the first `#`); a base with a fragment, an IRI subject
  of another resource, no subject of the base at all, or a triple reachable from
  none of them raise `IllegalArgumentException` rather than silently addressing a
  partial graph (so do the other preconditions of spec §3; the message starts
  with the spec's failure code) — a wrong answer is worse than no answer here,
  because deduplication and integrity checks both read "same identifier" as "same
  content".
- **The graph's own name is not content; everything else is.** While hashing,
  the base IRI is replaced in every position (subject, predicate, object, the
  datatype of a literal without a language tag; `rdf:langString` is never mapped) by a self placeholder under kind tag `S`, and a fragment
  IRI of the base by kind tag `F` plus the fragment string. Every other term
  goes in in full — an IRI by its IRI string, a literal by lexical form,
  datatype IRI *and* language tag (lower-cased). The replacement runs *before*
  RDFC-1.0 canonicalization, through a reserved `urn:uuid:` IRI the spec fixes,
  so the blank node label order cannot depend on the base either. A resource can
  therefore carry its own `ni:` name as its subject and be recomputed against
  it, whereas a foreign IRI in object position still changes the identifier
  ([ADR-0016](docs/adr/0016-content-addressed-iri-self-placeholder.md)).

**Renaming to the identifier.** `BaseRebaser.rebase(graph, from, to)` is the
step after `generateIRI`: it replaces the base IRI and every fragment IRI of it
(`<from#f>` becomes `<to#f>`) in every position, the datatype IRI of a literal without a language tag included, and
works on terms, never on text, so an IRI that merely begins with the old base
stays. Generating over the result with the identifier as base returns the same
identifier, which is how a reader verifies description against name (spec §6).
It does not depend on the digest procedure, so it is a class of its own rather
than a method of the generator port. A graph that already uses the new base is
refused, since the rename would merge distinct IRIs.

Unlike the other two port families, `rdf-cid` carries its own and only
implementation, `ContentAddressedIRIGeneratorSexpr` (package `io.kogn.rdf.cid.sexpr`,
where `BaseRebaser` lives too; everything else there is package-private, and the
implementation runs the steps of spec §1.3 in one method, `derive` —
[ADR-0025](docs/adr/0025-content-addressed-iri-internals-and-names.md)) — there is no backend to
swap, because the algorithm is arithmetic over `rdf-terms` values rather than a
call into a store. It depends on `rdf-terms` alone among our modules and on no
RDF4J artifact (`CidPortHasNoBackendDependencyTest` pins that the same way
`rdf-shacl` does). It is the only backend-free module in this repository with a
third-party dependency: `com.apicatalog:titanium-rdfc` for RDFC-1.0, which brings
`titanium-rdf-api` and `titanium-rdf-n-quads` along and nothing else; the RDF4J
adapter modules pull considerably more. SHA3-256,
the digest, and base64url are JDK-native and add no dependency of their own.
titanium-rdfc sorts by code point, as RDFC-1.0 requires, only from 4.0.0 on
(filip26/titanium-rdf-canon#65; earlier versions sort by UTF-16 code unit), so
the dependency must not drop below that; the vector `code-point-order` pins the
order.

## Versioning (`rdf-versioning`)

`ResourceVersioning` versions RDF resources inside the caller's open `DatasetTx`
([ADR-0021](docs/adr/0021-resource-versioning-module.md)); it never opens a
transaction of its own. The unit is the subject-bounded slice of a *proxy IRI*
(its `#fragment` IRIs and blank-node closure), written only through
`replaceDraft` under an opaque `RevisionToken` per proxy IRI, so a stale writer
gets a `RevisionConflictException` instead of a silent overwrite. `publish`
derives the CID of each draft with `rdf-cid` and stores the slice renamed to
that CID once in the content store, copies the draft into the published view
and appends a history entry, for several proxy IRIs atomically; the draft stays,
and publishing an unchanged draft is a no-op
([ADR-0022](docs/adr/0022-draft-publish-versioning-per-proxy-iri.md)). `delete`
removes the draft and the published slice and appends a tombstone entry;
versions and earlier entries stay. `publishState` reports one of four values:
never published, published unchanged, published with unpublished changes,
deleted.

Every operation reads through `DatasetTx#match` and `#contains` with patterns
bound to its own proxy IRI — or to the CID, the history entries, the fragment
IRIs and the blank nodes of its slice — and never exports a graph. On a backend
that tracks what a transaction read (RDF4J under `SERIALIZABLE`), an operation
conflicts exactly with concurrent changes to the patterns it reads — and, on a
store that counts clearing a whole named graph as changing every pattern in it,
with a concurrent clear of a graph it reads (see `DatasetTx` above). Writes of a
proxy IRI read its revision counter and raise it when they write: an unchanged
`publish` and a `delete` of a proxy IRI deleted already write nothing, so two
of them on the same proxy IRI both commit. A slice is read subject by
subject — the proxy IRI, each fragment IRI, each blank node it reaches — and
the fragment IRIs of the draft and of the published slice come from the draft
and the published fragment index in the history graph. Per operation:
`readDraft` reads the counter, the draft fragment index and the draft;
`replaceDraft` the counter, the draft fragment index, the draft over the
indexed fragment IRIs and every fragment IRI the new triples name, and each
blank node of the new triples and the old draft (the shared-blank-node check);
`publish` the counter, the draft fragment index, the draft and the history
entries, and unless unchanged the published fragment index, the published slice
and whether the content store holds the version, by one pattern on the CID or
one of its fragment IRIs; `readPublished` the published
fragment index and the published slice; `history` the entries; `publishState`
the entries and, unless never published or deleted, the draft fragment index
and the draft; a version read by CID every history entry naming the CID, of
any proxy IRI, and the version, and a read by sequence number first the
entries of the proxy IRI as well; `delete` the counter,
the draft fragment index, the draft, each blank node of the draft and the
entries, and unless deleted already without a draft the published fragment
index and the published slice; and every operation reads the content-graph
binding in the config graph. Which of two transactions fails depends on what
each read and on the order of the commits.
Where each reads what the other writes, they conflict whichever commits first:
two writers of the same proxy IRI (each reads the counter the other raises),
two publishes that store the same new CID (each reads the content store where
the other adds it), the first operations on a dataset not yet bound to its
content graph (each reads the binding the other writes), and two `replaceDraft` calls on
disjoint proxy IRIs whose contents carry the same blank node (as per-document
parser labels produce) — one after the other the second gets an
`AmbiguousBlankNodeException`, concurrently the second to commit gets a
`ConcurrencyConflictException`. Where only one reads what the other writes, it
fails if the other commits first and both commit otherwise: a `readDraft`
against a write of the same proxy IRI, a version read against any write of a
history entry naming its CID (a publish of a draft with that CID, even when the
version is stored already, or a `delete` whose tombstone names it), and a read
by sequence number also against a write of an entry of its proxy IRI. A
`replaceDraft` fails if a write past the library commits first that touches a
triple in the content graph about the proxy IRI, about a fragment IRI the new
triples name or the draft fragment index records, or about a blank node of the
new triples or the old slice;
committing first, it makes the foreign writer fail only if that one read a
pattern the `replaceDraft` changed — a `DatasetTx#add` observes only the
triples it adds. A `readPublished`, `history` or version read of a proxy IRI
does not conflict with a `replaceDraft` of it; otherwise operations on disjoint
proxy IRIs commit side by side. Consumers retry reads as well as writes. The read cost follows the slice and the history of the one proxy
IRI, not the dataset — as long as the backend indexes each pattern. A read of a
version also reads every history entry naming that CID, so its cost grows with
the number of entries sharing the content. The shared-blank-node check reads
blank nodes in object position with subject and predicate unbound; `MemoryStore`
and a `NativeStore` the hosting module creates with its default index spec
(`spoc,posc,cosp`) index that, a `NativeStore` with RDF4J's default `spoc,posc`
has no index led by the object or the graph and scans the whole store for it —
every graph of the dataset, history and content store included — once per blank
node of the slice.
Fragment IRIs cannot be found by a pattern, so the library records the fragment
subjects of every slice it writes in the history graph: those of the draft and
of the published copy as bookkeeping triples of the proxy IRI, beside the
revision counter, and those of a version on every history entry that names its
CID. A fragment IRI belongs to the stored slice only if the last write through
the library had it as a subject. That write removes the triples of every
fragment IRI of the earlier slice, so a triple on any other fragment IRI was
written past the library — possibly on a fragment IRI that write left out — and
is not part of the slice until a write names it. If such a triple shares a blank node with the slice, `replaceDraft` and
`delete` reject the write with `AmbiguousBlankNodeException`.

A versioned dataset keeps the caller's content graph (the draft view) beside
four fixed graphs of the library — published view, content store, history and
config — named by `VersioningGraphs` and described by the vocabulary
`VocabVersioning`
([ADR-0023](docs/adr/0023-versioned-dataset-fixed-named-graphs.md)). The
namespace of these graphs, `VersioningGraphs.PREFIX`, is reserved for the
library, for graphs of later versions too: callers create no graphs of their own
there, and a content graph under it is rejected. `VersioningMaintenance`
moves the content graph to another, empty graph and the recorded binding with
it, in one transaction
([ADR-0032](docs/adr/0032-versioning-maintenance-port.md)). It reads the whole
content graph, so it fails if a change of that graph commits before it, and every
operation of `ResourceVersioning` still open when it commits fails, since each
reads the binding. A query
without `FROM` / `GRAPH` runs over the union of all named graphs of the dataset
and so sees duplicates and CID subjects; consumers name their graphs. The design discussion behind ADR-0021–0023
is kept as historical background in
[`docs/design/105-versioning.md`](docs/design/105-versioning.md).

## Build & release

Java 25, built with the pinned Maven wrapper (`./mvnw`). The version is a single
`${revision}` property; a release is a manually triggered CI workflow on `main`,
which tags the commit `vX.Y.Z` only after a successful upload — pushing a tag by
hand triggers nothing ([ADR-0006](docs/adr/0006-revision-versioning-and-release.md)).
Deployment runs exclusively through CI, never locally. See the [README](README.md)
and [CONTRIBUTING](CONTRIBUTING.md) for the day-to-day commands.

## Non-goals

- No default graph / full RDF 1.1 dataset semantics (see above).
- No RDF 1.2 extensions: the data model is RDF 1.1. Triple terms and
  directional language strings have no representation; a hosted store refuses
  both on write, keeping them out of a caller-supplied `Repository` is the
  caller's job, the read paths and `GraphImport` reject both, and
  `DatasetExport` writes whatever the store holds.
- No SPARQL `DESCRIBE`.
- No object mapping, and no general reasoning or inference layer — this is a
  data-model and store-access abstraction, not a framework. The one exception is
  narrow and opt-in: `ValidationOptions.rdfsSubClassReasoning` resolves
  `rdfs:subClassOf` for the duration of a validation call, so a shape may target
  a superclass. It infers nothing beyond that and nothing is materialised.
