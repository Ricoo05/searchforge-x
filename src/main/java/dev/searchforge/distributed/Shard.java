package dev.searchforge.distributed;

import dev.searchforge.analyzer.Analyzer;
import dev.searchforge.index.*;
import dev.searchforge.node.SearchEngine;
import dev.searchforge.query.*;
import dev.searchforge.storage.*;
import java.io.*;
import java.util.*;

/** Publish the reader and its durable identity together; old readers bridge the two RPCs. */
final class Shard {
  record View(IndexSnapshot index, String revision, long visibleSinceMillis) {}

  private final int id, count;
  private final Analyzer analyzer;
  private final SearchEngine engine;
  private final GenerationStore store;
  private volatile List<View> recent;
  private final String epoch = UUID.randomUUID().toString();

  Shard(int id, int count, Analyzer analyzer, SearchEngine engine, GenerationStore store) {
    this.id = id;
    this.count = count;
    this.analyzer = analyzer;
    this.engine = engine;
    this.store = store;
    recent = List.of(new View(engine.snapshot(), store.revision(), System.currentTimeMillis()));
  }

  View current() {
    engine.snapshot(); // Fail closed after uncertain publication.
    return recent.getFirst();
  }

  Protocol.Position position() {
    View v = current();
    return new Protocol.Position(id, count, v.index.generation(), v.revision);
  }

  private void checkRouting(Protocol.Batch request) {
    for (var document : request.upserts())
      if (document.id() % count != id) throw new IllegalArgumentException("Incorrect routing");
    for (long key : request.deletes())
      if (key <= 0 || key % count != id) throw new IllegalArgumentException("Incorrect routing");
  }

  synchronized Protocol.Receipt update(Protocol.Batch request) {
    checkRouting(request);
    return publish(engine.update(request.upserts(), request.deletes()));
  }

  private Protocol.Receipt publish(long generation) {
    var history = new ArrayList<View>();
    history.add(new View(engine.snapshot(), store.revision(), System.currentTimeMillis()));
    history.addAll(recent.subList(0, Math.min(3, recent.size())));
    recent = List.copyOf(history);
    return new Protocol.Receipt(id, count, generation, history.getFirst().revision);
  }

  synchronized void replicate(GenerationStore.Change change) {
    checkRouting(new Protocol.Batch(change.upserts(), change.deletes()));
    publish(engine.replicate(change));
  }

  Protocol.ShardStats stats(Protocol.StatsRequest request, boolean replica) {
    View v = current();
    return new Protocol.ShardStats(
        id,
        count,
        epoch,
        v.index.generation(),
        Search.statistics(v.index, Query.parse(request.query(), analyzer)),
        v.revision,
        v.visibleSinceMillis,
        replica);
  }

  Object rank(Protocol.ShardQuery request, boolean legacy, boolean explain, boolean replica)
      throws IOException {
    var v = current();
    if (legacy) {
      if (!epoch.equals(request.epoch()) || request.generation() != v.index.generation())
        throw new IllegalStateException("Snapshot changed");
    } else {
      v = pinned(request.generation(), request.epoch());
    }
    var index = v.index;
    var result =
        Search.execute(
            index, Query.parse(request.query(), analyzer), 0, request.topK(), request.statistics());
    var snippets = new ArrayList<Search.Hit>();
    var evidence = new TreeMap<Long, Protocol.Evidence>();
    for (var hit : result.hits()) {
      if (Thread.currentThread().isInterrupted())
        throw new java.util.concurrent.CancellationException();
      Document doc = hit.document();
      if (explain) {
        var tf = new TreeMap<String, Integer>();
        for (String term : request.statistics().documentFrequencies().keySet()) {
          var positions = index.postings(term).get(doc.id());
          if (positions != null) tf.put(term, positions.size());
        }
        var content =
            Protocol.JSON.writeValueAsBytes(List.of(doc.text(), new TreeMap<>(doc.metadata())));
        evidence.put(
            doc.id(),
            new Protocol.Evidence(
                index.length(doc.id()),
                HexFormat.of().formatHex(SegmentCodec.digest(content)),
                tf));
      }
      snippets.add(snippet(hit));
    }
    var page = new Search.Result(index.generation(), result.totalHits(), snippets);
    return legacy
        ? new Protocol.ShardResult(id, epoch, page)
        : new Protocol.Ranked(id, count, v.revision, v.visibleSinceMillis, replica, page, evidence);
  }

  private static Search.Hit snippet(Search.Hit hit) {
    var doc = hit.document();
    String title = prefix(doc.metadata().getOrDefault("title", ""), 128);
    return new Search.Hit(
        doc.id(),
        hit.score(),
        new Document(
            doc.id(),
            prefix(doc.text(), 512),
            title.isEmpty() ? Map.of() : Map.of("title", title)));
  }

  private View pinned(long generation, String revision) {
    return recent.stream()
        .filter(v -> v.index.generation() == generation && v.revision.equals(revision))
        .findFirst()
        .orElseThrow(IllegalStateException::new);
  }

  Protocol.Ranked vector(Protocol.VectorQuery request, boolean replica) {
    current();
    var view = pinned(request.generation(), request.revision());
    var result = Hybrid.nearest(view.index, request.request());
    var snippets =
        new Search.Result(
            result.generation(),
            result.totalHits(),
            result.hits().stream().map(Shard::snippet).toList());
    return new Protocol.Ranked(
        id, count, view.revision, view.visibleSinceMillis, replica, snippets, Map.of());
  }

  private static String prefix(String text, int limit) {
    return text.substring(
        0, text.offsetByCodePoints(0, Math.min(limit, text.codePointCount(0, text.length()))));
  }
}
