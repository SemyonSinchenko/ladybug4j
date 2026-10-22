package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.PackedChildSlices;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import org.junit.jupiter.api.Test;

/**
 * The processor-owned grouping: ordered chunk identity, positive checked multiplicity, the pinned
 * product tuple count, and reuse reset that cannot observe prior-batch state.
 */
class ResultSetTest {

  private static DataChunk chunkOfCapacity(
      int capacity, MemoryGovernor governor, MemoryScope scope) {
    DataChunk chunk = DataChunk.create(capacity, governor, scope);
    // Declaring the full unfiltered domain is the reset contract; tuple counting reads the
    // selected domain sizes exactly like the pinned native product.
    chunk.reset(capacity);
    return chunk;
  }

  @Test
  void tupleCountsFollowThePinnedProductBehavior() {
    try (MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      ResultSet resultSet = ResultSet.create();
      assertEquals(1L, resultSet.multiplicity());

      // An empty result set counts zero tuples regardless of multiplicity.
      resultSet.setMultiplicity(7L);
      assertEquals(0L, resultSet.tupleCount());

      // A single chunk contributes its own selected domain size as the factor.
      resultSet.setMultiplicity(1L);
      DataChunk first = chunkOfCapacity(4, governor, scope);
      resultSet.addChunk(first);
      assertEquals(4L, resultSet.tupleCount());
      resultSet.setMultiplicity(3L);
      assertEquals(12L, resultSet.tupleCount());

      // Chunks multiply: ALL(4) x INDEXED(2) with multiplicity 3.
      DataChunk second = DataChunk.create(8, governor, scope);
      SelectionVector indexed = SelectionVector.indexed(new int[] {0, 5}, 8, governor, scope);
      second.setSelection(indexed);
      second.setCount(2);
      resultSet.addChunk(second);
      assertEquals(24L, resultSet.tupleCount());

      // The BITMASK form contributes its selected count too.
      DataChunk third = DataChunk.create(16, governor, scope);
      SelectionVector bitmask =
          SelectionVector.bitmask(new long[] {(1L << 3) | (1L << 11)}, 2, 16, governor, scope);
      third.setSelection(bitmask);
      third.setCount(2);
      resultSet.addChunk(third);
      assertEquals(48L, resultSet.tupleCount());

      indexed.close();
      bitmask.close();
      resultSet.close();
    }
  }

  @Test
  void inScopeTupleCountsFollowTheScopedNativeResponsibility() {
    try (MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      ResultSet resultSet = ResultSet.create();
      DataChunk first = chunkOfCapacity(4, governor, scope);
      DataChunk second = chunkOfCapacity(8, governor, scope);
      DataChunk third = chunkOfCapacity(16, governor, scope);
      resultSet.addChunk(first);
      resultSet.addChunk(second);
      resultSet.addChunk(third);
      resultSet.setMultiplicity(3L);

      // The pinned native responsibility takes the set of chunk positions in scope: projection
      // never removes chunks, so callers pass exactly the chunks they read.
      assertEquals(12L, resultSet.tupleCount(new int[] {0}));
      assertEquals(24L, resultSet.tupleCount(new int[] {1}));
      assertEquals(96L, resultSet.tupleCount(new int[] {1, 0}));
      assertEquals(1536L, resultSet.tupleCount(new int[] {0, 1, 2}));
      // The whole-set variant is the degenerate full scope.
      assertEquals(1536L, resultSet.tupleCount());

      // Empty scopes, unknown positions, and duplicates are rejected before any arithmetic.
      assertThrows(IllegalArgumentException.class, () -> resultSet.tupleCount(new int[] {}));
      assertThrows(IllegalArgumentException.class, () -> resultSet.tupleCount(new int[] {3}));
      assertThrows(IllegalArgumentException.class, () -> resultSet.tupleCount(new int[] {-1}));
      assertThrows(IllegalArgumentException.class, () -> resultSet.tupleCount(new int[] {1, 1}));
      assertThrows(IllegalArgumentException.class, () -> resultSet.tupleCount(null));

      resultSet.close();
    }
  }

  @Test
  void checkedMultiplicationRejectsOverflowInsteadOfWrapping() {
    try (MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      // A two-row domain times Long.MAX_VALUE multiplicity overflows.
      ResultSet resultSet = ResultSet.create();
      resultSet.addChunk(chunkOfCapacity(2, governor, scope));
      resultSet.setMultiplicity(Long.MAX_VALUE);
      assertThrows(ArithmeticException.class, resultSet::tupleCount);

      // Huge domain counts overflow through the chunk product alone; the stub chunks allocate no
      // vectors, so the rejection is observable without reserving a billion-row buffer.
      ResultSet wide = ResultSet.create();
      wide.addChunk(chunkOfCapacity(1_000_000_000, governor, scope));
      wide.addChunk(chunkOfCapacity(1_000_000_000, governor, scope));
      wide.addChunk(chunkOfCapacity(1_000_000_000, governor, scope));
      assertThrows(ArithmeticException.class, wide::tupleCount);
      resultSet.close();
      wide.close();
    }
  }

