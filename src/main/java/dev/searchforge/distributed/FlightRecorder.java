package dev.searchforge.distributed;

import static dev.searchforge.distributed.Protocol.*;

import dev.searchforge.query.Search;
import java.io.IOException;
import java.time.Duration;
import java.util.*;
import java.util.function.LongSupplier;

/** Materialized top windows. Page reads never contact a worker or silently switch versions. */
public final class FlightRecorder {
  public record Version(long generation, String revision, long visibleSinceMillis, String source) {}

  record Frame(
      String query,
      DistributedResult result,
      Map<Integer, Version> versions,
      Search.Statistics statistics,
      Map<Long, Evidence> evidence) {
    static Frame failed(DistributedResult result) {
      return new Frame("", result, Map.of(), new Search.Statistics(0, 0, Map.of()), Map.of());
    }

    DistributedResult page(int offset, int limit) {
      var hits = result.hits();
      return new DistributedResult(
          result.status(),
          result.scoringScope(),
          result.missingShards(),
          result.generations(),
          result.totalHits(),
          hits.subList(Math.min(offset, hits.size()), Math.min(offset + limit, hits.size())));
    }
  }

  public record Page(String token, int offset, int limit) {
    public Page {
      if (offset < 0 || limit < 1 || (long) offset + limit > 1000)
        throw new IllegalArgumentException("Page outside window");
    }
  }

  public record Replay(String token, int topK, int timeoutMillis) {
    public Replay {
      if (topK < 1 || topK > 100 || timeoutMillis < 1 || timeoutMillis > 30000)
        throw new IllegalArgumentException("Invalid replay limits");
    }
  }

  public record Recording(
      String token,
      long capturedAtMillis,
      long expiresAtMillis,
      String query,
      Map<Integer, Version> versions,
      Search.Statistics statistics,
      DistributedResult result) {}

  public record Detail(
      int rank, Search.Hit hit, Evidence document, Map<String, Double> contributions) {}

  public record Change(long id, int shard, Detail before, Detail after, List<String> factors) {}

  public record Comparison(
      Recording before, Recording after, List<Change> changes, int samePositions, int overlap) {}

  private record Entry(String token, long created, long wallTime, int bytes, Frame frame) {
    Recording page(int offset, int limit, long ttlMillis) {
      return new Recording(
          token,
          wallTime,
          wallTime + ttlMillis,
          frame.query,
          frame.versions,
          frame.statistics,
          frame.page(offset, limit));
    }
  }

  private final Map<String, Entry> entries = new LinkedHashMap<>();
  private final LongSupplier clock;
  private final long ttl, maxBytes;
  private final int capacity;
  private long bytes;
  private final Coordinator coordinator;

  public FlightRecorder(Coordinator coordinator) {
    this(coordinator, System::nanoTime, Duration.ofMinutes(10), 64, 32L * 1024 * 1024);
  }

  FlightRecorder(
      Coordinator coordinator,
      LongSupplier clock,
      Duration retention,
      int capacity,
      long maxBytes) {
    this.coordinator = coordinator;
    this.clock = clock;
    this.ttl = retention.toNanos();
    this.capacity = capacity;
    this.maxBytes = maxBytes;
  }

  private synchronized void prune() {
    long now = clock.getAsLong();
    var it = entries.values().iterator();
    while (it.hasNext()) {
      var entry = it.next();
      if (now - entry.created < ttl && entries.size() <= capacity && bytes <= maxBytes) break;
      bytes -= entry.bytes;
      it.remove();
    }
  }

  private synchronized Entry lookup(String token) {
    prune();
    var entry = entries.get(token);
    if (entry == null) throw new IllegalStateException("Unknown or expired recording");
    return entry;
  }

  private Entry capture(QueryRequest request) throws InterruptedException, IOException {
    var frame =
        coordinator.capture(new QueryRequest(request.query(), 0, 1000, request.timeoutMillis()));
    boolean failed = frame.result.status().equals("FAILED");
    int size = JSON.writeValueAsBytes(frame).length;
    if (size > maxBytes)
      throw new java.util.concurrent.RejectedExecutionException("Recording too large");
    synchronized (this) {
      var entry =
          new Entry(
              failed ? "" : UUID.randomUUID().toString(),
              clock.getAsLong(),
              System.currentTimeMillis(),
              size,
              frame);
      if (!failed) {
        entries.put(entry.token, entry);
        bytes += size;
        prune();
      }
      return entry;
    }
  }

  public Recording record(QueryRequest request) throws InterruptedException, IOException {
    return capture(request).page(request.offset(), request.limit(), ttl / 1_000_000);
  }

  public Recording page(Page request) {
    return lookup(request.token).page(request.offset, request.limit, ttl / 1_000_000);
  }

  public Comparison replay(Replay request) throws InterruptedException, IOException {
    var before = lookup(request.token);
    var after =
        capture(new QueryRequest(before.frame.query, 0, request.topK, request.timeoutMillis));
    var old = before.page(0, request.topK, ttl / 1_000_000);
    var live = after.page(0, request.topK, ttl / 1_000_000);
    if (live.result.status().equals("FAILED")) return new Comparison(old, live, List.of(), 0, 0);
    var left = details(before.frame, request.topK);
    var right = details(after.frame, request.topK);
    var ids = new LinkedHashSet<>(left.keySet());
    ids.addAll(right.keySet());
    var changes = new ArrayList<Change>();
    int same = 0, overlap = 0;
    for (long id : ids) {
      var a = left.get(id);
      var b = right.get(id);
      int shard = (int) (id % (old.versions.size() + old.result.missingShards().size()));
      var factors = new ArrayList<String>();
      if (!old.result.missingShards().equals(live.result.missingShards()))
        factors.add("COVERAGE_CHANGED");
      if (old.result.missingShards().contains(shard)) factors.add("SHARD_RESTORED");
      else if (live.result.missingShards().contains(shard)) factors.add("SHARD_MISSING");
      else if (a == null) factors.add("ENTERED_TOP_K");
      else if (b == null) factors.add("LEFT_TOP_K");
      else {
        overlap++;
        if (a.rank == b.rank) same++;
        if (!a.document.fingerprint().equals(b.document.fingerprint()))
          factors.add("DOCUMENT_CHANGED");
        if (a.rank != b.rank && a.hit.score() == b.hit.score()) factors.add("OTHER_HITS_MOVED");
      }
      if (!old.statistics.equals(live.statistics)) factors.add("CORPUS_STATISTICS_CHANGED");
      if (!factors.isEmpty() || !Objects.equals(a, b))
        changes.add(new Change(id, shard, a, b, List.copyOf(factors)));
    }
    return new Comparison(old, live, changes, same, overlap);
  }

  private static Map<Long, Detail> details(Frame frame, int k) {
    var output = new LinkedHashMap<Long, Detail>();
    var stats = frame.statistics;
    for (var hit : frame.result.hits()) {
      if (output.size() == k) break;
      var doc = frame.evidence.get(hit.id());
      var scores = new TreeMap<String, Double>();
      doc.frequencies()
          .forEach(
              (term, tf) ->
                  scores.put(
                      term,
                      Search.bm25(
                          tf,
                          stats.documentFrequencies().get(term),
                          stats.documents(),
                          doc.length(),
                          (double) stats.totalLength() / stats.documents())));
      output.put(hit.id(), new Detail(output.size() + 1, hit, doc, scores));
    }
    return output;
  }
}
