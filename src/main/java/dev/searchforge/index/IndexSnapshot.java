package dev.searchforge.index;

import dev.searchforge.analyzer.Analyzer;
import java.util.*;

/** Immutable, fully owned snapshot. No mutable collection escapes construction. */
public final class IndexSnapshot {
  private final NavigableMap<Long, Document> documents;
  private final Map<String, NavigableMap<Long, List<Integer>>> postings;
  private final Map<Long, Integer> lengths;
  private final long totalLength;
  private final long generation;
  private final Set<String> stopWords;

  public IndexSnapshot(Collection<Document> source, Analyzer analyzer, long generation) {
    stopWords = analyzer.stopWords();
    var docs = new TreeMap<Long, Document>();
    var lists = new HashMap<String, NavigableMap<Long, List<Integer>>>();
    var sizes = new HashMap<Long, Integer>();
    long total = 0;
    for (Document doc : source) {
      if (docs.putIfAbsent(doc.id(), doc) != null)
        throw new IllegalArgumentException("Duplicate document ID");
      var tokens = analyzer.analyze(doc.text());
      sizes.put(doc.id(), tokens.size());
      total += tokens.size();
      for (var token : tokens)
        lists
            .computeIfAbsent(token.term(), ignored -> new TreeMap<>())
            .computeIfAbsent(doc.id(), ignored -> new ArrayList<>())
            .add(token.position());
    }
    var frozen = new HashMap<String, NavigableMap<Long, List<Integer>>>();
    lists.forEach(
        (term, byDoc) -> {
          var owned = new TreeMap<Long, List<Integer>>();
          byDoc.forEach((id, positions) -> owned.put(id, List.copyOf(positions)));
          frozen.put(term, Collections.unmodifiableNavigableMap(owned));
        });
    documents = Collections.unmodifiableNavigableMap(docs);
    postings = Map.copyOf(frozen);
    lengths = Map.copyOf(sizes);
    totalLength = total;
    this.generation = generation;
  }

  /** Copy the directories, sharing unchanged posting lists and all immutable positions. */
  public IndexSnapshot apply(IndexSnapshot delta, Set<Long> deletes, Analyzer analyzer) {
    if (delta.generation != Math.incrementExact(generation)
        || !stopWords.equals(delta.stopWords)
        || !stopWords.equals(analyzer.stopWords()))
      throw new IllegalArgumentException("Incompatible delta");
    if (size() == 0 && deletes.isEmpty()) return delta;
    return new IndexSnapshot(this, delta, deletes, analyzer);
  }

  private IndexSnapshot(
      IndexSnapshot prior, IndexSnapshot delta, Set<Long> deletes, Analyzer analyzer) {
    generation = delta.generation;
    stopWords = prior.stopWords;
    var docs = new TreeMap<>(prior.documents);
    var sizes = new HashMap<>(prior.lengths);
    var lists = new HashMap<>(prior.postings);
    var edited = new HashMap<String, NavigableMap<Long, List<Integer>>>();
    var changed = new HashSet<>(delta.documents.keySet());
    for (long id : deletes) {
      if (id <= 0 || !changed.add(id))
        throw new IllegalArgumentException("Invalid or conflicting delete");
    }
    long total = prior.totalLength + delta.totalLength;
    for (long id : changed) {
      Document old = docs.remove(id);
      if (old == null) continue;
      total -= sizes.remove(id);
      for (var token : analyzer.analyze(old.text())) {
        edited.computeIfAbsent(token.term(), t -> new TreeMap<>(prior.postings(t))).remove(id);
      }
    }
    docs.putAll(delta.documents);
    sizes.putAll(delta.lengths);
    delta.postings.forEach(
        (term, additions) ->
            edited.computeIfAbsent(term, t -> new TreeMap<>(prior.postings(t))).putAll(additions));
    edited.forEach(
        (term, list) -> {
          if (list.isEmpty()) lists.remove(term);
          else lists.put(term, Collections.unmodifiableNavigableMap(list));
        });
    documents = Collections.unmodifiableNavigableMap(docs);
    lengths = Collections.unmodifiableMap(sizes);
    postings = Collections.unmodifiableMap(lists);
    totalLength = total;
  }

  public NavigableMap<Long, Document> documents() {
    return documents;
  }

  public NavigableMap<Long, List<Integer>> postings(String term) {
    return postings.getOrDefault(term, Collections.emptyNavigableMap());
  }

  public Set<String> terms() {
    return postings.keySet();
  }

  public int length(long id) {
    return lengths.getOrDefault(id, 0);
  }

  public int size() {
    return documents.size();
  }

  public long totalLength() {
    return totalLength;
  }

  public long generation() {
    return generation;
  }

  public Set<String> stopWords() {
    return stopWords;
  }
}
