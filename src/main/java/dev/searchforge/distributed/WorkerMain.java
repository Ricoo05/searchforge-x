package dev.searchforge.distributed;

import dev.searchforge.analyzer.Analyzer;
import dev.searchforge.node.*;
import dev.searchforge.storage.GenerationStore;
import java.net.URI;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

public final class WorkerMain {
  public static void main(String[] args) throws Exception {
    if (args.length != 5 && args.length != 6)
      throw new IllegalArgumentException(
          "Usage: WorkerMain shard shardCount port dataDirectory readyFile [primaryURL]");
    int shard = Integer.parseInt(args[0]), shards = Integer.parseInt(args[1]);
    if (shards < 1 || shards > 64 || shard < 0 || shard >= shards)
      throw new IllegalArgumentException("Invalid shard assignment");
    var analyzer = new Analyzer();
    var store = new GenerationStore(Path.of(args[3]));
    var engine = new SearchEngine(analyzer, store);
    if (engine.snapshot().documents().keySet().stream().anyMatch(id -> id % shards != shard)) {
      engine.close();
      throw new IllegalArgumentException("Stored documents conflict with shard assignment");
    }
    var queries = new QueryExecutor(4, 32);
    var server =
        new JsonServer(
            System.getenv().getOrDefault("SEARCHFORGE_BIND", "127.0.0.1"),
            Integer.parseInt(args[2]));
    var state = new Shard(shard, shards, analyzer, engine, store);
    var replica =
        args.length == 6
            ? new Replica(URI.create(args[5]), state::position, state::replicate)
            : null;
    registerReader(
        server,
        "",
        shard,
        state,
        replica != null,
        queries,
        () -> replica == null ? "primary" : replica.status());
    server.post(
        "/ingest",
        Protocol.Batch.class,
        request -> {
          if (replica != null) throw new IllegalStateException("Read-only");
          return state.update(request);
        });
    server.post(
        "/changes",
        Protocol.Position.class,
        request -> {
          if (replica != null || request.shard() != shard || request.shards() != shards)
            throw new IllegalStateException("Invalid leader");
          return store.next(request.generation(), request.revision(), analyzer).stream().toList();
        });
    Runtime.getRuntime()
        .addShutdownHook(
            new Thread(
                () -> {
                  server.close();
                  if (replica != null) replica.close();
                  queries.close();
                  try {
                    engine.close();
                  } catch (Exception ex) {
                    System.err.println("close_failed");
                  }
                }));
    server.start();
    Files.writeString(Path.of(args[4]), Integer.toString(server.port()));
    System.out.printf(Locale.ROOT, "worker_ready shard=%d port=%d%n", shard, server.port());
    new CountDownLatch(1).await();
  }

  static void registerReader(
      JsonServer server,
      String prefix,
      int shard,
      Shard state,
      boolean replica,
      QueryExecutor queries,
      java.util.function.Supplier<String> role) {
    server.post(
        prefix + "/stats", Protocol.StatsRequest.class, request -> state.stats(request, replica));
    server.post(
        prefix + "/vector",
        Protocol.VectorQuery.class,
        r -> run(queries, r.timeoutMillis(), () -> state.vector(r, replica)));
    for (String path : List.of("/search", "/rank", "/explain")) {
      server.post(
          prefix + path,
          Protocol.ShardQuery.class,
          request -> {
            return run(
                queries,
                request.timeoutMillis(),
                () ->
                    state.rank(request, path.equals("/search"), path.equals("/explain"), replica));
          });
    }
    server.post(
        prefix + "/health",
        Map.class,
        ignored -> {
          var view = state.current();
          var snapshot = view.index();
          return Map.of(
              "status",
              "ready",
              "revision",
              view.revision(),
              "replication",
              role.get(),
              "shard",
              shard,
              "generation",
              snapshot.generation(),
              "documents",
              snapshot.size(),
              "terms",
              snapshot.terms().size(),
              "tokens",
              snapshot.totalLength());
        });
  }

  private static Object run(QueryExecutor queries, int timeout, Callable<Object> task)
      throws Exception {
    if (timeout < 1 || timeout > 30000) throw new IllegalArgumentException("Invalid timeout");
    var future = queries.submit(task, Duration.ofMillis(timeout));
    try {
      return future.get();
    } catch (ExecutionException ex) {
      if (ex.getCause() instanceof Exception cause) throw cause;
      throw ex;
    } catch (InterruptedException ex) {
      future.cancel(true);
      Thread.currentThread().interrupt();
      throw ex;
    }
  }
}
