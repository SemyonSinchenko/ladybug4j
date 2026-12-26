package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.RetainedBytes;
import io.github.semyonsinchenko.ladybug4j.common.vector.NestedPublication;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.processor.result.PooledResult;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Result-slot reuse over nested shapes: the result pool's chunk slots carry child vector shells
 * whose generation guards fail after return, and descendant publication authority discards the slot
 * instead of letting a later borrow overwrite a published child.
 */
class ResultSetPoolNestedTest {

  private static final VectorLayout LIST =
      VectorLayout.list(
          VectorLayout.struct(
              List.of("k", "v"),
              List.of(VectorLayout.utf8(true), VectorLayout.fixedWidth(8, true)),
              true),
          true);

  @Test
  void childShellsOfAReturnedResultAreStale() {
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER);
        ResultSetPool pool = ResultSetPool.create("results", 1, 8, governor, scope)) {
      PooledResult first = pool.acquire(List.of(LIST));
      ValueVector entries = first.resultSet().chunks().get(0).vector(0).child(0);
      first.close();
      assertThrows(IllegalStateException.class, entries::count);

      PooledResult second = pool.acquire();
      assertEquals(0, second.resultSet().chunks().get(0).vector(0).child(0).count());
      second.close();
      // One reuse of the result slot and one of its paired chunk slot.
      assertEquals(2, governor.metrics().snapshot().poolReuses());
    }
  }

  @Test
  void publishedDescendantsDiscardTheResultSlot() {
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER);
        ResultSetPool pool = ResultSetPool.create("results", 1, 8, governor, scope)) {
      PooledResult result = pool.acquire(List.of(LIST));
      ValueVector list = result.resultSet().chunks().get(0).vector(0);
      ValueVector values = list.child(0).child(1);
      values.setLong(0, 77);
      list.child(0).setBaseAndCount(0, 1);
      list.setListOffset(1, 1);
      list.setBaseAndCount(0, 1);
      NestedPublication publication = NestedPublication.retain(list);
      result.close();
      assertEquals(1, governor.metrics().snapshot().poolDiscards(), "descendant authority");

      PooledResult next = pool.acquire();
      next.resultSet().chunks().get(0).vector(0).child(0).child(1).setLong(0, -1);
      NestedPublication.Buffer published = publication.nodes().get(3).buffers().get(1);
      assertEquals(
          77,
          RetainedBytes.getLong(published.retain(), published.offset()),
          "the published child keeps its bytes");
      next.close();
      publication.close();
    }
    assertEquals(0, governor.metrics().snapshot().currentBytes());
  }
}
