package dev.searchforge.query;

import dev.searchforge.index.*;
import java.text.Normalizer;
import java.util.*;
import java.util.concurrent.CancellationException;

/** Exact cosine retrieval followed by weighted reciprocal rank fusion of two global lists. */
public final class Hybrid {
  private Hybrid() {}

  public record Request(
      String query,
      List<Double> vector,
      double vectorWeight,
      int depth,
      int offset,
      int limit,
      int timeoutMillis) {
    public Request {
      if (query == null
          || query.isBlank()
          || query.length() > 4096
          || vector == null
          || vector.size() > 1024
          || !Double.isFinite(vectorWeight)
          || vectorWeight < 0
          || vectorWeight > 1
          || depth < 1
          || depth > 1000
          || offset < 0
          || limit < 1
          || (long) offset + limit > depth
          || timeoutMillis < 1
          || timeoutMillis > 30000) throw new IllegalArgumentException("Invalid hybrid parameters");
      if (vector.stream().anyMatch(v -> v == null || !Double.isFinite(v))
          || (!vector.isEmpty() && vector.stream().allMatch(v -> v == 0)))
        throw new IllegalArgumentException("Invalid query vector");
      vector = List.copyOf(vector);
    }
  }

  public record Hit(
      long id,
      Document document,
      double score,
      int bm25Rank,
      int vectorRank,
      double bm25Score,
      double cosine) {}

  public record Page(int candidates, List<Hit> hits) {}

  // Scale first so finite extremes cannot overflow or underflow the norm.
  private static boolean normalize(double[] values) {
    double max = 0;
    for (double v : values) max = Math.max(max, Math.abs(v));
    if (max == 0 || !Double.isFinite(max)) return false;
    double norm = 0;
    for (int i = 0; i < values.length; i++) {
      values[i] /= max;
      norm += values[i] * values[i];
    }
    norm = Math.sqrt(norm);
    for (int i = 0; i < values.length; i++) values[i] /= norm;
    return true;
  }

  private static double[] supplied(Document doc, int dimensions) {
    String raw = doc.metadata().get("sfx.vector");
    if (raw == null) return null;
    var parts = raw.split(",", dimensions + 1);
    if (parts.length != dimensions) return null;
    double[] values = new double[dimensions];
    try {
      for (int i = 0; i < dimensions; i++) values[i] = Double.parseDouble(parts[i]);
    } catch (NumberFormatException invalid) {
      return null;
    }
    return values;
  }

  /** Offline spelling similarity. Signed trigram hashing mitigates collision bias. */
  private static double[] grams(String text) {
    double[] bins = new double[2048];
    String value = Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
    int first = -1, second = -1;
    for (int offset = 0; offset <= value.length(); ) {
      if (Thread.currentThread().isInterrupted()) throw new CancellationException();
      int third = offset == value.length() ? -2 : value.codePointAt(offset);
      offset += Character.charCount(third);
      int hash = (first * 65599 + second) * 65599 + third;
      hash ^= hash >>> 16;
      hash *= 0x7feb352d;
      hash ^= hash >>> 15;
      bins[hash & (bins.length - 1)] += hash < 0 ? -1 : 1;
      first = second;
      second = third;
    }
    return bins;
  }

  public static Search.Result nearest(IndexSnapshot index, Request request) {
    boolean automatic = request.vector.isEmpty();
    double[] q =
        automatic
            ? grams(request.query)
            : request.vector.stream().mapToDouble(Double::doubleValue).toArray();
    if (!normalize(q)) throw new IllegalArgumentException("Degenerate vector");
    var best = new PriorityQueue<Search.Hit>(Search.BEST_FIRST.reversed());
    int count = 0;
    for (var doc : index.documents().values()) {
      if (Thread.currentThread().isInterrupted()) throw new CancellationException();
      double[] d = automatic ? grams(doc.text()) : supplied(doc, q.length);
      if (d == null || !normalize(d)) continue;
      double score = 0;
      for (int i = 0; i < q.length; i++) score += q[i] * d[i];
      if (automatic && score <= 0) continue;
      count++;
      best.add(new Search.Hit(doc.id(), Math.clamp(score, -1, 1), doc));
      if (best.size() > request.depth) best.poll();
    }
    return new Search.Result(
        index.generation(), count, best.stream().sorted(Search.BEST_FIRST).toList());
  }

  private static Map<Long, Integer> ranks(List<Search.Hit> hits, int depth) {
    var result = new HashMap<Long, Integer>();
    for (int i = 0; i < Math.min(hits.size(), depth); i++) result.put(hits.get(i).id(), i + 1);
    return result;
  }

  public static Page fuse(Request request, List<Search.Hit> lexical, List<Search.Hit> vectors) {
    var left = ranks(lexical, request.depth);
    var right = ranks(vectors, request.depth);
    var ids = new HashSet<Long>();
    if (request.vectorWeight < 1) ids.addAll(left.keySet());
    if (request.vectorWeight > 0) ids.addAll(right.keySet());
    var hits = new ArrayList<Hit>();
    for (long id : ids) {
      int a = left.getOrDefault(id, 0), b = right.getOrDefault(id, 0);
      var doc = a > 0 ? lexical.get(a - 1).document() : vectors.get(b - 1).document();
      double score =
          (a == 0 ? 0 : (1 - request.vectorWeight) / (60 + a))
              + (b == 0 ? 0 : request.vectorWeight / (60 + b));
      hits.add(
          new Hit(
              id,
              doc,
              score,
              a,
              b,
              a == 0 ? 0 : lexical.get(a - 1).score(),
              b == 0 ? 0 : vectors.get(b - 1).score()));
    }
    hits.sort(Comparator.comparingDouble(Hit::score).reversed().thenComparingLong(Hit::id));
    return new Page(
        hits.size(),
        List.copyOf(
            hits.subList(
                Math.min(request.offset, hits.size()),
                Math.min(request.offset + request.limit, hits.size()))));
  }
}
