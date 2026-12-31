package dev.searchforge.benchmarks;

import dev.searchforge.analyzer.Analyzer;
import dev.searchforge.distributed.Protocol;
import dev.searchforge.index.*;
import dev.searchforge.node.SearchEngine;
import dev.searchforge.storage.GenerationStore;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Count logical file bytes written for exactly the same replacements under both formats. */
public final class WriteBenchmark {
  private static long bytes(Path dir) throws Exception {
    long sum = 0;
    try (var stream = Files.list(dir)) {
      for (Path file : stream.toList()) sum += Files.size(file);
    }
    return sum;
  }

  public static void main(String[] args) throws Exception {
    Path root = Files.createTempDirectory(Path.of(args[0]), "writes-");
    var analyzer = new Analyzer();
    var docs = BenchmarkMain.corpus(1000);
    var report = new TreeMap<String, Object>();
    for (String mode : List.of("full", "incremental")) {
      Path dir = root.resolve(mode);
      long logical = 0, payload, checkpoint = 0;
      try (var store = new GenerationStore(dir);
          var engine = new SearchEngine(analyzer, store)) {
        boolean full = mode.equals("full");
        if (full) store.commit(new IndexSnapshot(docs, analyzer, 1));
        else engine.update(docs, Set.of());
        long initial = bytes(dir);
        var model = new ArrayList<>(docs);
        for (int n = 0; n < 100; n++) {
          var doc = new Document(n + 1, docs.get(n).text() + " replacement" + n);
          logical += doc.text().getBytes(StandardCharsets.UTF_8).length;
          model.set(n, doc);
          if (full) store.commit(new IndexSnapshot(model, analyzer, n + 2));
          else engine.update(List.of(doc), Set.of());
        }
        payload = bytes(dir) - initial;
      }
      long start = System.nanoTime();
      try (var store = new GenerationStore(dir);
          var engine = new SearchEngine(analyzer, store)) {
        double reopen = (System.nanoTime() - start) / 1e6;
        if (engine.snapshot().generation() != 101
            || engine.search("replacement99", 0, 1).hits().getFirst().id() != 100)
          throw new AssertionError("Recovery mismatch");
        engine.compact();
        if (!mode.equals("full"))
          checkpoint =
              Files.size(dir.resolve("checkpoint-101.sfx"))
                  + Files.size(dir.resolve("commit-101.manifest"));
        report.put(
            mode,
            Map.of(
                "inputTextBytes",
                logical,
                "writtenBytes",
                payload,
                "amplification",
                (double) payload / logical,
                "checkpointBytes",
                checkpoint,
                "includingCheckpoint",
                (double) (payload + checkpoint) / logical,
                "reopenMs",
                reopen));
      }
    }
    System.out.println(Protocol.JSON.writerWithDefaultPrettyPrinter().writeValueAsString(report));
  }
}
