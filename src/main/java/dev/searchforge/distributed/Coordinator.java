package dev.searchforge.distributed;

import dev.searchforge.node.QueryExecutor;
import dev.searchforge.query.Hybrid;
import dev.searchforge.query.Search;
import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/** Two-phase fanout; all scoring uses the same statistics and checked generation vector. */
public final class Coordinator implements AutoCloseable {
  private final List<URI> workers;
  private final Map<Integer, URI> replicas;

  private record Watermark(long generation, String revision) {}

  private final ConcurrentMap<Integer, Watermark> known = new ConcurrentHashMap<>();

  private void observe(int shard, long generation, String revision) {
    known.compute(
        shard,
        (id, previous) ->
            previous == null || previous.generation() < generation
                ? new Watermark(generation, revision)
                : previous);
  }

  private final HttpClient client =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
  private final QueryExecutor fanout;
  private final Semaphore admission = new Semaphore(8);

  public Coordinator(List<URI> workers) {
    this(workers, Map.of());
  }

  public Coordinator(List<URI> workers, Map<Integer, URI> replicas) {
    this(workers, replicas, null);
  }

  private final ManagedCluster managed;

  Coordinator(ManagedCluster cluster) {
    this(cluster.initialEndpoints(), Map.of(), cluster);
  }

  private record Endpoints(
      List<URI> primaries, Map<Integer, URI> backups, List<ManagedCluster.Route> routes) {}

  private Endpoints endpoints() {
    if (managed == null) return new Endpoints(workers, replicas, List.of());
    var routes = managed.routes();
    var backups = new TreeMap<Integer, URI>();
    for (var route : routes)
      if (route.endpoint(true) != null) backups.put(route.head().shard(), route.endpoint(true));
    return new Endpoints(routes.stream().map(r -> r.endpoint(false)).toList(), backups, routes);
  }

  private Coordinator(List<URI> workers, Map<Integer, URI> replicas, ManagedCluster managed) {
    this.managed = managed;
    this.replicas = Map.copyOf(replicas);
    var all = new HashSet<>(workers);
    replicas.forEach(
        (id, url) -> {
          if (id < 0 || id >= workers.size() || !all.add(url))
            throw new IllegalArgumentException("Invalid replica");
        });
    if (workers.isEmpty() || workers.size() > 64 || new HashSet<>(workers).size() != workers.size())
      throw new IllegalArgumentException("Require 1..64 unique worker URLs in shard order");
    for (var uri : all)
      if (!Set.of("http", "https").contains(uri.getScheme()) || uri.getHost() == null)
        throw new IllegalArgumentException("Invalid worker URL");
    this.workers = List.copyOf(workers);
    fanout = new QueryExecutor(Math.min(16, all.size() * 2), 512);
  }

  public Protocol.DistributedResult search(Protocol.QueryRequest request)
      throws InterruptedException {
    return execute(request, false).result();
  }

  /** Both candidate lists must refer to exactly the same shard versions. */
  public Protocol.HybridResult hybrid(Hybrid.Request request) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(request.timeoutMillis());
    var lexical =
        execute(
            new Protocol.QueryRequest(request.query(), 0, request.depth(), request.timeoutMillis()),
            false);
    var base = lexical.result();
    var missing = new TreeSet<>(base.missingShards());
    if (base.status().equals("FAILED")) return hybridFailure(request, missing);
    if (!admission.tryAcquire()) throw new RejectedExecutionException("Coordinator overloaded");
    var tasks = new TreeMap<Integer, CompletableFuture<Protocol.Ranked>>();
    try {
      var placement = endpoints();
      if (request.vectorWeight() > 0)
        for (var entry : lexical.versions().entrySet()) {
          int id = entry.getKey();
          var version = entry.getValue();
          boolean copy = version.source().equals("replica");
          URI target = copy ? placement.backups.get(id) : placement.primaries.get(id);
          int remaining =
              (int) Math.max(1, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
          tasks.put(
              id,
              call(
                  target,
                  "/vector",
                  new Protocol.VectorQuery(
                      request, version.generation(), version.revision(), remaining),
                  Protocol.Ranked.class,
                  deadline));
        }
      var vectors = new ArrayList<Search.Hit>();
      var seen = new HashSet<Long>();
      for (var entry : tasks.entrySet()) {
        int id = entry.getKey();
        var version = lexical.versions().get(id);
        try {
          var reply = entry.getValue().get();
          var result = reply.result();
          if (reply.shard() != id
              || reply.shards() != workers.size()
              || reply.replica() != version.source().equals("replica")
              || !version.revision().equals(reply.revision())
              || result.generation() != version.generation()
              || result.totalHits() < 0
              || result.totalHits() > lexical.statistics().documents()
              || result.hits().size() != Math.min(request.depth(), result.totalHits()))
            throw new IOException("Invalid vector response");
          Search.Hit prior = null;
          for (var hit : result.hits()) {
            if (hit.id() <= 0
                || hit.id() % workers.size() != id
                || !seen.add(hit.id())
                || hit.document() == null
                || hit.document().id() != hit.id()
                || !Double.isFinite(hit.score())
                || Math.abs(hit.score()) > 1
                || (prior != null && Search.BEST_FIRST.compare(prior, hit) > 0))
              throw new IOException("Invalid vector hit");
            prior = hit;
            vectors.add(hit);
          }
        } catch (ExecutionException | CancellationException | IOException failure) {
          missing.add(id);
          return hybridFailure(request, missing);
        }
      }
      vectors.sort(Search.BEST_FIRST);
      var page = Hybrid.fuse(request, base.hits(), vectors);
      if (System.nanoTime() > deadline) return hybridFailure(request, missing);
      return new Protocol.HybridResult(
          base.status(), base.missingShards(), lexical.versions(), request.depth(), page);
    } finally {
      tasks.values().forEach(task -> task.cancel(true));
      admission.release();
    }
  }

