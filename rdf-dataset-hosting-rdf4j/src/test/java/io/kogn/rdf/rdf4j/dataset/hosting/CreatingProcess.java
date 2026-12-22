// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.rdf4j.dataset.hosting;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import io.kogn.rdf.dataset.hosting.DatasetId;
import io.kogn.rdf.dataset.hosting.DatasetStoreConfig;
import io.kogn.rdf.dataset.hosting.DatasetStoreConfig.Persistence;
import io.kogn.rdf.rdf4j.RDF4JFactory;
import io.kogn.rdf.rdf4j.RDF4JIRI;
import io.kogn.rdf.terms.Graph;
import io.kogn.rdf.terms.IRI;

/**
 * Another operating-system process that creates a dataset and stops in the middle of seeding it: the
 * first of two seed triples is written, then it waits for its standard input. The test either lets it
 * finish or kills it there.
 */
final class CreatingProcess implements AutoCloseable {

  static final IRI SEED_GRAPH = RDF4JIRI.of("https://example.org/seed");

  private static final String HALF_SEEDED = "half-seeded";
  private static final String CREATED = "created";

  private final Process process;
  private final BufferedReader output;

  private CreatingProcess(final Process process) {
    this.process = process;
    this.output = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
  }

  /** Starts the process and returns once it is inside the hook, one triple written. */
  static CreatingProcess startAndSeedHalf(final Path root, final DatasetId id) throws IOException {
    final Process process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
        "-cp", System.getProperty("java.class.path"), CreatingProcess.class.getName(), root.toString(), id.value())
        .redirectError(ProcessBuilder.Redirect.DISCARD)
        .start();
    final CreatingProcess creating = new CreatingProcess(process);
    creating.awaitLine(HALF_SEEDED);
    return creating;
  }

  /** Kills the process where it stands, without any shutdown hook. */
  void kill() throws InterruptedException {
    process.destroyForcibly();
    if (!process.waitFor(30, TimeUnit.SECONDS)) {
      throw new IllegalStateException("the creating process did not die");
    }
  }

  /** Lets the process finish seeding and shut its lifecycle down. */
  void finish() throws IOException, InterruptedException {
    process.getOutputStream().close();
    awaitLine(CREATED);
    process.waitFor(30, TimeUnit.SECONDS);
  }

  @Override
  public void close() {
    process.destroyForcibly();
  }

  private void awaitLine(final String expected) throws IOException {
    String line = output.readLine();
    while (line != null && !line.equals(expected)) {
      line = output.readLine(); // log output
    }
    if (line == null) {
      throw new IllegalStateException("the creating process ended before it reported '" + expected + "'");
    }
  }

  public static void main(final String[] args) {
    final DatasetLifecycleRdf4j lifecycle = new DatasetLifecycleRdf4j(new DatasetStoreConfig(Persistence.PERSISTENT),
        Path.of(args[0]), DatasetLifecycleRdf4j.DEFAULT_INDEX_SPEC, (id, graphStore) -> {
          graphStore.add(SEED_GRAPH, seed("first"));
          System.out.println(HALF_SEEDED);
          try {
            System.in.read();
          } catch (final IOException e) {
            throw new UncheckedIOException(e);
          }
          graphStore.add(SEED_GRAPH, seed("second"));
        });
    lifecycle.acquire(new DatasetId(args[1])).close();
    lifecycle.shutDownAll();
    System.out.println(CREATED);
  }

  /** One seed triple, told apart by {@code name}. */
  static Graph seed(final String name) {
    final RDF4JFactory rdf = new RDF4JFactory();
    final Graph graph = rdf.createGraph();
    graph.add(rdf.createTriple(RDF4JIRI.of("https://example.org/" + name), RDF4JIRI.of("https://example.org/p"),
        RDF4JIRI.of("https://example.org/o")));
    return graph;
  }
}
