# ADR-0030: A shapes graph is evaluated in full or rejected; corrects ADR-0007

Status: Accepted (2026-12-22) — corrects a consequence of
[ADR-0007](0007-standalone-shacl-validation-port.md)

## Context

A backend can accept a construct in a shapes graph and not evaluate it. The
report then conforms although a constraint was never checked, and the caller
cannot tell. ADR-0007 accepted this false green deliberately for RDF4J's own
vocabulary, `rdf4j-ext:targetShape` in particular. The same happened for SHACL
Advanced Features, SHACL-JS, DASH, `sh:entailment` and for any misspelled `sh:`
predicate.

## Decision

An implementation of the SHACL port evaluates a shapes graph in full or rejects
it with `ShaclValidationException`, naming the construct. For the `sh:` namespace
the check is a positive list of what the backend evaluates and of the terms that
ask for no validation; an unknown term is rejected. Predicates of a foreign
vocabulary are annotations, except those the implementation knows to be
constraints.

The same goes for a construct the backend knows but evaluates wrongly wherever it
is used, an empty `sh:or` in RDF4J for instance. A backend defect that shows only
with particular data is no reason to reject the shape. It is documented by the
implementation instead.

The decision of ADR-0007 to switch the backend's extensions off stands. Shapes
that use them are now rejected instead of ignored.

## Consequences

- Breaking: a shapes graph that conformed only because a construct was ignored
  now raises an exception.
- "In full" is about constructs, so a known defect of the backend remains: a report
  can conform although the data does not, where two focus nodes share a value node.
  RDF4J can lose the result for one of them if a property shape checks its value
  nodes by further property shapes, which ordinary shapes do. Inside `sh:or` or
  `sh:qualifiedValueShape` the report can then conform wrongly; elsewhere it lacks a
  result, and inside `sh:not` it can hold a violation that is none. Rejecting these
  shapes would hit many common shapes graphs that are evaluated correctly.
- The positive list follows the backend. An RDF4J upgrade that evaluates more, or
  a new SHACL version with new terms, needs an update of the list; until then
  such a term is rejected, which is the safe side.
- A second implementation of the port has to provide such a check of its own.
  Which constructs it rejects may differ and is part of its documentation.
