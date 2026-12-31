package dev.searchforge.distributed;

import java.net.URI;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CountDownLatch;

public final class CoordinatorMain {
  public static void main(String[] args) throws Exception {
    if (args.length < 3)
      throw new IllegalArgumentException(
          "Usage: CoordinatorMain port readyFile primaryUrl[,replicaUrl]...");
    var workers = new ArrayList<URI>();
    var replicas = new TreeMap<Integer, URI>();
    for (int i = 2; i < args.length; i++) {
      String[] urls = args[i].split(",", -1);
      if (urls.length > 2) throw new IllegalArgumentException("At most one replica per shard");
      workers.add(URI.create(urls[0]));
      if (urls.length == 2) replicas.put(i - 2, URI.create(urls[1]));
    }
    var coordinator = new Coordinator(workers, replicas);
    var recorder = new FlightRecorder(coordinator);
    var server =
        new JsonServer(
            System.getenv().getOrDefault("SEARCHFORGE_BIND", "127.0.0.1"),
            Integer.parseInt(args[0]));
    server.post("/record", Protocol.QueryRequest.class, recorder::record);
    server.post("/page", FlightRecorder.Page.class, recorder::page);
    server.post("/replay", FlightRecorder.Replay.class, recorder::replay);
    server.post("/search", Protocol.QueryRequest.class, coordinator::search);
    server.post("/ingest", Protocol.Batch.class, coordinator::ingest);
    server.post("/diagnostics", Map.class, ignored -> coordinator.diagnostics());
    server.post(
        "/health", Map.class, ignored -> Map.of("status", "ready", "workers", args.length - 2));
    server.serveWeb();
    Runtime.getRuntime()
        .addShutdownHook(
            new Thread(
                () -> {
                  server.close();
                  coordinator.close();
                }));
    server.start();
    Files.writeString(Path.of(args[1]), Integer.toString(server.port()));
    System.out.println("coordinator_ready port=" + server.port());
    new CountDownLatch(1).await();
  }
}