  private static Protocol.HybridResult hybridFailure(Hybrid.Request request, Set<Integer> missing) {
    return new Protocol.HybridResult(
        "FAILED", List.copyOf(missing), Map.of(), request.depth(), new Hybrid.Page(0, List.of()));
  }

  FlightRecorder.Frame capture(Protocol.QueryRequest request) throws InterruptedException {
    return execute(request, true);
  }

  private FlightRecorder.Frame execute(Protocol.QueryRequest request, boolean explain)
      throws InterruptedException {
    var analyzer = new dev.searchforge.analyzer.Analyzer();
    var parsed = dev.searchforge.query.Query.parse(request.query(), analyzer);
    var expectedTerms =
        Search.statistics(new dev.searchforge.index.IndexSnapshot(List.of(), analyzer, 0), parsed)
            .documentFrequencies()
            .keySet();
    if (!admission.tryAcquire()) throw new RejectedExecutionException("Coordinator overloaded");
    try {
      long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(request.timeoutMillis());
      var placement = endpoints();
      var workers = placement.primaries();
      var replicas = placement.backups();
      var floor = Map.copyOf(known);
      var statsTasks = new ArrayList<CompletableFuture<Protocol.ShardStats>>();
      // Reserve approximately half the request budget for scoring after statistics.
      long statsDeadline =
          System.nanoTime()
              + TimeUnit.MILLISECONDS.toNanos(Math.max(1, request.timeoutMillis() / 2));
      for (URI worker : workers)
        statsTasks.add(
            call(
                worker,
                "/stats",
                new Protocol.StatsRequest(request.query()),
                Protocol.ShardStats.class,
                statsDeadline));
      var backups = new TreeMap<Integer, CompletableFuture<Protocol.ShardStats>>();
      replicas.forEach(
          (id, uri) ->
              backups.put(
                  id,
                  call(
                      uri,
                      "/stats",
                      new Protocol.StatsRequest(request.query()),
                      Protocol.ShardStats.class,
                      statsDeadline)));
      var stats = new TreeMap<Integer, Protocol.ShardStats>();
      var missing = new TreeSet<Integer>();
      try {
        for (int shard = 0; shard < workers.size(); shard++) {
          var value = validStats(statsTasks.get(shard), shard, false, expectedTerms);
          if (managed != null && !placement.routes.get(shard).matches(value)) value = null;
          var minimum = floor.get(shard);
          if (value != null
              && minimum != null
              && (value.generation() < minimum.generation()
                  || (value.generation() == minimum.generation()
                      && !value.revision().equals(minimum.revision())))) value = null;
          if (value != null) observe(shard, value.generation(), value.revision());
          else if (backups.containsKey(shard)) {
            value = validStats(backups.get(shard), shard, true, expectedTerms);
            if (value != null
                && (managed == null
                    ? !new Watermark(value.generation(), value.revision()).equals(known.get(shard))
                    : !placement.routes.get(shard).matches(value))) value = null;
          }
          if (value == null) missing.add(shard);
          else stats.put(shard, value);
        }
      } finally {
        statsTasks.forEach(task -> task.cancel(true));
        backups.values().forEach(task -> task.cancel(true));
      }
      if (stats.isEmpty() || System.nanoTime() >= deadline) return failed(missing);
      long documents = 0, length = 0;
      var dfs = new TreeMap<String, Long>();
      for (var shard : stats.values()) {
        documents = Math.addExact(documents, shard.statistics().documents());
        length = Math.addExact(length, shard.statistics().totalLength());
        shard
            .statistics()
            .documentFrequencies()
            .forEach((term, df) -> dfs.merge(term, df, Math::addExact));
      }
      var global = new Search.Statistics(documents, length, dfs);
      var searches = new TreeMap<Integer, CompletableFuture<Protocol.Ranked>>();
      String path = explain ? "/explain" : "/rank";
      var requests = new TreeMap<Integer, Protocol.ShardQuery>();
      var versions = new TreeMap<Integer, FlightRecorder.Version>();
      var evidence = new TreeMap<Long, Protocol.Evidence>();
      for (var entry : stats.entrySet()) {
        int id = entry.getKey();
        var shard = entry.getValue();
        int remaining =
            (int) Math.max(1, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
        var query =
            new Protocol.ShardQuery(
                request.query(),
                request.offset() + request.limit(),
                shard.revision(),
                shard.generation(),
                global,
                remaining);
        requests.put(id, query);
        var uri = shard.replica() ? replicas.get(id) : workers.get(id);
        searches.put(id, call(uri, path, query, Protocol.Ranked.class, deadline));
      }
      var hits = new ArrayList<Search.Hit>();
      var seen = new HashSet<Long>();
      var generations = new TreeMap<Integer, Long>();
      long total = 0;
      try {
        for (var entry : searches.entrySet()) {
          int shardId = entry.getKey();
          var expected = stats.get(shardId);
          try {
            boolean replica = expected.replica();
            Protocol.Ranked value;
            try {
              value = entry.getValue().get();
            } catch (ExecutionException primaryFailure) {
              if (replica || !replicas.containsKey(shardId)) throw primaryFailure;
              // The fallback must still serve exactly the revision that supplied the statistics.
              replica = true;
              var retry =
                  call(
                      replicas.get(shardId),
                      path,
                      requests.get(shardId),
                      Protocol.Ranked.class,
                      deadline);
              try {
                value = retry.get();
              } finally {
                retry.cancel(true);
              }
            }
            versions.put(
                shardId,
                new FlightRecorder.Version(
                    expected.generation(),
                    expected.revision(),
                    value.visibleSinceMillis(),
                    replica ? "replica" : "primary"));
            if (value.shard() != shardId
                || value.shards() != workers.size()
                || value.replica() != replica
                || !expected.revision().equals(value.revision())
                || value.result() == null
                || value.result().generation() != expected.generation())
              throw new IOException("Shard generation changed");
            var result = value.result();
            if (result.totalHits() < 0
                || result.totalHits() > expected.statistics().documents()
                || result.hits().size()
                    != Math.min(result.totalHits(), request.offset() + request.limit()))
              throw new IOException("Invalid result cardinality");
            Search.Hit prior = null;
            for (var hit : result.hits()) {
              if (hit.id() <= 0
                  || hit.id() % workers.size() != shardId
                  || !seen.add(hit.id())
                  || !Double.isFinite(hit.score())
                  || hit.score() < 0
                  || hit.document() == null
                  || hit.document().id() != hit.id()
                  || (prior != null && Search.BEST_FIRST.compare(prior, hit) > 0))
                throw new IOException("Invalid shard hit");
              if (explain) {
                var detail = value.evidence().get(hit.id());
                if (detail == null
                    || detail.length() < 1
                    || !global
                        .documentFrequencies()
                        .keySet()
                        .containsAll(detail.frequencies().keySet()))
                  throw new IOException("Missing evidence");
                evidence.put(hit.id(), detail);
              }
              hits.add(hit);
              prior = hit;
            }
            total += result.totalHits();
            generations.put(shardId, expected.generation());
          } catch (ExecutionException | CancellationException | IOException ex) {
            missing.add(shardId);
            // A failed scoring phase invalidates this attempt; no mixed generations are returned.
            return failed(missing);
          }
        }
      } finally {
        searches.values().forEach(task -> task.cancel(true));
      }
      if (System.nanoTime() > deadline) return failed(missing);
      hits.sort(Search.BEST_FIRST);
      int from = Math.min(request.offset(), hits.size()),
          to = Math.min(request.offset() + request.limit(), hits.size());
      var result =
          new Protocol.DistributedResult(
              missing.isEmpty() ? "COMPLETE" : "PARTIAL",
              missing.isEmpty() ? "all_shards" : "available_shards",
              List.copyOf(missing),
              Map.copyOf(generations),
              total,
              List.copyOf(hits.subList(from, to)));
      evidence
          .keySet()
          .retainAll(
              result.hits().stream()
                  .map(Search.Hit::id)
                  .collect(java.util.stream.Collectors.toSet()));
      return new FlightRecorder.Frame(
          request.query(), result, Map.copyOf(versions), global, Map.copyOf(evidence));
    } finally {
      admission.release();
    }
  }

  private Protocol.ShardStats validStats(
      CompletableFuture<Protocol.ShardStats> task,
      int id,
      boolean replica,
      Set<String> expectedTerms)
      throws InterruptedException {
    try {
      var value = task.get();
      if (value.shard() != id
          || value.shards() != workers.size()
          || value.generation() < 0
          || value.replica() != replica
          || !value.revision().matches("[a-f0-9]{64}")
          || value.epoch().isBlank()
          || value.statistics().documents() > Integer.MAX_VALUE
          || value.statistics().totalLength() > value.statistics().documents() * 1_000_000L
          || !value.statistics().documentFrequencies().keySet().equals(expectedTerms)) return null;
      return value;
    } catch (ExecutionException | CancellationException ex) {
      return null;
    }
  }

  private FlightRecorder.Frame failed(Set<Integer> missing) {
    return FlightRecorder.Frame.failed(
        new Protocol.DistributedResult(
            "FAILED", "none", List.copyOf(missing), Map.of(), 0, List.of()));
  }

  public List<Map<String, Object>> diagnostics() throws InterruptedException {
    if (!admission.tryAcquire()) throw new RejectedExecutionException("Coordinator overloaded");
    try {
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
      var placement = endpoints();
      var workers = placement.primaries();
      var replicas = placement.backups();
      var tasks =
          workers.stream()
              .map(worker -> call(worker, "/health", Map.of(), Map.class, deadline))
              .toList();
      var followers = new TreeMap<Integer, CompletableFuture<Map>>();
      replicas.forEach(
          (id, uri) -> followers.put(id, call(uri, "/health", Map.of(), Map.class, deadline)));
      var output = new ArrayList<Map<String, Object>>();
      try {
        for (int shard = 0; shard < tasks.size(); shard++) {
          var row = new TreeMap<String, Object>();
          row.put("shard", shard);
          if (followers.containsKey(shard)) {
            try {
              Map<?, ?> copy = followers.get(shard).get();
              if (!Integer.valueOf(shard).equals(copy.get("shard"))
                  || !(copy.get("generation") instanceof Number n)
                  || !(copy.get("revision") instanceof String revision)
                  || !(copy.get("replication") instanceof String state)
                  || state.equals("primary")) throw new IOException("Invalid follower");
              row.put(
                  "replica",
                  Map.of(
                      "generation",
                      n,
                      "state",
                      state,
                      "matchesLastObservedPrimary",
                      managed == null
                          ? new Watermark(n.longValue(), revision).equals(known.get(shard))
                          : placement.routes.get(shard).head().revision().equals(revision)));
            } catch (ExecutionException | CancellationException | IOException ex) {
              row.put("replica", Map.of("state", "unavailable"));
            }
          }
          try {
            Map<?, ?> health = tasks.get(shard).get();
            if (!Integer.valueOf(shard).equals(health.get("shard"))
                || !"ready".equals(health.get("status"))
                || (managed != null
                    && !placement
                        .routes
                        .get(shard)
                        .head()
                        .revision()
                        .equals(health.get("revision"))))
              throw new IOException("Invalid health response");

            row.put("status", "ready");
            for (String key : List.of("generation", "documents", "terms", "tokens")) {
              Object value = health.get(key);
              if (!(value instanceof Integer || value instanceof Long)
                  || ((Number) value).longValue() < 0)
                throw new IOException("Invalid health metric");
              row.put(key, value);
            }
            output.add(row);
          } catch (ExecutionException | CancellationException | IOException ex) {
            row.keySet().retainAll(Set.of("shard", "replica"));
            row.put("status", "unavailable");
            output.add(row);
          }
        }
      } finally {
        tasks.forEach(task -> task.cancel(true));
        followers.values().forEach(task -> task.cancel(true));
      }
      return List.copyOf(output);
    } finally {
      admission.release();
    }
  }

  public Map<String, Object> ingest(Protocol.Batch batch) throws InterruptedException {
    var ids = new HashSet<Long>();
    for (var doc : batch.upserts())
      if (!ids.add(doc.id()) || batch.deletes().contains(doc.id()))
        throw new IllegalArgumentException("Ambiguous batch");
    for (long id : batch.deletes())
      if (id <= 0) throw new IllegalArgumentException("Invalid deleted ID");
    if (!admission.tryAcquire()) throw new RejectedExecutionException("Coordinator overloaded");
    try {
      if (managed != null) return managed.ingest(batch);
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
      var tasks = new TreeMap<Integer, CompletableFuture<Protocol.Receipt>>();
      for (int shard = 0; shard < workers.size(); shard++) {
        final int selected = shard;
        var documents =
            batch.upserts().stream().filter(d -> d.id() % workers.size() == selected).toList();
        var deletes = new HashSet<Long>();
        for (long id : batch.deletes()) if (id % workers.size() == selected) deletes.add(id);
        if (!documents.isEmpty() || !deletes.isEmpty())
          tasks.put(
              shard,
              call(
                  workers.get(shard),
                  "/ingest",
                  new Protocol.Batch(documents, deletes),
                  Protocol.Receipt.class,
                  deadline));
      }
      var outcomes = new ArrayList<Map<String, Object>>();
      int acknowledged = 0;
      try {
        for (var entry : tasks.entrySet()) {
          try {
            var receipt = entry.getValue().get();
            long generation = receipt.generation();
            if (generation <= 0
                || receipt.shard() != entry.getKey()
                || receipt.shards() != workers.size()
                || !receipt.revision().matches("[a-f0-9]{64}"))
              throw new IOException("Invalid ingestion response");
            observe(entry.getKey(), generation, receipt.revision());
            acknowledged++;
            outcomes.add(
                Map.of(
                    "shard", entry.getKey(), "status", "ACKNOWLEDGED", "generation", generation));
          } catch (ExecutionException | CancellationException | IOException ex) {
            outcomes.add(Map.of("shard", entry.getKey(), "status", "UNKNOWN"));
          }
        }
      } finally {
        tasks.values().forEach(task -> task.cancel(true));
      }
      return Map.of(
          "status",
          acknowledged == tasks.size() ? "COMPLETE" : acknowledged == 0 ? "FAILED" : "PARTIAL",
          "shards",
          outcomes);
    } finally {
      admission.release();
    }
  }

  private <T> CompletableFuture<T> call(
      URI worker, String path, Object body, Class<T> type, long deadline) {
    if (worker == null)
      return CompletableFuture.failedFuture(new IOException("No synchronized owner"));
    long remaining = deadline - System.nanoTime();
    if (remaining <= 0) return CompletableFuture.failedFuture(new TimeoutException());
    try {
      return fanout.submit(
          () -> {
            long left = deadline - System.nanoTime();
            if (left <= 0) throw new TimeoutException();
            var request =
                HttpRequest.newBuilder(worker.resolve(managed == null ? path : path.substring(1)))
                    .timeout(Duration.ofNanos(left))
                    .header("Content-Type", "application/json")
                    .POST(
                        HttpRequest.BodyPublishers.ofByteArray(
                            Protocol.JSON.writeValueAsBytes(body)))
                    .build();
            var response = client.send(request, ignored -> new LimitedBody());
            if (response.statusCode() != 200)
              throw new IOException("Worker HTTP " + response.statusCode());
            return Objects.requireNonNull(Protocol.JSON.readValue(response.body(), type));
          },
          Duration.ofNanos(remaining));
    } catch (RejectedExecutionException ex) {
      return CompletableFuture.failedFuture(ex);
    }
  }

  static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
    private final HttpResponse.BodySubscriber<byte[]> delegate =
        HttpResponse.BodySubscribers.ofByteArray();
    private Flow.Subscription subscription;
    private long length;
    private boolean rejected;

    public CompletionStage<byte[]> getBody() {
      return delegate.getBody();
    }

    public void onSubscribe(Flow.Subscription s) {
      subscription = s;
      delegate.onSubscribe(s);
    }

    public void onNext(List<ByteBuffer> buffers) {
      if (rejected) return;
      for (var b : buffers) length += b.remaining();
      if (length > 8 * 1024 * 1024) {
        rejected = true;
        subscription.cancel();
        delegate.onError(new IOException("Worker response exceeds 8 MiB"));
      } else delegate.onNext(buffers);
    }

    public void onError(Throwable error) {
      if (!rejected) delegate.onError(error);
    }

    public void onComplete() {
      if (!rejected) delegate.onComplete();
    }
  }

  @Override
  public void close() {
    try {
      fanout.close();
    } finally {
      // HttpClient.close() may wait indefinitely for a cancelled response body.
      client.shutdownNow();
      try {
        if (!client.awaitTermination(Duration.ofSeconds(5)))
          throw new IllegalStateException("HTTP client failed to terminate");
      } catch (InterruptedException ex) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("Interrupted during HTTP client shutdown", ex);
      }
    }
  }
}