  @Test
  void chunkAndMultiplicityInputsAreValidated() {
    try (MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      ResultSet resultSet = ResultSet.create();
      assertThrows(IllegalArgumentException.class, () -> resultSet.addChunk(null));
      assertThrows(IllegalArgumentException.class, () -> resultSet.setMultiplicity(0L));
      assertThrows(IllegalArgumentException.class, () -> resultSet.setMultiplicity(-2L));

      DataChunk chunk = chunkOfCapacity(4, governor, scope);
      resultSet.addChunk(chunk);
      assertThrows(IllegalArgumentException.class, () -> resultSet.addChunk(chunk));
      assertEquals(1, resultSet.chunks().size());
      resultSet.close();
      assertThrows(IllegalStateException.class, () -> resultSet.addChunk(chunk));
    }
  }

  @Test
  void closeIsIdempotentAndClosesEveryPresentChunk() {
    try (MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      ResultSet resultSet = ResultSet.create();
      DataChunk chunk = DataChunk.create(4, governor, scope);
      ValueVector vector =
          ValueVector.allocate(VectorLayout.fixedWidth(8, true), 4, chunk.state(), governor, scope);
      chunk.setVector(0, vector);
      resultSet.addChunk(chunk);

      resultSet.close();
      resultSet.close();
      assertThrows(IllegalStateException.class, () -> vector.getLong(0));
      assertThrows(IllegalStateException.class, resultSet::tupleCount);
      vector.close();
      scope.close();
      assertEquals(0L, governor.metrics().snapshot().currentBytes());
    }
  }

  @Test
  void resetForReuseClearsPriorBatchState() {
    try (MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      ResultSet resultSet = ResultSet.create();
      resultSet.setMultiplicity(5L);
      DataChunk chunk = DataChunk.create(8, governor, scope);
      ValueVector numbers =
          ValueVector.allocate(VectorLayout.fixedWidth(8, true), 8, chunk.state(), governor, scope);
      ValueVector names =
          ValueVector.allocate(VectorLayout.utf8(true), 8, chunk.state(), governor, scope);
      chunk.setVector(0, numbers);
      chunk.setVector(1, names);
      resultSet.addChunk(chunk);

      // First execution: filtered domain, a null, UTF-8 values, flat single value, packed slices.
      numbers.setLong(6, 66L);
      numbers.setNull(6);
      names.appendUtf8(0, "stale".getBytes());
      chunk.setFlatSingleValue(2);
      chunk.setPackedSlices(
          PackedChildSlices.validate(
              new int[] {2}, new long[] {0L, 1L}, 1, chunk.capacity(), governor, scope));
      // The flat batch publishes its single selected parent.
      chunk.setCount(1);
      chunk.validateForPublication();
      assertEquals(DataChunkState.DomainState.FLAT, chunk.state().domainState());
      // One selected flat position times multiplicity five.
      assertEquals(5L, resultSet.tupleCount());

      // Reuse: multiplicity returns to one and no prior-batch state is observable.
      resultSet.resetForReuse();
      assertEquals(1L, resultSet.multiplicity());
      assertEquals(8, chunk.rowCount());
      assertEquals(DataChunkState.DomainState.UNFLAT, chunk.state().domainState());
      assertNull(chunk.state().packedSlices());
      assertEquals(SelectionForm.ALL, chunk.state().selection().form());
      assertEquals(0, chunk.state().selection().start());
      assertEquals(8, chunk.state().selection().count());
      for (int i = 0; i < 8; i++) {
        assertFalse(numbers.isNull(i));
        assertFalse(names.isNull(i));
      }
      assertEquals(8L, resultSet.tupleCount());
      // The UTF-8 cursor restarts at zero, so the reused append writes fresh values only.
      names.appendUtf8(0, "fresh".getBytes());
      assertEquals(5, names.utf8Length(0));
      resultSet.close();
    }
  }

  @Test
  void resultSetsExposeTheExactCommonHierarchyWithoutAdapters() {
    try (MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      ResultSet resultSet = ResultSet.create();
      DataChunk chunk = chunkOfCapacity(4, governor, scope);
      resultSet.addChunk(chunk);
      assertSame(chunk, resultSet.chunks().get(0));
      assertEquals(
          io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk.class,
          resultSet.chunks().get(0).getClass());
      resultSet.close();
    }
  }
}
