package dev.searchforge.distributed;

import static dev.searchforge.distributed.Protocol.*;

import dev.searchforge.analyzer.Analyzer;
import dev.searchforge.index.IndexSnapshot;
import dev.searchforge.storage.GenerationStore;
import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/**
 * A single durable sequencer and movable, replicated serving shards. Only the sequencer accepts
 * writes. Workers apply exact successor records and cannot generate a competing log.
 */
final class ManagedCluster implements AutoCloseable {
  record Inventory(String process, List<Position> positions) {}

  record Route(Position head, List<URI> owners) {
    URI endpoint(boolean replica) {
      int rank = replica ? 1 : 0;
      return owners.size() <= rank
          ? null
          : owners.get(rank).resolve("/s/" + head.shard() + "/" + (replica ? "copy/" : "primary/"));
    }

    boolean matches(ShardStats value) {
      return value != null
          && value.generation() == head.generation()
          && value.revision().equals(head.revision());
    }
  }

  private final List<URI> nodes;
  private final String key;
  private final Analyzer analyzer = new Analyzer();
  private final List<GenerationStore> logs = new ArrayList<>();
  private final List<Position> heads = new ArrayList<>();
  private final HttpClient client =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build();
  private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
  private volatile List<Route> layout;
  private volatile boolean fenced;
  private final int count;

  ManagedCluster(Path root, int count, List<URI> nodes, String key) throws IOException {
    if (nodes.size() < 2 || nodes.size() > 16 || new HashSet<>(nodes).size() != nodes.size())
      throw new IllegalArgumentException("Configure 2..16 distinct worker origins");
    for (var node : nodes)
      if (!Set.of("http", "https").contains(node.getScheme())
          || node.getHost() == null
          || node.getRawUserInfo() != null
          || !Set.of("", "/").contains(node.getPath())
          || node.getQuery() != null
          || node.getFragment() != null)
        throw new IllegalArgumentException("Expected a worker origin");
    this.nodes = List.copyOf(nodes);
    this.count = count;
    this.key = key;
    try {
      for (int i = 0; i < count; i++) {
        var log = new GenerationStore(root.resolve("s" + i));
        logs.add(log);
        log.bindPartition("coordinator", i, count);
        long generation = log.recover(analyzer).generation();
        heads.add(new Position(i, count, generation, log.revision()));
      }
      layout = heads.stream().map(p -> new Route(p, List.of())).toList();
      timer.scheduleWithFixedDelay(this::refresh, 0, 500, TimeUnit.MILLISECONDS);
    } catch (IOException | RuntimeException failure) {
      close();
      throw failure;
    }
  }

  List<Route> routes() {
    if (fenced) throw new IllegalStateException("Uncertain log. Reopen coordinator");
    return layout;
  }

  List<URI> initialEndpoints() {
    return heads.stream()
        .map(p -> nodes.getFirst().resolve("/s/" + p.shard() + "/primary/"))
        .toList();
  }

