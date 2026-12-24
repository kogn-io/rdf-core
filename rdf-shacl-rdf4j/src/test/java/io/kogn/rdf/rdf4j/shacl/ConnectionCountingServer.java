// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Fred Hauschel

package io.kogn.rdf.rdf4j.shacl;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.CompletableFuture;

/**
 * A server on the loopback interface that hangs up on every client and counts them, so a test can
 * prove that nothing contacted its {@link #endpoint()}.
 */
final class ConnectionCountingServer implements AutoCloseable {

  private static final int ANY_PORT = 0;
  private static final int BACKLOG = 50;

  private final ServerSocket server;
  private final CompletableFuture<Integer> sentinelPort = new CompletableFuture<>();
  private final CompletableFuture<Integer> connections = new CompletableFuture<>();

  ConnectionCountingServer() throws IOException {
    this.server = new ServerSocket(ANY_PORT, BACKLOG, InetAddress.getLoopbackAddress());
    Thread.ofPlatform().daemon().name("connection-counting-server").start(this::acceptUntilSentinel);
  }

  /** The URL of a SPARQL endpoint at this server. */
  String endpoint() {
    return "http://" + server.getInetAddress().getHostAddress() + ":" + server.getLocalPort() + "/sparql";
  }

  /**
   * Stops counting and returns the number of connections made so far. The server accepts
   * connections in the order they were made, so a connection of its own marks the end.
   */
  int stopAndCount() throws IOException {
    try (Socket sentinel = new Socket()) {
      sentinel.bind(new InetSocketAddress(server.getInetAddress(), ANY_PORT));
      sentinelPort.complete(sentinel.getLocalPort());
      sentinel.connect(server.getLocalSocketAddress());
      return connections.join();
    }
  }

  private void acceptUntilSentinel() {
    int count = 0;
    try {
      while (true) {
        try (Socket client = server.accept()) {
          if (client.getPort() == sentinelPort.getNow(-1)) {
            connections.complete(count);
            return;
          }
          count++;
        }
      }
    } catch (IOException e) {
      connections.completeExceptionally(new UncheckedIOException(e));
    }
  }

  @Override
  public void close() throws IOException {
    server.close();
  }
}
