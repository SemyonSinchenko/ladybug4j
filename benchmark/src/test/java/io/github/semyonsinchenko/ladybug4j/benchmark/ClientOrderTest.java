package io.github.semyonsinchenko.ladybug4j.benchmark;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The load-mode client order against the committed vectors, which the native runner's self-test
 * reproduces too, so both runners issue the same query sequence per client and seed.
 */
class ClientOrderTest {

  @Test
  void reproducesEveryCommittedVector() throws IOException {
    Map<?, ?> document;
    try (InputStream in = ClientOrderTest.class.getResourceAsStream("client-order-vectors.json")) {
      document = (Map<?, ?>) MiniJson.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
    }
    assertEquals("ladybug4j.client-order-vectors/1", document.get("schema"));
    List<?> vectors = (List<?>) document.get("vectors");
    assertTrue(vectors.size() >= 5, "the vectors cover several seeds and clients");
    for (Object item : vectors) {
      Map<?, ?> vector = (Map<?, ?>) item;
      ClientOrder order =
          new ClientOrder(
              ((Number) vector.get("seed")).longValue(),
              ((Number) vector.get("client")).intValue(),
              ((Number) vector.get("queries")).intValue());
      List<Long> actual = new ArrayList<>();
      for (int i = 0; i < ((List<?>) vector.get("order")).size(); i++) {
        actual.add((long) order.next());
      }
      assertEquals(vector.get("order"), actual, (String) vector.get("name"));
    }
  }

  @Test
  void everyRoundIsAPermutation() {
    ClientOrder order = new ClientOrder(7, 2, 6);
    for (int round = 0; round < 50; round++) {
      boolean[] seen = new boolean[6];
      for (int i = 0; i < 6; i++) {
        seen[order.next()] = true;
      }
      for (boolean index : seen) {
        assertTrue(index, "round " + round);
      }
    }
  }

  @Test
  void rejectsAnEmptyQueryList() {
    assertThrows(IllegalArgumentException.class, () -> new ClientOrder(1, 0, 0));
  }
}
