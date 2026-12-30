# kognio-rdf — Contributor Notes

Backend-agnostic RDF abstraction: a pure data model, dataset ports and a
swappable RDF4J backend. Published under Apache-2.0.

## Modules

| Directory | Artifact | Role |
|---|---|---|
| `rdf-terms` | `io.kogn.rdf:rdf-terms` | RDF data model (term interfaces, graph types, vocab); **RDF 1.1** — the RDF 1.2 extensions (triple terms, directional language strings) have no representation; a store built by `rdf-dataset-hosting-rdf4j` refuses both on write, a language tag ending in `--ltr`/`--rtl` included (package-private `RDF11Sail`), keeping them out of a caller-supplied `Repository` is the caller's job, and the dataset ports reject both where a read would convert them. **Library-free** — no external dependencies. |
| `rdf-dataset` | `io.kogn.rdf:rdf-dataset` | Backend-agnostic dataset content ports: `GraphStore`, `SparqlQuery` (read), `SparqlUpdate` (write), `DatasetExport` (serialize the dataset or one named graph to a stream, in an `RdfFormat`; non-transactional, see ADR-0013), `GraphImport` (parse a Turtle document from a stream into a `Graph`, against a base IRI or without one — then a relative IRI no `@base` of the document resolves is rejected; failing with `RDFImportException`; touches no store), `PrefixedGraphImport` (the same in one pass with the document's prefix declarations, as a `PrefixedGraph`: the last declaration of a prefix counts, namespaces are absolute, a declaration `GraphExport` would refuse fails the import; a port of its own so that implementations of `GraphImport` need not provide it), `GraphExport` (write an in-memory `ReadableGraph` as a document to a stream, in a format chosen by media type out of `mediaTypes()`, with the caller's prefixes; a refused argument writes no byte; touches no store), `DatasetTransactor`, `DatasetTx`. Nothing here presumes the library hosts the store. |
| `rdf-dataset-rdf4j` | `io.kogn.rdf:rdf-dataset-rdf4j` | RDF4J implementation of the dataset content ports — store-agnostic wrappers over a caller-supplied `Repository`; `GraphImportRdf4j` (Rio's Turtle parser; implements `PrefixedGraphImport` too) and `GraphExportRdf4j` (Rio's Turtle and N-Triples writers, a fixed list) need none. |
| `rdf-dataset-hosting` | `io.kogn.rdf:rdf-dataset-hosting` | Multi-tenant dataset hosting port: `DatasetLifecycle` (open-or-create/shut down/delete/list/shut down all by opaque `DatasetId`, lease-protected; `acquire` returns a leased `DatasetHandle` — an access handle, not an RDF dataset — and reports a store another lifecycle or process holds locked as `DatasetStoreLockedException`, a `DatasetStorageException` with the backend's lock signal as cause), with `DatasetStoreConfig`; `DatasetMaintenance` (enumerate/clear the deletion leftover of a failed delete or an interrupted creation, never an intact dataset — a port of its own because clearing up a leftover is maintenance, not working with a dataset, ADR-0018) beside it. Depends on `rdf-dataset` for the content ports the handle exposes. |
| `rdf-dataset-hosting-rdf4j` | `io.kogn.rdf:rdf-dataset-hosting-rdf4j` | RDF4J implementation of the hosting port: builds and owns `MemoryStore`/`NativeStore` repositories and composes the `rdf-dataset-rdf4j` wrappers behind leased handles. |
| `rdf-shacl` | `io.kogn.rdf:rdf-shacl` | Backend-agnostic SHACL validation port: `ShaclValidation.validate(data, shapes, options)` over `ReadableGraph`, returning a neutral `ShaclReport`/`ShaclResult`/`ShaclMessage`/`Severity` (every `sh:message` survives with its language tag; the port picks no language). **Depends only on `rdf-terms`** — no rdf4j. |
| `rdf-shacl-rdf4j` | `io.kogn.rdf:rdf-shacl-rdf4j` | RDF4J implementation of the SHACL port (wraps `ShaclValidator`); evaluates a shapes graph in full or rejects it with `ShaclValidationException` naming the construct (`UnsupportedConstructs`: a positive list of `sh:` and `rdf4j-ext:` predicates, so an unknown term is rejected; plus DASH constraints, `sh:target`s other than `sh:SPARQLTarget`, sibling shapes under `sh:qualifiedValueShapesDisjoint true`, unknown `sh:flags`, `sh:node` on a property shape, an empty `sh:or`, and queries that do not parse, call an unknown function or read `$shapesGraph`; the known RDF4J defect, a report that can wrongly conform where focus nodes share a value node, is in the class Javadoc). A term counts as used as a predicate or as the type of a target, not where a vocabulary defines it. Opens no network connection: evaluating a shapes-graph query that holds a `SERVICE` call, `SILENT` included, ends in `ShaclValidationException`, and so does a stack overflow on over-long or over-deep shapes. **Store-independent** — does not depend on `rdf-dataset`/`-rdf4j`. |
| `rdf-cid` | `io.kogn.rdf:rdf-cid` | Content-addressed IRI generation port: `ContentAddressedIRIGenerator.generateIRI(base, graph)` (and `procedureTag()`, the tag `ni-rdf/1` of the deriving procedure as a value) returns a deterministic RFC 6920 name `ni:///sha3-256;<digest>` derived from the triples describing the resource `base`, by the procedure **ni-rdf/1** (`docs/spec/ni-rdf/v1.md` + `vectors/v1.json`, CC-BY-4.0 — the spec is normative, the code follows it): RDFC-1.0 canonicalization (SHA-256), SHA3-256 over a canonical, length-prefixed S-expression serialization tagged `ni-rdf/1`. Every term goes into the digest in full, datatype and language tag (case-normalized) included, except the base IRI (and its `#fragment` IRIs), which goes in as a self placeholder. The caller passes the base (no fragment); it is never inferred. A graph violating a precondition of spec §3 (IRI subject that is neither the base nor one of its `#fragment` IRIs, triples none of them reaches, reserved IRI, non-RDF-1.1 term, …) is rejected (`IllegalArgumentException`, message starts with the spec's failure code); a graph over the cost limit of spec §4.3 throws `CanonicalizationResourceLimitExceededException` — see ADR-0014, ADR-0016, ADR-0017, ADR-0019. Port `io.kogn.rdf.cid.ContentAddressedIRIGenerator`; its sole implementation `ContentAddressedIRIGeneratorSexpr` and `BaseRebaser` are the only public types of `io.kogn.rdf.cid.sexpr`, every other type there is package-private (the steps of spec §1.3, ADR-0025); port and implementation share this leaf module, as in `rdf-shacl`. **Depends on `rdf-terms` alone among our modules** — no rdf4j — and is the only backend-free module in this repository with a third-party dependency: `com.apicatalog:titanium-rdfc` (bringing `titanium-rdf-api`, `titanium-rdf-n-quads`). titanium-rdfc sorts by code point from 4.0.0 on (filip26/titanium-rdf-canon#65); the vector `code-point-order` pins that order. `BaseRebaser.rebase(graph, from, to)` renames the base IRI and its `#fragment` IRIs on terms, in every position including the datatype of a literal without a language tag (spec §6), so a resource can be renamed to its own identifier and still verify. |
| `rdf-versioning` | `io.kogn.rdf:rdf-versioning` | Versioning of RDF resources over the caller's `DatasetTx` (ADR-0021–0024, ADR-0027, ADR-0032): port `ResourceVersioning` with its sole implementation `ResourceVersioningNamedGraphs` in the same module. A versioned dataset keeps its views, versions and history in fixed named graphs; their IRIs (`VersioningGraphs`, `https://w3id.org/kognio/rdf/versioning/graph/{published,content-store,history,config}`) and the module's own vocabulary (`VocabVersioning`, `https://w3id.org/kognio/rdf/versioning#`) live **only here**, never in `rdf-terms`; history metadata uses `dcterms` from `VocabDct`. The whole prefix `VersioningGraphs.PREFIX` is reserved for the library. The caller names only its content graph (none under that prefix), which the first use records in the config graph and every later use checks (`ContentGraphMismatchException` otherwise). Operations: `readDraft`/`replaceDraft` (`DraftSlice`, `RevisionToken`; `RevisionConflictException`, `AmbiguousBlankNodeException`), `publish` (`EntryDetails` → `PublishResult` of per-proxy-IRI `EntryResult`s, atomic over several proxy IRIs), `readPublished`/`readVersionByCID`/`readVersion`/`history` (`HistoryEntry` with its `cid`, `EntryKind` `PUBLISH`/`TOMBSTONE`)/`publishState` (`PublishState`, four values incl. `DELETED`), `delete` (`EntryDetails` → `DeleteResult`, tombstone `versioning:Tombstone`; history and versions stay). Beside it the port `VersioningMaintenance` (implementation `VersioningMaintenanceNamedGraphs`): `moveContentGraph(tx, from, to)` moves the content graph and its binding to another IRI; `from` must be the recorded graph, `to` must be empty. **Compile dependencies `rdf-dataset` and `rdf-cid` only** — no rdf4j, no hosting; `rdf-dataset-rdf4j` is test-scoped. |

Directory name = artifact id; the Java packages are `io.kogn.rdf.*`.

## Tech stack

- **Java 25** (`maven.compiler.release=25`)
- **Maven 4** via the checked-in wrapper (`./mvnw`) — no local Maven needed.
- Versions centralized via `${revision}` in the root `pom.xml`.

## Build & test

```bash
./mvnw verify          # build + test (rdf4j integration tests run too)
./mvnw -pl <module> test
```

## Branches & releases

`main` is the only long-lived branch and the default — feature branches fork off
it, pull requests target it. There is no `develop`; a maintenance branch is cut
only if an older line ever needs a patch.

A **ruleset enforces this**, it is not a habit you can skip: `main` takes no
direct pushes, and there is no bypass — the rule binds admins as well. Every
change lands through a pull request on which CodeQL must have reported. No
approving review is required (single maintainer), so a green pull request can be
merged by its own author. Only `error`-level alerts and security alerts of `high`
or worse block the merge; `note`-level findings do not — they surface in the
Security tab instead of standing in the way, so quality findings still need
someone to look. Releases are unaffected: `release.yml` pushes the `vX.Y.Z` tag
only, never a commit on `main`.

Pull requests land by **rebase** — `gh pr merge <nr> --rebase`. GitHub allows all
three strategies on this repository, so the convention is not enforced and has to
be followed by hand: `main` stays linear, and a pull request keeps its individual
commits rather than collapsing into one. Squashing would fold a review round
("fix the finding") back into the commit it corrected, which is exactly the
history worth keeping. Write commits that are worth reading on `main`, then.

Deployment runs **exclusively through CI** (GitHub Actions), never locally:

- **Snapshot** — a push to `main` deploys the current `${revision}` (a
  `*-SNAPSHOT`, see the root POM for the exact value) to the Maven Central
  Portal snapshot repository. Deploys run one at a time; a waiting one is
  replaced by a newer push, so not every commit gets its own snapshot. If every
  deploy fails on a checksum of the remote `maven-metadata.xml`, repair it once
  with `gh workflow run snapshot.yml -f lax-checksums=true --ref main`.
- **Release** — start the *Release to Maven Central* workflow by hand on `main`
  (Actions tab, or `gh workflow run release.yml -f version=X.Y.Z --ref main`);
  the version goes in without a leading `v`. It builds with `-Drevision=X.Y.Z
  -Pcentral-release`, GPG-signs, uploads the bundle, and only then tags the
  commit `vX.Y.Z` and cuts a GitHub release — so a failed run leaves no tag
  behind. A version with a SemVer pre-release suffix (`0.4.0-M1`) becomes a
  GitHub pre-release, never the "Latest" release. Pushing a `v*` tag by hand
  triggers nothing.

The POM sets `autoPublish=false`: Central validates the bundle, and the final
"Publish" is confirmed by hand in the portal. The tag therefore marks *uploaded*,
not *published*. Afterwards bump `<revision>` in the root POM to the next
`-SNAPSHOT`.

## Conventions

- **Conventional Commits** (`type(scope): subject`), **Semantic Versioning**.
- **ADRs are Markdown files under `docs/adr/`** (index: `docs/adr/README.md`; number and
  status live in the file; Proposed → Accepted in place; a correction is a successor ADR).
  They are not kept in the arknet store — the arknet ADR skill is not responsible here.
- **The project is called `kognio-rdf`** — that spelling, lowercase, everywhere a
  human-readable name appears (POM `<name>`s, README, docs, prose). The Maven
  coordinate `io.kogn.rdf` and the `io.kogn.rdf.*` packages are something else:
  a DNS-derived namespace, already published on Maven Central, and they stay.
  Not an inconsistency to clean up. The repository is `kogn-io/kognio-rdf`.
- **Module artifact ids stay `rdf-*`.** Only the parent POM carries the project
  name (`kognio-rdf`, #126); the modules keep `rdf-terms`, `rdf-dataset`, … on
  purpose. Consumers depend on the modules directly, so renaming them would break
  every consumer and need relocation POMs on Central, while the parent is
  referenced by no one outside this repository. Not an inconsistency to clean up.
- **Acronyms are written in capitals** — `IRI`, `RDF` (`ContentAddressedIRIGenerator`,
  `generateIRI`, `RDFDatasetCanonicalizer`), as in the core interfaces (`IRI`, `RDF`). Names
  published before this rule stay on purpose: `SimpleRdf`, the `Vocab*` classes, `RdfFormat`,
  `RdfExportException`. Applied to `rdf-cid` first (ADR-0025); other modules follow when they
  are touched. **Exception:** `Rdf4j` is the fixed ending of the classes that implement a port
  on RDF4J (`GraphStoreRdf4j`, `ShaclValidationRdf4j`, …), new ones included: most of them were
  published with it, and renaming them would break their users for the spelling alone
  (ADR-0031).
- `record` for value objects (Commons-RDF-oriented term types).
- `rdf-terms` stays **library-free** — do not add dependencies there.
- Follow existing patterns, don't guess — look it up in the code.
- Tests: JUnit 5 + AssertJ. Test domain logic; bug fix = failing-test-first.
- **ALWAYS read a file before editing** (the build formats via spotless automatically).
- **License header**: every `.java` carries the SPDX header at the top of the file
  (`// SPDX-License-Identifier: Apache-2.0` + `// Copyright <year> Fred Hauschel`).
  The source is `java-license-header.txt`; spotless (`licenseHeader`) writes/enforces
  it — `spotless:apply` adds missing ones, `spotless:check` (in `verify`) is the
  CI gate. Exception: `package-info.java` (deliberately skipped by spotless).
- **Javadoc gate**: the public/protected API must be fully documented.
  `maven-javadoc-plugin` runs in `verify` with `doclint=all` + `failOnWarnings` —
  missing comments/`@param`/`@return`/`@throws` or unresolvable `{@link}` fail the
  build; every package carries a `package-info.java`. Private members are exempt
  (default `show=protected`). The release javadoc jar (`-Pcentral-release`)
  inherits the same config (no more `doclint=none`).
