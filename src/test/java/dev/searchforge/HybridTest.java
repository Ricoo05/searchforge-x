package dev.searchforge;

import static org.junit.jupiter.api.Assertions.*;

import dev.searchforge.analyzer.Analyzer;
import dev.searchforge.index.*;
import dev.searchforge.query.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class HybridTest {
  private static Document doc(long id, String vector) {
    return new Document(id, "fox", Map.of("sfx.vector", vector));
  }

  private static Hybrid.Request request(List<Double> vector) {
    return new Hybrid.Request("fox", vector, 0.5, 10, 0, 10, 5000);
  }

  @Test
  void rejectsInvalidRequests() {
    for (var vector :
        List.of(
            List.of(0.0),
            List.of(Double.NaN),
            List.of(Double.NEGATIVE_INFINITY),
            Collections.nCopies(1025, 1.0)))
      assertThrows(IllegalArgumentException.class, () -> request(vector));
    assertThrows(
        IllegalArgumentException.class,
        () -> new Hybrid.Request("fox", List.of(), Double.NaN, 10, 0, 1, 100));
    assertThrows(
        IllegalArgumentException.class,
        () -> new Hybrid.Request("fox", List.of(), 0.2, 10, Integer.MAX_VALUE, 1, 100));
  }

  @Test
  void cosineHandlesTiesExtremesAndInvalidStoredValues() {
    var index =
        new IndexSnapshot(
            List.of(
                doc(1, "1e308,0"),
                doc(2, "4.9e-324,0"),
                doc(3, "-1,0"),
                doc(4, "0,1"),
                doc(5, "0,0"),
                doc(6, "wrong"),
                doc(7, "NaN,0"),
                doc(8, "0,3,0"),
                doc(9, "?,0"),
                new Document(10, "fox")),
            new Analyzer(),
            3);
    var result = Hybrid.nearest(index, request(List.of(1.0, 0.0)));
    assertEquals(List.of(1L, 2L, 4L, 3L), result.hits().stream().map(Search.Hit::id).toList());
    assertEquals(
        List.of(1.0, 1.0, 0.0, -1.0), result.hits().stream().map(Search.Hit::score).toList());
    assertEquals(3, result.generation());
  }

  @Test
  void randomizedTopKMatchesExhaustiveCosineSort() {
    var random = new Random(43);
    var documents = new ArrayList<Document>();
    var reference = new ArrayList<Search.Hit>();
    for (int i = 1; i <= 500; i++) {
      double x = random.nextGaussian(), y = random.nextGaussian();
      var doc = doc(i, x + "," + y);
      documents.add(doc);
      reference.add(new Search.Hit(i, (3 * x + 4 * y) / (5 * Math.hypot(x, y)), doc));
    }
    reference.sort(Search.BEST_FIRST);
    var index = new IndexSnapshot(documents, new Analyzer(), 1);
    var result = Hybrid.nearest(index, request(List.of(3.0, 4.0)));
    assertEquals(500, result.totalHits());
    for (int i = 0; i < 10; i++) {
      assertEquals(reference.get(i).id(), result.hits().get(i).id());
      assertEquals(reference.get(i).score(), result.hits().get(i).score(), 1e-12);
    }
  }

  @Test
  void spellingSimilarityAndFusionAreDeterministic() {
    var index =
        new IndexSnapshot(
            List.of(new Document(1, "FOＸ"), new Document(2, "foxes")), new Analyzer(), 1);
    var auto = request(List.of());
    var vector = Hybrid.nearest(index, auto).hits();
    assertEquals(1, vector.getFirst().id());
    assertEquals(1, vector.getFirst().score(), 1e-12);
    var page = Hybrid.fuse(auto, vector.reversed(), vector);
    assertEquals(2, page.candidates());
    assertEquals(1, page.hits().getFirst().id());
    assertEquals(0.5 / 61 + 0.5 / 62, page.hits().getFirst().score(), 1e-12);
    assertEquals(2, page.hits().getFirst().bm25Rank());
  }
}
