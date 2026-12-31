package dev.searchforge;

import static org.junit.jupiter.api.Assertions.*;

import dev.searchforge.distributed.*;
import dev.searchforge.index.Document;
import dev.searchforge.node.SearchEngine;
import dev.searchforge.query.Hybrid;
import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DistributedTest {
  @TempDir Path directory;

  static final class Child implements AutoCloseable {
    final Process process;
    final URI uri;
    final Capture capture;
    final Path log;
    boolean closed;

    Child(Process process, URI uri, Capture capture, Path log) {
      this.process = process;
      this.uri = uri;
      this.capture = capture;
      this.log = log;
    }

    URI uri() {
      return uri;
    }

    @Override
    public synchronized void close() throws Exception {
      if (closed) return;
      process.destroy();
      if (!process.waitFor(5, TimeUnit.SECONDS)) {
        process.destroyForcibly();
        assertTrue(process.waitFor(5, TimeUnit.SECONDS));
      }
      capture.finish(log);
      closed = true;
    }
  }

  // Keep OS-inherited child handles away from temporary log files on Windows.
  // Drain the pipe concurrently, join it, then write a parent-owned diagnostic file.
  record Capture(Thread reader, ByteArrayOutputStream output) {
    static Capture start(Process process) {
      var output = new ByteArrayOutputStream();
      var reader =
          Thread.ofVirtual()
              .start(
                  () -> {
                    try (var input = process.getInputStream()) {
                      input.transferTo(output);
                    } catch (IOException ignored) {
                      /* Killing a child may close its pipe during a read. */
                    }
                  });
      return new Capture(reader, output);
    }

    void finish(Path log) throws Exception {
      reader.join(5000);
      assertFalse(reader.isAlive(), "Child log reader did not stop");
      Files.write(log, output.toByteArray());
    }
  }

  private Child start(String name, Class<?> main, String... args) throws Exception {
    Path ready = directory.resolve(name + ".ready");
    Files.deleteIfExists(ready);
    var command = new ArrayList<String>();
    command.add(
        Path.of(
                System.getProperty("java.home"),
                "bin",
                System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java")
            .toString());
    command.addAll(List.of("-cp", System.getProperty("java.class.path"), main.getName()));
    command.addAll(List.of(args));
    Path log = directory.resolve(name + ".log");
    var builder = new ProcessBuilder(command).redirectErrorStream(true);
    if (main == ManagedMain.class)
      builder
          .environment()
          .put(
              "SEARCHFORGE_CLUSTER_KEY",
              directory.getFileName().toString() + "-test-fixture-012345");
    var process = builder.start();
    var capture = Capture.start(process);
    long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
    while (System.nanoTime() < until && process.isAlive()) {
      if (Files.exists(ready)) {
        String port = Files.readString(ready).trim();
        if (!port.isEmpty())
          return new Child(process, URI.create("http://127.0.0.1:" + port), capture, log);
      }
      Thread.sleep(20);
    }
    process.destroyForcibly().waitFor();
    capture.finish(log);
    fail("Child failed startup: " + Files.readString(log));
    return null;
  }

  private Child worker(int shard, int port) throws Exception {
    return start(
        "worker" + shard,
        WorkerMain.class,
        "" + shard,
        "3",
        "" + port,
        directory.resolve("data" + shard).toString(),
        directory.resolve("worker" + shard + ".ready").toString());
  }

  private <T> T post(HttpClient client, URI base, String path, Object body, Class<T> type)
      throws Exception {
    var request =
        HttpRequest.newBuilder(base.resolve(path))
            .timeout(Duration.ofSeconds(10))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofByteArray(Protocol.JSON.writeValueAsBytes(body)))
            .build();
    var response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
    assertEquals(
        200,
        response.statusCode(),
        new String(response.body(), java.nio.charset.StandardCharsets.UTF_8));
    return Protocol.JSON.readValue(response.body(), type);
  }

  @Test
  void fourRealProcessesMatchSingleNodeThenReportWorkerLossAndRecovery() throws Exception {
    try (var w0 = worker(0, 0);
        var w1 = worker(1, 0);
        var w2 = worker(2, 0);
        var client = HttpClient.newHttpClient();
        var local = new SearchEngine()) {
      var docs = new ArrayList<Document>();
      for (long id = 1; id <= 90; id++)
        docs.add(
            new Document(
                id,
                id % 3 == 0
                    ? "rare rare red fox"
                    : id % 3 == 1
                        ? "blue fox jumps " + "blue ".repeat((int) (id % 7))
                        : "red fox red"));
      local.update(docs, Set.of());
      List<Child> workers = List.of(w0, w1, w2);
      for (int shard = 0; shard < 3; shard++) {
        final int selected = shard;
        var batch =
            new Protocol.Batch(
                docs.stream().filter(d -> d.id() % 3 == selected).toList(), Set.of());
        post(client, workers.get(shard).uri(), "/ingest", batch, Map.class);
        post(
            client,
            workers.get(shard).uri(),
            "/ingest",
            batch,
            Map.class); // idempotent state on duplicate request
      }
      try (var coordinator =
          start(
              "coordinator",
              CoordinatorMain.class,
              "0",
              directory.resolve("coordinator.ready").toString(),
              w0.uri().toString(),
              w1.uri().toString(),
              w2.uri().toString())) {
        var routed =
            post(
                client,
                coordinator.uri(),
                "/ingest",
                new Protocol.Batch(docs, Set.of()),
                Map.class);
        assertEquals("COMPLETE", routed.get("status"));
        var diagnostics = post(client, coordinator.uri(), "/diagnostics", Map.of(), List.class);
        assertEquals(3, diagnostics.size());
        for (Object row : diagnostics)
          assertEquals(30, ((Number) ((Map<?, ?>) row).get("documents")).intValue());
        for (String query :
            List.of(
                "red fox",
                "rare OR blue",
                "\"red fox\"",
                "red AND fox",
                "absent",
                "(rare OR blue) AND fox")) {
          var expected = local.search(query, 3, 12);
          var actual =
              post(
                  client,
                  coordinator.uri(),
                  "/search",
                  new Protocol.QueryRequest(query, 3, 12, 5000),
                  Protocol.DistributedResult.class);
          assertEquals("COMPLETE", actual.status());
          assertEquals(expected.totalHits(), actual.totalHits());
          assertEquals(
              expected.hits().stream().map(h -> h.id()).toList(),
              actual.hits().stream().map(h -> h.id()).toList());
          for (int i = 0; i < expected.hits().size(); i++)
            assertEquals(expected.hits().get(i).score(), actual.hits().get(i).score(), 1e-12);
        }
        int restartPort = w1.uri().getPort();
        w1.close();
        var partial =
            post(
                client,
                coordinator.uri(),
                "/search",
                new Protocol.QueryRequest("fox", 0, 10, 5000),
                Protocol.DistributedResult.class);
        assertEquals("PARTIAL", partial.status());
        assertEquals(List.of(1), partial.missingShards());
        assertEquals("available_shards", partial.scoringScope());
        assertEquals(60, partial.totalHits());
        var partialWrite =
            post(
                client,
                coordinator.uri(),
                "/ingest",
                new Protocol.Batch(
                    List.of(new Document(90, "fox"), new Document(91, "fox")), Set.of()),
                Map.class);
        assertEquals("PARTIAL", partialWrite.get("status"));
        var writeOutcomes = (List<?>) partialWrite.get("shards");
        assertEquals("ACKNOWLEDGED", ((Map<?, ?>) writeOutcomes.get(0)).get("status"));
        assertEquals("UNKNOWN", ((Map<?, ?>) writeOutcomes.get(1)).get("status"));
        try (var restarted = worker(1, restartPort)) {
          var restored =
              post(
                  client,
                  coordinator.uri(),
                  "/search",
                  new Protocol.QueryRequest("fox", 0, 10, 5000),
                  Protocol.DistributedResult.class);
          assertEquals("COMPLETE", restored.status());
          assertEquals(90, restored.totalHits());
        }
      }
    }
  }

  @Test
  void workerRejectsStaleGenerationAfterUpdate() throws Exception {
    try (var worker = worker(0, 0);
        var client = HttpClient.newHttpClient()) {
      var stats =
          post(
              client,
              worker.uri(),
              "/stats",
              new Protocol.StatsRequest("fox"),
              Protocol.ShardStats.class);
      post(
          client,
          worker.uri(),
          "/ingest",
          new Protocol.Batch(List.of(new Document(3, "fox")), Set.of()),
          Map.class);
      var query =
          new Protocol.ShardQuery(
              "fox", 10, stats.epoch(), stats.generation(), stats.statistics(), 1000);
      var request =
          HttpRequest.newBuilder(worker.uri().resolve("/search"))
              .timeout(Duration.ofSeconds(5))
              .header("Content-Type", "application/json")
              .POST(HttpRequest.BodyPublishers.ofByteArray(Protocol.JSON.writeValueAsBytes(query)))
              .build();
      assertEquals(409, client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode());
    }
  }

  @Test
  void invalidNetworkResponseAndSlowWorkerProduceFailedStatusWithinDeadline() throws Exception {
    try (var server = new JsonServer("127.0.0.1", 0)) {
      server.post("/stats", Protocol.StatsRequest.class, ignored -> Map.of("invalid", true));
      server.start();
      try (var coordinator =
          new Coordinator(List.of(URI.create("http://127.0.0.1:" + server.port())))) {
        assertEquals(
            "FAILED", coordinator.search(new Protocol.QueryRequest("fox", 0, 10, 1000)).status());
      }
    }
    try (var server = new JsonServer("127.0.0.1", 0)) {
      server.post(
          "/stats",
          Protocol.StatsRequest.class,
          ignored -> {
            Thread.sleep(1500);
            return Map.of();
          });
      server.start();
      try (var coordinator =
          new Coordinator(List.of(URI.create("http://127.0.0.1:" + server.port())))) {
        long start = System.nanoTime();
        assertEquals(
            "FAILED", coordinator.search(new Protocol.QueryRequest("fox", 0, 10, 200)).status());
        assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(2));
      }
    }
  }

  @Test
  void interruptedCoordinatorCancelsFanout() throws Exception {
    var entered = new CountDownLatch(1);
    var interrupted = new CountDownLatch(1);
    try (var server = new JsonServer("127.0.0.1", 0)) {
      server.post(
          "/stats",
          Protocol.StatsRequest.class,
          ignored -> {
            entered.countDown();
            Thread.sleep(2000);
            return Map.of();
          });
      server.start();
      try (var coordinator =
          new Coordinator(List.of(URI.create("http://127.0.0.1:" + server.port())))) {
        var caller = Executors.newSingleThreadExecutor();
        try {
          var task =
              caller.submit(
                  () -> {
                    try {
                      coordinator.search(new Protocol.QueryRequest("fox", 0, 10, 10000));
                    } catch (InterruptedException ex) {
                      interrupted.countDown();
                      Thread.currentThread().interrupt();
                    }
                  });
          assertTrue(entered.await(5, TimeUnit.SECONDS));
          task.cancel(true);
          assertTrue(interrupted.await(5, TimeUnit.SECONDS));
        } finally {
          caller.shutdownNow();
          assertTrue(caller.awaitTermination(5, TimeUnit.SECONDS));
        }
      }
    }
  }

  @Test
  void stalledResponseBodyDoesNotBlockCoordinatorShutdown() throws Exception {
    var release = new CountDownLatch(1);
    var entered = new CountDownLatch(1);
    var server = com.sun.net.httpserver.HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    var handlers = Executors.newCachedThreadPool();
    server.setExecutor(handlers);
    server.createContext(
        "/stats",
        exchange -> {
          try (exchange) {
            exchange.sendResponseHeaders(200, 1024);
            exchange.getResponseBody().write('{');
            exchange.getResponseBody().flush();
            entered.countDown();
            try {
              release.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
              Thread.currentThread().interrupt();
            }
          }
        });
    server.start();
    var coordinator =
        new Coordinator(List.of(URI.create("http://127.0.0.1:" + server.getAddress().getPort())));
    var callers = Executors.newSingleThreadExecutor();
    try {
      var query =
          callers.submit(
              () -> {
                try {
                  coordinator.search(new Protocol.QueryRequest("fox", 0, 10, 20000));
                } catch (InterruptedException ex) {
                  Thread.currentThread().interrupt();
                }
              });
      assertTrue(entered.await(10, TimeUnit.SECONDS), "Server must actually start a stalled body");
      query.cancel(true);
      callers.shutdownNow();
      assertTrue(callers.awaitTermination(5, TimeUnit.SECONDS));
      assertTimeoutPreemptively(Duration.ofSeconds(7), coordinator::close);
    } finally {
      release.countDown();
      server.stop(0);
      handlers.shutdownNow();
      callers.shutdownNow();
      assertTrue(handlers.awaitTermination(5, TimeUnit.SECONDS));
      coordinator.close();
    }
  }

  @Test
  void boundaryRejectsNullMissingFieldsAndInvalidQuery() throws Exception {
    try (var server = new JsonServer("127.0.0.1", 0);
        var client = HttpClient.newHttpClient()) {
      server.post(
          "/search",
          Protocol.QueryRequest.class,
          request -> {
            dev.searchforge.query.Query.parse(
                request.query(), new dev.searchforge.analyzer.Analyzer());
            return Map.of();
          });
      server.start();
      for (String body :
          List.of(
              "null",
              "{}",
              "{\"query\":\"fox\",\"offset\":0.9,\"limit\":10,\"timeoutMillis\":1000}",
              "{\"query\":\"fox\",\"offset\":0,\"limit\":10.9,\"timeoutMillis\":1000}",
              "{\"query\":\"fox\",\"offset\":0,\"limit\":10,\"timeoutMillis\":1000.9}",
              "{\"query\":\"AND fox\",\"offset\":0,\"limit\":10,\"timeoutMillis\":1000}",
              "{\"query\":\"fox\",\"query\":\"cat\",\"offset\":0,\"limit\":10,\"timeoutMillis\":1000}")) {
        var request =
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/search"))
                .timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        assertEquals(
            400, client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode());
      }
      var plain =
          HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/search"))
              .timeout(Duration.ofSeconds(5))
              .POST(HttpRequest.BodyPublishers.ofString("{}"))
              .build();
      assertEquals(415, client.send(plain, HttpResponse.BodyHandlers.discarding()).statusCode());
    }
  }

  @Test
  void fractionalDocumentIdsCannotOverwriteOrDeleteIntegerIds() throws Exception {
    try (var engine = new SearchEngine();
        var server = new JsonServer("127.0.0.1", 0);
        var client = HttpClient.newHttpClient()) {
      engine.update(List.of(new Document(1, "original")), Set.of());
      server.post(
          "/ingest",
          Protocol.Batch.class,
          batch -> Map.of("generation", engine.update(batch.upserts(), batch.deletes())));
      server.start();
      for (String body :
          List.of(
              "{\"upserts\":[{\"id\":1.9,\"text\":\"replacement\",\"metadata\":{}}],\"deletes\":[]}",
              "{\"upserts\":[],\"deletes\":[1.9]}")) {
        var request =
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/ingest"))
                .timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        assertEquals(
            400, client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode());
        assertEquals(1, engine.snapshot().generation());
        assertEquals("original", engine.snapshot().documents().get(1L).text());
      }
      var valid =
          HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/ingest"))
              .timeout(Duration.ofSeconds(5))
              .header("Content-Type", "application/json")
              .POST(
                  HttpRequest.BodyPublishers.ofString(
                      "{\"upserts\":[{\"id\":2,\"text\":\"valid\",\"metadata\":{}}],\"deletes\":[]}"))
              .build();
      assertEquals(200, client.send(valid, HttpResponse.BodyHandlers.discarding()).statusCode());
      assertEquals("valid", engine.snapshot().documents().get(2L).text());
    }
  }

  private Child single(String name, URI leader) throws Exception {
    var args =
        new ArrayList<>(
            List.of(
                "0",
                "1",
                "0",
                directory.resolve(name).toString(),
                directory.resolve(name + ".ready").toString()));
    if (leader != null) args.add(leader.toString());
    return start(name, WorkerMain.class, args.toArray(String[]::new));
  }

  private void awaitGeneration(HttpClient client, Child follower, long n) throws Exception {
    long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
    while (System.nanoTime() < until) {
      var health = post(client, follower.uri(), "/health", Map.of(), Map.class);
      if (((Number) health.get("generation")).longValue() == n) return;
      Thread.sleep(50);
    }
    fail("Replica never reached generation " + n);
  }

  @Test
  void followerReplaysUpdatesAndDeletesButCannotAcceptWritesOrColdFailover() throws Exception {
    try (var leader = single("leader", null);
        var follower = single("follower", leader.uri());
        var client = HttpClient.newHttpClient();
        var c = new Coordinator(List.of(leader.uri()), Map.of(0, follower.uri()))) {
      var recorder = new FlightRecorder(c);
      var query = new Protocol.QueryRequest("fox", 0, 10, 5000);
      var initial =
          new Protocol.Batch(
              List.of(new Document(1, "fox"), new Document(2, "blue fox")), Set.of());
      assertEquals("COMPLETE", c.ingest(initial).get("status"));
      awaitGeneration(client, follower, 1);
      var pin = recorder.record(query);
      assertEquals("primary", pin.versions().get(0).source());
      var write =
          HttpRequest.newBuilder(follower.uri().resolve("/ingest"))
              .header("Content-Type", "application/json")
              .POST(
                  HttpRequest.BodyPublishers.ofByteArray(Protocol.JSON.writeValueAsBytes(initial)))
              .build();
      assertEquals(409, client.send(write, HttpResponse.BodyHandlers.discarding()).statusCode());
      follower.close();
      c.ingest(new Protocol.Batch(List.of(new Document(2, "fox fox fox")), Set.of(1L)));
      try (var restarted = single("follower", leader.uri());
          var warm = new Coordinator(List.of(leader.uri()), Map.of(0, restarted.uri()))) {
        awaitGeneration(client, restarted, 2);
        var fresh = new FlightRecorder(warm);
        var before = fresh.record(query);
        leader.close();
        var after = fresh.record(query);
        assertEquals("replica", after.versions().get(0).source());
        assertEquals(before.result(), after.result());
        assertEquals(1, after.result().totalHits());
        assertEquals(
            2, recorder.page(new FlightRecorder.Page(pin.token(), 0, 10)).result().totalHits());
        try (var cold = new Coordinator(List.of(leader.uri()), Map.of(0, restarted.uri()))) {
          assertEquals("FAILED", cold.search(query).status());
        }
      }
    }
  }

  @Test
  void staleReplicaIsExcludedUntilCaughtUp() throws Exception {
    try (var leader = single("primary", null);
        var other = single("other", null);
        var follower = single("behind", other.uri());
        var client = HttpClient.newHttpClient();
        var c = new Coordinator(List.of(leader.uri()), Map.of(0, follower.uri()))) {
      var query = new Protocol.QueryRequest("hot", 0, 1, 5000);
      post(
          client,
          other.uri(),
          "/ingest",
          new Protocol.Batch(List.of(new Document(1, "different")), Set.of()),
          Map.class);
      awaitGeneration(client, follower, 1);
      c.ingest(new Protocol.Batch(List.of(new Document(1, "hot")), Set.of()));
      assertEquals(1, c.search(query).totalHits());
      leader.close();
      assertEquals("FAILED", c.search(query).status()); // Same counter, unrelated chain.
    }
  }

  @Test
  void concurrentPagesStayExactWhileReplayExplainsRankAndScope() throws Exception {
    try (var w0 = worker(0, 0);
        var w1 = worker(1, 0);
        var w2 = worker(2, 0);
        var c = new Coordinator(List.of(w0.uri(), w1.uri(), w2.uri()));
        var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      var recorder = new FlightRecorder(c);
      var docs = new ArrayList<Document>();
      for (long id = 1; id <= 21; id++) docs.add(new Document(id, "fox blue"));
      c.ingest(new Protocol.Batch(docs, Set.of()));
      var pin = recorder.record(new Protocol.QueryRequest("fox blue", 0, 3, 5000));
      var page = new FlightRecorder.Page(pin.token(), 3, 3);
      var expected = recorder.page(page);
      assertEquals(4, expected.result().hits().getFirst().id());
      var writer =
          pool.submit(
              () -> {
                for (int i = 1; i <= 12; i++)
                  assertEquals(
                      "COMPLETE",
                      c.ingest(
                              new Protocol.Batch(
                                  List.of(new Document(20, "fox ".repeat(i))), Set.of(1L)))
                          .get("status"));
                return true;
              });
      var readers = new ArrayList<Future<?>>();
      for (int i = 0; i < 4; i++)
        readers.add(
            pool.submit(
                () -> {
                  for (int j = 0; j < 300; j++) assertEquals(expected, recorder.page(page));
                }));
      assertTrue(writer.get(15, TimeUnit.SECONDS));
      for (var reader : readers) reader.get(5, TimeUnit.SECONDS);
      var replay = recorder.replay(new FlightRecorder.Replay(pin.token(), 30, 5000));
      var change = replay.changes().stream().filter(x -> x.id() == 20).findFirst().orElseThrow();
      assertTrue(
          change.factors().containsAll(List.of("DOCUMENT_CHANGED", "CORPUS_STATISTICS_CHANGED")));
      assertEquals(12, change.after().document().frequencies().get("fox"));
      assertEquals(change.after().hit().score(), change.after().contributions().get("fox"), 1e-12);
      w1.close();
      var partial = recorder.replay(new FlightRecorder.Replay(pin.token(), 30, 5000));
      assertEquals(List.of(1), partial.after().result().missingShards());
      assertTrue(partial.changes().stream().anyMatch(x -> x.factors().contains("SHARD_MISSING")));
      w0.close();
      w2.close();
      assertEquals(expected, recorder.page(page));
      var failed = recorder.replay(new FlightRecorder.Replay(pin.token(), 30, 5000));
      assertEquals("FAILED", failed.after().result().status());
      assertTrue(failed.changes().isEmpty());
      assertEquals("", failed.after().token());
    }
  }

  @Test
  void malformedMediaTypesAndCoercedIdsAreRejected() throws Exception {
    try (var server = new JsonServer("127.0.0.1", 0);
        var client = HttpClient.newHttpClient()) {
      server.post("/ingest", Protocol.Batch.class, ignored -> Map.of());
      server.start();
      for (String type :
          List.of(
              "application/jsonp", "application/json-evil", "application/json; charset=utf-8")) {
        var request =
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/ingest"))
                .header("Content-Type", type)
                .POST(HttpRequest.BodyPublishers.ofString("{\"upserts\":[],\"deletes\":[\"1\"]}"))
                .build();
        assertEquals(
            type.contains(";") ? 400 : 415,
            client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode());
      }
    }
  }

  private Child managed(String name, int port, String... origins) throws Exception {
    var args =
        new ArrayList<>(
            List.of(
                origins.length == 0 ? "worker" : "coordinator",
                "" + port,
                directory.resolve(name + ".ready").toString(),
                directory.resolve(name).toString(),
                "3"));
    args.addAll(List.of(origins));
    return start(name, ManagedMain.class, args.toArray(String[]::new));
  }

  private void placement(HttpClient client, Child leader, String... origins) throws Exception {
    long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
    List<?> last = List.of();
    do {
      last = post(client, leader.uri, "/topology", Map.of(), List.class);
      boolean ready = last.size() == 3;
      for (int id = 0; id < last.size(); id++) {
        var row = (Map<?, ?>) last.get(id);
        var expected = new ArrayList<String>();
        for (int copy = 0; copy < Math.min(2, origins.length); copy++)
          expected.add(origins[(id + copy) % origins.length]);
        ready &= expected.equals(row.get("owners"));
      }
      if (ready) return;
      Thread.sleep(50);
    } while (System.nanoTime() < until);
    fail("Unexpected assignment " + last);
  }

  @Test
  void managedPromotionRebalancesAndFencesDegradedWrites() throws Exception {
    try (var a = managed("a", 0);
        var b = managed("b", 0);
        var c = managed("c", 0);
        var client = HttpClient.newHttpClient()) {
      String aa = a.uri.toString(), bb = b.uri.toString(), cc = c.uri.toString();
      var query = new Protocol.QueryRequest("fresh", 0, 10, 5000);
      var write = new Protocol.Batch(List.of(new Document(3, "fresh")), Set.of(1L));
      var denied =
          HttpRequest.newBuilder(a.uri.resolve("/s/0/apply"))
              .POST(HttpRequest.BodyPublishers.ofString("{}"))
              .build();
      assertEquals(403, client.send(denied, HttpResponse.BodyHandlers.discarding()).statusCode());
      try (var leader = managed("leader", 0, aa, bb, cc)) {
        placement(client, leader, aa, bb, cc);
        assertEquals(
            "COMPLETE",
            post(
                    client,
                    leader.uri,
                    "/ingest",
                    new Protocol.Batch(
                        List.of(
                            new Document(1, "old"), new Document(2, "old"), new Document(3, "old")),
                        Set.of()),
                    Map.class)
                .get("status"));
        a.process.destroyForcibly().waitFor();
        placement(client, leader, bb, cc);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
          var writes = new ArrayList<Future<Map>>();
          for (long id : List.of(6L, 9L, 12L)) {
            writes.add(
                pool.submit(
                    () ->
                        post(
                            client,
                            leader.uri,
                            "/ingest",
                            new Protocol.Batch(List.of(new Document(id, "concurrent")), Set.of()),
                            Map.class)));
          }
          for (var task : writes) assertEquals("COMPLETE", task.get().get("status"));
        }

        assertEquals(
            "COMPLETE", post(client, leader.uri, "/ingest", write, Map.class).get("status"));
        assertEquals(
            1,
            post(client, leader.uri, "/search", query, Protocol.DistributedResult.class)
                .totalHits());
        leader.process.destroyForcibly().waitFor();
      }
      try (var leader = managed("leader", 0, aa, bb, cc);
          var returning = managed("a", a.uri.getPort())) {
        placement(client, leader, aa, bb, cc);
        b.process.destroyForcibly().waitFor();
        c.process.destroyForcibly().waitFor();
        placement(client, leader, aa);
        var result = post(client, leader.uri, "/search", query, Protocol.DistributedResult.class);
        assertEquals("COMPLETE", result.status());
        assertEquals(1, result.totalHits());
        assertEquals(5L, result.generations().get(0));
        var after =
            post(
                client,
                leader.uri,
                "/search",
                new Protocol.QueryRequest("concurrent", 0, 10, 5000),
                Protocol.DistributedResult.class);
        assertEquals(3, after.totalHits());
        assertEquals("FAILED", post(client, leader.uri, "/ingest", write, Map.class).get("status"));
        returning.process.destroyForcibly().waitFor();
        placement(client, leader);
        assertEquals(
            "FAILED",
            post(client, leader.uri, "/search", query, Protocol.DistributedResult.class).status());
      }
    }
  }

  @Test
  void hybridUsesGlobalRanksAndTracksCoverageAcrossRealWorkers() throws Exception {
    try (var a = worker(0, 0);
        var b = worker(1, 0);
        var c = worker(2, 0);
        var coordinator =
            start(
                "hybrid",
                CoordinatorMain.class,
                "0",
                directory.resolve("hybrid.ready").toString(),
                a.uri.toString(),
                b.uri.toString(),
                c.uri.toString());
        var client = HttpClient.newHttpClient()) {
      var docs =
          List.of(
              new Document(1, "fox", Map.of("sfx.vector", "0,1")),
              new Document(2, "vulpine", Map.of("sfx.vector", "1,0")),
              new Document(3, "fox", Map.of("sfx.vector", "0.8,0.2")));
      post(client, coordinator.uri, "/ingest", new Protocol.Batch(docs, Set.of()), Map.class);
      var req = new Hybrid.Request("fox", List.of(1.0, 0.0), 0.8, 3, 0, 3, 5000);
      var report = post(client, coordinator.uri, "/hybrid", req, Protocol.HybridResult.class);
      assertEquals("COMPLETE", report.status());
      assertEquals(3, report.versions().size());
      var hits = report.page().hits();
      assertEquals(List.of(3L, 1L, 2L), hits.stream().map(Hybrid.Hit::id).toList());
      assertEquals(1, hits.get(2).vectorRank());
      assertEquals(0, hits.get(2).bm25Rank());
      assertEquals(1, hits.get(1).bm25Rank());
      assertEquals(2, hits.getFirst().vectorRank());
      var page = new Hybrid.Request("fox", List.of(1.0, 0.0), 0.8, 3, 1, 2, 5000);
      assertEquals(
          hits.subList(1, 3),
          post(client, coordinator.uri, "/hybrid", page, Protocol.HybridResult.class)
              .page()
              .hits());
      c.process.destroyForcibly().waitFor();
      var partial = post(client, coordinator.uri, "/hybrid", req, Protocol.HybridResult.class);
      assertEquals("PARTIAL", partial.status());
      assertEquals(List.of(2), partial.missingShards());
      assertEquals(2, partial.page().candidates());
    }
  }

  @Test
  void serverSerializationFailureIsNotReportedAsBadClientInput() throws Exception {
    try (var server = new JsonServer("127.0.0.1", 0);
        var client = HttpClient.newHttpClient()) {
      server.post("/test", Map.class, ignored -> new Object());
      server.start();
      var request =
          HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/test"))
              .header("Content-Type", "application/json")
              .POST(HttpRequest.BodyPublishers.ofString("{}"))
              .build();
      var response = client.send(request, HttpResponse.BodyHandlers.ofString());
      assertEquals(500, response.statusCode());
      assertTrue(response.body().contains("Response serialization failed"));
    }
  }
}
