package dev.searchforge.distributed;

import static dev.searchforge.distributed.Protocol.*;
import static org.junit.jupiter.api.Assertions.*;

import dev.searchforge.analyzer.Analyzer;
import dev.searchforge.index.Document;
import dev.searchforge.node.SearchEngine;
import dev.searchforge.query.Search;
import dev.searchforge.storage.GenerationStore;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RecorderTest {
  @TempDir Path dir;

  private static URI uri(JsonServer server) {
    return URI.create("http://127.0.0.1:" + server.port());
  }

  private static final String REV = "a".repeat(64);
  private static final QueryRequest QUERY = new QueryRequest("fox", 0, 5, 5000);

  private static void stats(JsonServer server, boolean replica) {
    server.post(
        "/stats",
        StatsRequest.class,
        r ->
            new ShardStats(
                0,
                1,
                "epoch",
                1,
                new Search.Statistics(0, 0, Map.of("fox", 0L)),
                REV,
                10,
                replica));
  }

  @Test
  void evictionExpiryAndMidQueryFailoverNeverSubstituteLatest() throws Exception {
    try (var primary = new JsonServer("127.0.0.1", 0);
        var secondary = new JsonServer("127.0.0.1", 0);
        var c = new Coordinator(List.of(uri(primary)), Map.of(0, uri(secondary)))) {
      stats(primary, false);
      stats(secondary, true);
      primary.post(
          "/explain",
          ShardQuery.class,
          q -> {
            throw new IllegalStateException("lost reader");
          });
      secondary.post(
          "/explain",
          ShardQuery.class,
          q -> new Ranked(0, 1, REV, 20, true, new Search.Result(1, 0, List.of()), Map.of()));
      primary.start();
      secondary.start();
      var clock = new AtomicLong();
      var r = new FlightRecorder(c, clock::get, Duration.ofSeconds(1), 1, 100000);
      var old = r.record(QUERY);
      assertEquals("replica", old.versions().get(0).source());
      var current = r.record(QUERY);
      assertThrows(
          IllegalStateException.class, () -> r.page(new FlightRecorder.Page(old.token(), 0, 5)));
      var page = new FlightRecorder.Page(current.token(), 0, 5);
      assertEquals(current, r.page(page));
      clock.set(1_000_000_000);
      assertThrows(IllegalStateException.class, () -> r.page(page));
      assertThrows(
          IllegalArgumentException.class,
          () -> new FlightRecorder.Page("bad", Integer.MAX_VALUE, 2));
      var tiny = new FlightRecorder(c, clock::get, Duration.ofSeconds(1), 1, 1);
      assertThrows(java.util.concurrent.RejectedExecutionException.class, () -> tiny.record(QUERY));
    }
  }

  @Test
  void corruptFollowerRecordIsRejectedBeforePublication() throws Exception {
    try (var store = new GenerationStore(dir);
        var engine = new SearchEngine(new Analyzer(), store)) {
      var change =
          new GenerationStore.Change(
              1, store.revision(), REV, List.of(new Document(1, "fox")), Set.of());
      assertThrows(IllegalArgumentException.class, () -> engine.replicate(change));
      assertEquals(0, engine.snapshot().generation());
      assertEquals(0, store.recover(new Analyzer()).generation());
    }
  }

  @Test
  void recentReaderBridgesLiveWritesAndEvictionFailsClosed() throws Exception {
    var analyzer = new Analyzer();
    try (var store = new GenerationStore(dir);
        var engine = new SearchEngine(analyzer, store)) {
      var shard = new Shard(0, 1, analyzer, engine, store);
      shard.update(new Batch(List.of(new Document(1, "fox")), Set.of()));
      var first = shard.stats(new StatsRequest("fox"), false);
      var q = new ShardQuery("fox", 1, first.revision(), 1, first.statistics(), 1000);
      for (int i = 0; i < 3; i++) shard.update(new Batch(List.of(), Set.of(1L)));
      assertEquals(1, ((Ranked) shard.rank(q, false, true, false)).result().totalHits());
      shard.update(new Batch(List.of(), Set.of()));
      assertThrows(IllegalStateException.class, () -> shard.rank(q, false, true, false));
    }
  }

  @Test
  void hybridRejectsSameGenerationWithUnrelatedVectorRevision() throws Exception {
    try (var server = new JsonServer("127.0.0.1", 0);
        var coordinator = new Coordinator(List.of(uri(server)))) {
      stats(server, false);
      var empty = new Search.Result(1, 0, List.of());
      server.post(
          "/rank", ShardQuery.class, r -> new Ranked(0, 1, REV, 10, false, empty, Map.of()));
      server.post(
          "/vector",
          VectorQuery.class,
          r -> new Ranked(0, 1, "b".repeat(64), 10, false, empty, Map.of()));
      server.start();
      var result =
          coordinator.hybrid(
              new dev.searchforge.query.Hybrid.Request("fox", List.of(), 0.5, 10, 0, 5, 5000));
      assertEquals("FAILED", result.status());
      assertEquals(List.of(0), result.missingShards());
      assertTrue(result.page().hits().isEmpty());
    }
  }
}
