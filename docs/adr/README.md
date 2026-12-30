# Architecture Decision Records

Short records of the design decisions behind kognio-rdf, in
[MADR](https://adr.github.io/madr/)-style. Each file captures one decision: its
context, the choice made, and the consequences.

These are numbered fresh from 1; they document the current OSS codebase and are
not a historical log of every change that led here.

| ADR | Title |
|---|---|
| [0001](0001-irifactory-minimal-interface.md) | IRIFactory as a minimal IRI-creation interface |
| [0002](0002-terms-dependency-free-data-model.md) | The terms module is a dependency-free data model |
| [0003](0003-bindingset-in-dataset-layer.md) | BindingSet lives in the dataset port layer |
| [0004](0004-converter-based-interop.md) | Converter-based cross-implementation interop |
| [0005](0005-rdf4j-backend-for-dataset-ports.md) | RDF4J backend for the dataset ports |
| [0006](0006-revision-versioning-and-release.md) | CI-friendly versioning with `${revision}` and manually triggered releases |
| [0007](0007-standalone-shacl-validation-port.md) | Standalone, non-transactional SHACL validation port |
| [0008](0008-datasettx-contains-guard.md) | `DatasetTx#contains` as the conflict-protected guard read |
| [0009](0009-dataset-hosting-module-split.md) | Split dataset hosting into its own module |
| [0010](0010-sparql-parameter-binding.md) | SPARQL parameter binding via `Map<String, RDFTerm>` overloads |
| [0011](0011-datasettx-composes-content-ports.md) | `DatasetTx` composes `GraphStore`, `SparqlQuery` and `SparqlUpdate` |
| [0012](0012-per-triple-conflict-surface-for-add-remove.md) | Per-triple conflict surface for `DatasetTx#add`/`#remove` |
| [0013](0013-standalone-dataset-export-port.md) | `DatasetExport` is a standalone, non-transactional port |
| [0014](0014-content-addressed-iri-module.md) | Content-addressed IRI generation as its own leaf module |
| [0015](0015-three-valued-dataset-close-outcome.md) | `DatasetLifecycle#close` reports a three-valued outcome |
| [0016](0016-content-addressed-iri-self-placeholder.md) | The content-addressed IRI replaces the graph's own name with a placeholder |
| [0017](0017-content-addressed-iri-takes-the-base.md) | `generateIri` takes the base IRI as an argument |
| [0018](0018-dataset-maintenance-port.md) | Clearing up after a failed delete is a port of its own |
| [0019](0019-content-addressed-iri-as-ni-name.md) | The content-addressed IRI is an RFC 6920 `ni:` name over a specified input |
| [0020](0020-delta-and-conflict-promise-holds-for-disjoint-writers.md) | The delta and conflict promise of `add`/`remove` holds for disjoint writers only |
| [0021](0021-resource-versioning-module.md) | Versioning of RDF resources as its own backend-free module over `DatasetTx` |
| [0022](0022-draft-publish-versioning-per-proxy-iri.md) | Draft/publish versioning per proxy IRI over a library-owned slice |
| [0023](0023-versioned-dataset-fixed-named-graphs.md) | A versioned dataset keeps views, versions and history as fixed named graphs in one dataset |
| [0024](0024-versioning-fragment-index-and-corrections.md) | The fragment index is part of the stored format of a versioned dataset; corrections to ADR-0022 and ADR-0023 |
| [0025](0025-content-addressed-iri-internals-and-names.md) | `rdf-cid` hides its internals and names its steps after the specification; acronyms are capitals |
| [0026](0026-rdf4j-adapter-public-surface.md) | The RDF4J adapters keep RDF4J types out of their public surface; corrects ADR-0004 and ADR-0005 |
| [0027](0027-versioning-cid-term-and-port-names.md) | The stored term of a history entry's CID is `versioning:cid`; the port names follow what they carry; corrects ADR-0024 |
| [0028](0028-hosting-port-names.md) | The hosting port names its acts and its states once; corrects ADR-0015 and ADR-0018 |
| [0029](0029-null-arguments-raise-nullpointerexception.md) | A null argument raises `NullPointerException`; corrects ADR-0017 |
| [0030](0030-shapes-graph-evaluated-in-full-or-rejected.md) | A shapes graph is evaluated in full or rejected; corrects ADR-0007 |
| [0031](0031-rdf4j-adapter-class-ending.md) | `Rdf4j` is the fixed ending of the RDF4J adapter classes; corrects ADR-0025 |
| [0032](0032-versioning-maintenance-port.md) | Moving the content graph is an operation of a versioning maintenance port |