  private <T> T send(URI node, String path, Object body, Class<T> type)
      throws IOException, InterruptedException {
    var request =
        HttpRequest.newBuilder(node.resolve(path))
            .timeout(Duration.ofSeconds(2))
            .header("Content-Type", "application/json")
            .header("X-SearchForge-Key", key)
            .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(body)))
            .build();
    var response = client.send(request, ignored -> new Coordinator.LimitedBody());
    if (response.statusCode() != 200) throw new IOException("Worker unavailable");
    return Objects.requireNonNull(JSON.readValue(response.body(), type));
  }

  private Map<URI, Inventory> probe() throws InterruptedException {
    var active = new LinkedHashMap<URI, Inventory>();
    var identities = new HashSet<String>();
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      var calls = new LinkedHashMap<URI, Future<Inventory>>();
      for (var node : nodes)
        calls.put(node, pool.submit(() -> send(node, "/inventory", Map.of(), Inventory.class)));
      for (var entry : calls.entrySet()) {
        try {
          var inventory = entry.getValue().get();
          if (inventory.positions.size() != count || !identities.add(inventory.process)) continue;
          active.put(entry.getKey(), inventory);
        } catch (ExecutionException ignored) {
          /* Unreachable workers are never counted. */
        }
      }
    }
    return active;
  }

  // Bound backfill per poll. Keep the old in-sync owners serving until replacements catch up.
  private boolean catchUp(int shard, URI target, Position cursor) throws InterruptedException {
    var head = heads.get(shard);
    try {
      if (cursor.shard() != shard || cursor.shards() != count) return false;
      for (int n = 0; n < 16 && cursor.generation() < head.generation(); n++) {
        var change =
            logs.get(shard).next(cursor.generation(), cursor.revision(), analyzer).orElseThrow();
        cursor = send(target, "/s/" + shard + "/apply", change, Position.class);
        if (!cursor.equals(new Position(shard, count, change.generation(), change.revision())))
          return false;
      }
      return cursor.equals(head);
    } catch (IOException | RuntimeException ex) {
      return false;
    }
  }

  private synchronized void refresh() {
    if (fenced) return;
    try {
      var live = probe();
      var order = new ArrayList<>(live.keySet());
      var next = new ArrayList<Route>();
      for (int id = 0; id < count; id++) {
        var owners = new ArrayList<URI>();
        // Rotate preferred pairs to balance primaries and secondaries independently.
        for (int j = 0; j < order.size() && owners.size() < 2; j++) {
          URI node = order.get((id + j) % order.size());
          var position = live.get(node).positions.get(id);
          // A divergent preferred copy must not strand a healthy, lagging spare.
          if (position != null && catchUp(id, node, position)) owners.add(node);
        }
        next.add(new Route(heads.get(id), List.copyOf(owners)));
      }
      layout = List.copyOf(next);
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
    } catch (RuntimeException ex) {
      System.err.println("placement_refresh_failed " + ex.getClass().getSimpleName());
    }
  }

  synchronized Map<String, Object> ingest(Batch batch) throws InterruptedException {
    var current = routes();
    var results = new ArrayList<Map<String, Object>>();
    int accepted = 0;
    for (int i = 0; i < count; i++) {
      int id = i;
      var docs = batch.upserts().stream().filter(d -> d.id() % count == id).toList();
      var deletes = new HashSet<Long>();
      for (long d : batch.deletes()) if (d % count == id) deletes.add(d);
      if (docs.isEmpty() && deletes.isEmpty()) continue;
      var route = current.get(id);
      if (route.owners.size() < 2 || !route.head.equals(heads.get(id))) {
        results.add(Map.of("shard", id, "status", "UNAVAILABLE"));
        continue;
      }
      var prior = route.head;
      long generation = Math.incrementExact(prior.generation());
      var log = logs.get(id);
      try {
        log.append(new IndexSnapshot(docs, analyzer, generation), deletes, Optional.empty());
      } catch (IOException ex) {
        fenced = true;
        throw new UncheckedIOException("Reopen coordinator before serving", ex);
      }
      var head = new Position(id, count, generation, log.revision());
      heads.set(id, head);
      var applied = new ArrayList<URI>();
      try {
        for (var owner : route.owners) if (catchUp(id, owner, prior)) applied.add(owner);
      } finally {
        var changed = new ArrayList<>(layout);
        changed.set(id, new Route(head, List.copyOf(applied)));
        layout = List.copyOf(changed);
      }
      if (applied.size() == 2) accepted++;
      results.add(
          Map.of(
              "shard",
              id,
              "status",
              applied.size() == 2 ? "ACKNOWLEDGED" : "UNKNOWN",
              "generation",
              generation,
              "copies",
              applied.size()));
    }
    return Map.of(
        "status",
        accepted == results.size() ? "COMPLETE" : accepted == 0 ? "FAILED" : "PARTIAL",
        "shards",
        results);
  }

  public void close() throws IOException {
    timer.shutdownNow();
    client.shutdownNow();
    synchronized (this) {
      fenced = true;
      for (var log : logs) log.close();
    }
  }
}
