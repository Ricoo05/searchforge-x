package dev.searchforge.distributed;

import static dev.searchforge.distributed.Protocol.*;
import static org.junit.jupiter.api.Assertions.*;

import dev.searchforge.analyzer.Analyzer;
import dev.searchforge.index.*;
import dev.searchforge.storage.GenerationStore;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PlacementTest {
  @TempDir Path root;
  private final String key = UUID.randomUUID().toString();

  private URI start(JsonServer server, String identity, Position position) {
    var cursor = new AtomicReference<>(position);
    server.postInternal(
        "/inventory",
        Map.class,
        ignored -> new ManagedCluster.Inventory(identity, List.of(cursor.get())),
        key);
    server.postInternal(
        "/s/0/apply",
        GenerationStore.Change.class,
        change -> {
          if (!change.parent().equals(cursor.get().revision()))
            throw new IllegalArgumentException();
          var next = new Position(0, 1, change.generation(), change.revision());
          cursor.set(next);
          return next;
        },
        key);
    server.start();
    return URI.create("http://127.0.0.1:" + server.port());
  }

  @Test
  void bypassDivergentPreferredNodeAndDoNotDoubleCountAliases() throws Exception {
    var analyzer = new Analyzer();
    try (var log = new GenerationStore(root.resolve("s0"))) {
      log.bindPartition("coordinator", 0, 1);
      log.recover(analyzer);
      log.append(
          new IndexSnapshot(List.of(new Document(1, "fox")), analyzer, 1),
          Set.of(),
          Optional.empty());
    }
    try (var a = new JsonServer("127.0.0.1", 0);
        var b = new JsonServer("127.0.0.1", 0);
        var alias = new JsonServer("127.0.0.1", 0);
        var c = new JsonServer("127.0.0.1", 0)) {
      var empty = new Position(0, 1, 0, "0".repeat(64));
      var origins =
          List.of(
              start(a, "a", new Position(0, 1, 1, "a".repeat(64))),
              start(b, "b", empty),
              start(alias, "b", empty),
              start(c, "c", empty));
      try (var managed = new ManagedCluster(root, 1, origins, key)) {
        long until = System.nanoTime() + Duration.ofSeconds(12).toNanos();
        while (managed.routes().getFirst().owners().size() < 2 && System.nanoTime() < until)
          Thread.sleep(50);
        assertEquals(List.of(origins.get(1), origins.get(3)), managed.routes().getFirst().owners());
        assertEquals(
            "COMPLETE",
            managed.ingest(new Batch(List.of(new Document(2, "fox")), Set.of())).get("status"));
      }
    }
  }
}
