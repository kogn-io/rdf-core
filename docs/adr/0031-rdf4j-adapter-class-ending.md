# ADR-0031: `Rdf4j` is the fixed ending of the RDF4J adapter classes; corrects ADR-0025

Status: Accepted (2026-12-30) — corrects the acronym rule of
[ADR-0025](0025-content-addressed-iri-internals-and-names.md); its other
decisions stand

## Context

ADR-0025 writes acronyms in capitals, project-wide. It exempts names that were
already published and lets other modules follow when they are next touched. It
does not mention the classes that implement a port on RDF4J, all of which end in
`Rdf4j` (`GraphStoreRdf4j`, `ShaclValidationRdf4j`, …).

- Read literally, the older ones keep their ending and every new one ends in
  `RDF4J`, so two spellings of the same ending would stand side by side.
- `GraphImportRdf4j` was added after ADR-0025 with the old ending, so the rule
  was not followed for it.

## Decision

- A class that implements a port on RDF4J is named after the port with the ending
  `Rdf4j`. This holds for existing and new classes, public or not.
- Everywhere else the acronym rule of ADR-0025 is unchanged.

## Consequences

- No class is renamed; users of the adapter modules change nothing.
- The ending deviates from the acronym rule on purpose. Other names in the same
  modules, such as `RDF4JFactory`, keep the capitals.
