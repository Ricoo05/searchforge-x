package dev.searchforge.distributed;

import dev.searchforge.analyzer.Analyzer;
import dev.searchforge.node.*;
import dev.searchforge.storage.GenerationStore;
import java.net.URI;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CountDownLatch;

/** Trusted-network cluster with one durable write authority and replaceable serving nodes. */
public final class ManagedMain {
  public static void main(String[] args) throws Exception {
    if (args.length < 5)
      throw new IllegalArgumentException(
          "ManagedMain worker|coordinator port readyFile root partitions [workerOrigins...]");
    String key = System.getenv().getOrDefault("SEARCHFORGE_CLUSTER_KEY", "");
    if (!key.matches("[!-~]{16,256}"))
      throw new IllegalArgumentException(
          "Set SEARCHFORGE_CLUSTER_KEY to 16..256 printable non-space ASCII characters");
    int port = Integer.parseInt(args[1]), count = Integer.parseInt(args[4]);
    if (count < 1 || count > 16)
      throw new IllegalArgumentException("Choose 1..16 logical partitions");
    Path ready = Path.of(args[2]), root = Path.of(args[3]);
    if (args[0].equals("coordinator")) {
      var nodes = Arrays.stream(args).skip(5).map(URI::create).toList();
      try (var managed = new ManagedCluster(root, count, nodes, key)) {
        CoordinatorMain.serve(port, ready, new Coordinator(managed), count, managed);
      }
      return;
    }
    if (!args[0].equals("worker") || args.length != 5)
      throw new IllegalArgumentException("Invalid worker options");
    var server =
        new JsonServer(System.getenv().getOrDefault("SEARCHFORGE_BIND", "127.0.0.1"), port);
    var queries = new QueryExecutor(4, 32);
    var engines = new ArrayList<SearchEngine>();
    var states = new ArrayList<Shard>();
    var analyzer = new Analyzer();
    String process = UUID.randomUUID().toString();
    for (int i = 0; i < count; i++) {
      var store = new GenerationStore(root.resolve("s" + i));
      store.bindPartition("worker", i, count);
      var engine = new SearchEngine(analyzer, store);
      engines.add(engine);
      var state = new Shard(i, count, analyzer, engine, store);
      states.add(state);
      String prefix = "/s/" + i;
      WorkerMain.registerReader(
          server, prefix + "/primary", i, state, false, queries, () -> "primary");
      WorkerMain.registerReader(
          server, prefix + "/copy", i, state, true, queries, () -> "synchronized");
      server.postInternal(
          prefix + "/apply",
          GenerationStore.Change.class,
          change -> {
            state.replicate(change);
            return state.position();
          },
          key);
    }
    server.postInternal(
        "/inventory",
        Map.class,
        ignored ->
            new ManagedCluster.Inventory(process, states.stream().map(Shard::position).toList()),
        key);
    Runtime.getRuntime()
        .addShutdownHook(
            new Thread(
                () -> {
                  server.close();
                  queries.close();
                  for (var engine : engines)
                    try {
                      engine.close();
                    } catch (java.io.IOException ex) {
                      System.err.println("close_failed");
                    }
                }));
    server.start();
    Files.writeString(ready, Integer.toString(server.port()));
    new CountDownLatch(1).await();
  }
}
