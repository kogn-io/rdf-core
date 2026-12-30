# ADR-0032: Moving the content graph is an operation of a versioning maintenance port

Status: Accepted (2026-12-30)

## Context

A versioned dataset is bound to one content graph IRI, recorded in the config
graph on first use and checked on every later one
([ADR-0023](0023-versioned-dataset-fixed-named-graphs.md)). An application that
has to rename that graph, because its own namespace changes, could only edit the
config graph by hand, a graph that belongs to the library. Tracked in
[issue #300](https://github.com/kogn-io/kognio-rdf/issues/300).

## Decision

A new port `VersioningMaintenance` in `rdf-versioning`, beside
`ResourceVersioning`, with the implementation `VersioningMaintenanceNamedGraphs`:

```java
void moveContentGraph(DatasetTx tx, IRI from, IRI to);
```

It moves every triple of `from` to `to` and replaces the recorded binding, in the
caller's transaction.

**A port of its own.** An abstract method on `ResourceVersioning` would break
every implementation outside this repository, and the split holds on the merits,
as in [ADR-0018](0018-dataset-maintenance-port.md): a `ResourceVersioning` is
bound to one content graph and works on proxy IRIs, while a move names two
content graphs and leaves every instance bound to the old one unusable.

**The caller names the old IRI.** If the dataset records another one, the move
fails with `ContentGraphMismatchException`, as every operation does. A dataset
that records none is refused too: there is no binding to move, and binding it on
the way would switch versioning on as a side effect.

**The target must be empty.** Merging would turn the triples already there into
drafts, or into parts of one, and nothing could separate the two again. A caller
who wants the merge empties or moves the target itself first.

**The move conflicts with every concurrent change of the content graph.** It
reads that graph as a whole, deliberately, where the other operations read only
the patterns of their proxy IRI. Every other operation reads the binding the move
replaces, so one still open when the move commits fails.

## Consequences

- Purely additive; the check against an accidental mismatch stays as it is.
- Proxy IRIs, versions, history and revision counters do not name the content
  graph and are untouched; revision tokens stay valid across a move.
- Instances bound to the old IRI fail from the commit on. Queries that name the
  old graph are the application's to change.
- A write past the library that does not read the binding and commits after the
  move takes effect on the moved dataset, and the library cannot see it: triples
  added to the old graph stay behind, triples added to the target join the
  content graph, and a clear of the target removes the content just moved. The
  move is to run while no other writer is active.
- A triple the backend rejects on reading, or one outside RDF 1.1, as a SPARQL
  update can store it, blocks the move until it is removed.
- The content graph is held in memory during the move. That is accepted for a
  rare maintenance step.
