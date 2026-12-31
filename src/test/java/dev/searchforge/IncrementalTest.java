package dev.searchforge;

import static org.junit.jupiter.api.Assertions.*;

import dev.searchforge.analyzer.Analyzer;
import dev.searchforge.index.*;
import dev.searchforge.node.SearchEngine;
import dev.searchforge.query.*;
import dev.searchforge.storage.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class IncrementalTest {
  @TempDir Path dir;
  final Analyzer analyzer = new Analyzer(Set.of("the"));

  @Test
  void everyMutationMatchesFullRebuildAcrossCheckpointsAndReopens() throws Exception {
    var random = new Random(217334);
    var model = new TreeMap<Long, Document>();
    String[] texts = {
      "", "red fox", "red red blue", "the", "red the fox", "ＣＡＦÉ 東京", "café", "blue fox"
    };
    for (int round = 0; round < 10; round++) {
      try (var engine = new SearchEngine(analyzer, new GenerationStore(dir))) {
        assertEquals(model, engine.snapshot().documents());
        for (int step = 0; step < 40; step++) {
          var upserts = new TreeMap<Long, Document>();
          var deletes = new HashSet<Long>();
          for (int i = 0; i < 5; i++) {
            long id = random.nextInt(32) + 1;
            upserts.remove(id);
            deletes.remove(id);
            if (random.nextBoolean()) deletes.add(id);
            else
              upserts.put(
                  id,
                  new Document(id, texts[random.nextInt(texts.length)], Map.of("v", "" + step)));
          }
          var pinned = engine.snapshot();
          var original = new TreeMap<>(model);
          model.putAll(upserts);
          deletes.forEach(model::remove);
          long n = engine.update(List.copyOf(upserts.values()), deletes);
          assertEquals(original, pinned.documents());
          var full = new IndexSnapshot(model.values(), analyzer, n);
          var actual = engine.snapshot();
          assertEquals(full.documents(), actual.documents());
          assertEquals(full.totalLength(), actual.totalLength());
          assertEquals(full.terms(), actual.terms());
          for (String term : full.terms()) assertEquals(full.postings(term), actual.postings(term));
          for (String q :
              List.of("red fox", "red AND blue", "\"red the fox\"", "\"red red\"", "東京 OR café"))
            assertEquals(
                Search.execute(full, Query.parse(q, analyzer), 1, 8), engine.search(q, 1, 8));
          if (step == 21) engine.compact();
        }
      }
    }
  }

  @Test
  void legacyImportCheckpointAndFollowerIdentitySurviveRestart() throws Exception {
    try (var store = new GenerationStore(dir)) {
      store.commit(new IndexSnapshot(List.of(new Document(1, "base")), analyzer, 7));
    }
    String revision;
    try (var store = new GenerationStore(dir);
        var engine = new SearchEngine(analyzer, store)) {
      var postings = engine.snapshot().postings("base");
      String parent = store.revision();
      engine.update(List.of(new Document(2, "added")), Set.of(3L));
      assertSame(postings, engine.snapshot().postings("base"));
      var delta = store.next(7, parent, analyzer).orElseThrow();
      assertEquals(Set.of(3L), delta.deletes());
      revision = delta.revision();
      engine.compact();
      assertThrows(IllegalStateException.class, () -> store.next(7, parent, analyzer));
      assertTrue(store.next(8, revision, analyzer).isEmpty());
      assertThrows(IllegalStateException.class, () -> store.next(8, parent, analyzer));
      engine.update(List.of(), Set.of(1L));
    }
    try (var store = new GenerationStore(dir);
        var engine = new SearchEngine(analyzer, store)) {
      assertEquals(9, engine.snapshot().generation());
      assertEquals(Set.of(2L), engine.snapshot().documents().keySet());
      assertEquals(Set.of(1L), store.next(8, revision, analyzer).orElseThrow().deletes());
    }
  }

  @Test
  void brokenOrDivergentAncestorNeverProducesPartialRecovery() throws Exception {
    Path alternate = dir.resolve("different");
    for (Path path : List.of(dir, alternate)) {
      try (var engine = new SearchEngine(analyzer, new GenerationStore(path))) {
        engine.update(List.of(new Document(1, path.equals(dir) ? "base" : "other")), Set.of());
        engine.update(List.of(new Document(2, "later")), Set.of());
      }
    }
    for (String name : List.of("segment-1.sfx", "commit-1.manifest"))
      Files.copy(alternate.resolve(name), dir.resolve(name), StandardCopyOption.REPLACE_EXISTING);
    assertThrows(IOException.class, () -> new SearchEngine(analyzer, new GenerationStore(dir)));
    Files.delete(dir.resolve("commit-1.manifest"));
    assertThrows(IOException.class, () -> new SearchEngine(analyzer, new GenerationStore(dir)));
  }

  @Test
  void tornCheckpointDoesNotReplaceCommittedLog() throws Exception {
    for (var boundary : GenerationStore.Stage.values()) {
      var path = dir.resolve(boundary.name());
      try (var engine = new SearchEngine(analyzer, new GenerationStore(path))) {
        engine.update(List.of(new Document(1, "before")), Set.of());
        engine.update(List.of(new Document(1, "after")), Set.of());
      }
      try (var store =
          new GenerationStore(
              path,
              stage -> {
                if (stage == boundary) throw new IOException("fault");
              })) {
        assertThrows(IOException.class, () -> store.compact(analyzer, () -> {}));
      }
      try (var engine = new SearchEngine(analyzer, new GenerationStore(path))) {
        assertEquals(1, engine.search("after", 0, 1).totalHits());
        engine.compact();
        engine.update(List.of(), Set.of(1L));
      }
      try (var engine = new SearchEngine(analyzer, new GenerationStore(path))) {
        assertEquals(0, engine.snapshot().size());
      }
    }
  }

  // Exhaust the complete transition graph for three slots, each absent, empty,
  // containing a phrase with a stop-word gap, or containing repeated tokens.
  @Test
  void all4096ThreeDocumentTransitionsAreByteIdenticalToRebuild() throws Exception {
    var states = new ArrayList<Map<Long, Document>>();
    String[] text = {null, "", "red the fox", "fox fox"};
    for (int mask = 0; mask < 64; mask++) {
      var docs = new TreeMap<Long, Document>();
      for (int slot = 0; slot < 3; slot++) {
        int value = (mask >> (slot * 2)) & 3;
        long id = slot == 2 ? Long.MAX_VALUE : slot + 1L;
        if (value != 0) docs.put(id, new Document(id, text[value]));
      }
      states.add(docs);
    }
    for (var from : states) {
      var base = new IndexSnapshot(from.values(), analyzer, 1);
      var frozen = SegmentCodec.encode(base);
      for (var to : states) {
        var deletes = new HashSet<>(from.keySet());
        deletes.removeAll(to.keySet());
        var changes = to.values().stream().filter(doc -> !doc.equals(from.get(doc.id()))).toList();
        var actual = base.apply(new IndexSnapshot(changes, analyzer, 2), deletes, analyzer);
        var expected = new IndexSnapshot(to.values(), analyzer, 2);
        assertArrayEquals(SegmentCodec.encode(expected), SegmentCodec.encode(actual));
        assertEquals(expected.totalLength(), actual.totalLength());
        for (long id : to.keySet()) assertEquals(expected.length(id), actual.length(id));
      }
      assertArrayEquals(frozen, SegmentCodec.encode(base));
    }
  }
}
