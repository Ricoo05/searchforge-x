package dev.searchforge.node;

import dev.searchforge.analyzer.Analyzer;
import dev.searchforge.index.*;
import dev.searchforge.query.*;
import dev.searchforge.storage.GenerationStore;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

/** One serialized writer; readers capture a complete immutable generation. */
public final class SearchEngine implements AutoCloseable {
  private final Analyzer analyzer;
  private final AtomicReference<IndexSnapshot> current;
  private final GenerationStore store;
  private volatile boolean unavailable;

  public SearchEngine() {
    this(new Analyzer());
  }

  public SearchEngine(Analyzer analyzer) {
    this.analyzer = Objects.requireNonNull(analyzer);
    store = null;
    current = new AtomicReference<>(new IndexSnapshot(List.of(), analyzer, 0));
  }

  public SearchEngine(Analyzer analyzer, GenerationStore store) throws IOException {
    this.analyzer = Objects.requireNonNull(analyzer);
    this.store = Objects.requireNonNull(store);
    try {
      current = new AtomicReference<>(store.recover(analyzer));
    } catch (IOException | RuntimeException ex) {
      store.close();
      throw ex;
    }
  }

  public IndexSnapshot snapshot() {
    ensureAvailable();
    return current.get();
  }

  public synchronized long update(List<Document> upserts, Set<Long> deletes) {
    return update(upserts, deletes, Optional.empty());
  }

  public synchronized long replicate(GenerationStore.Change change) {
    ensureAvailable();
    if (store == null
        || change.generation() != current.get().generation() + 1
        || !store.revision().equals(change.parent()))
      throw new IllegalArgumentException("Replica position mismatch");
    return update(change.upserts(), change.deletes(), Optional.of(change.revision()));
  }

  private long update(
      List<Document> upserts, Set<Long> deletes, Optional<String> expectedRevision) {
    ensureAvailable();
    var prior = current.get();
    deletes = Set.copyOf(deletes);
    var delta = new IndexSnapshot(upserts, analyzer, Math.incrementExact(prior.generation()));
    var next = prior.apply(delta, deletes, analyzer);
    if (store != null) {
      try {
        store.append(delta, deletes, expectedRevision);
      } catch (IOException ex) {
        unavailable = true;
        throw new java.io.UncheckedIOException(
            "Commit outcome may be uncertain; reopen and recover", ex);
      }
    }
    current.set(next);
    return next.generation();
  }

  public Search.Result search(String query, int offset, int limit) {
    ensureAvailable();
    return Search.execute(current.get(), Query.parse(query, analyzer), offset, limit);
  }

  private void ensureAvailable() {
    if (unavailable) throw new IllegalStateException("Engine closed or requires recovery");
  }

  public synchronized void compact() throws IOException {
    ensureAvailable();
    if (store != null) store.compact(analyzer, () -> {});
  }

  /** Exact text equality; reports IDs instead of silently discarding user documents. */
  public List<Long> duplicatesOf(String text) {
    ensureAvailable();
    Analyzer.validateText(text);
    return current.get().documents().values().stream()
        .filter(d -> d.text().equals(text))
        .map(Document::id)
        .toList();
  }

  @Override
  public synchronized void close() throws IOException {
    unavailable = true;
    if (store != null) store.close();
  }
}
