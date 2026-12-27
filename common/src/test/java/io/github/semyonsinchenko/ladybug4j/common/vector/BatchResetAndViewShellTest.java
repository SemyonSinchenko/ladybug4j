package io.github.semyonsinchenko.ladybug4j.common.vector;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.Validity;
import java.lang.foreign.MemorySegment;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * A batch reset costs the rows it makes valid and the validity bits written since the last reset,
 * not the capacity, and a batch vector refills its own view shells instead of allocating a view per
 * request.
 */
class BatchResetAndViewShellTest {

  private static final int CAPACITY = 2048;

  private MemoryScope scope;
  private MemoryGovernor governor;
  private DataChunk chunk;
  private ValueVector longs;
  private ValueVector ids;

  @BeforeEach
  void open() {
    scope = MemoryScope.create("reset-and-shells", ScopeRole.WORKER);
    governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    chunk = DataChunk.create(CAPACITY, governor, scope);
    longs =
        ValueVector.allocate(
            VectorLayout.fixedWidth(8, true), CAPACITY, chunk.state(), governor, scope);
    ids = ValueVector.allocate(VectorLayout.internalId(), CAPACITY, chunk.state(), governor, scope);
    chunk.setVector(0, longs);
    chunk.setVector(1, ids);
  }

  @AfterEach
  void close() {
    chunk.close();
    scope.close();
  }

  /** Every validity bit of the buffer: {@code [0, valid)} one and every bit above zero. */
  private static void assertValidityIs(MemorySegment validity, long valid, String label) {
    long bits = validity.byteSize() << 3;
    for (long bit = 0; bit < bits; bit++) {
      assertEquals(bit < valid, Validity.isValid(validity, bit), label + " bit " + bit);
    }
  }

  @Test
  void aBatchResetLeavesTheRowsValidAndEveryBitAboveZero() {
    chunk.reset(100);
    longs.setNull(3);
    longs.setNull(99);
    chunk.reset(1);
    assertValidityIs(longs.validitySegment(), 1, "partly written");
    assertFalse(longs.mayHaveNulls());
    // A raw writer may set bits anywhere; the next reset still clears them.
    Validity.fillRange(longs.validityForCopy(), 0, CAPACITY, true);
    chunk.reset(0);
    assertValidityIs(longs.validitySegment(), 0, "raw ones over the capacity");
    // A write view widened past the reset rows and filled valid, then published.
    chunk.reset(0);
    VectorView written = longs.openWriteView(0, 700);
    written.fillAllValid();
    chunk.reset(CAPACITY);
    assertValidityIs(longs.validitySegment(), CAPACITY, "full");
    chunk.reset(5);
    assertValidityIs(longs.validitySegment(), 5, "after a full batch");
    // A non-nullable vector resets without a validity buffer.
    chunk.reset(7);
    assertEquals(7, ids.view().count());
  }

  @Test
  void aResetTouchesNoBitAboveTheWrittenRows() {
    chunk.reset(0);
    // The view of an empty window marks nothing; a bit planted through it at row 500 lies above
    // every bit any tracked path wrote, so a reset proportional to the written rows leaves it.
    MemorySegment validity = longs.view().validity();
    Validity.setValid(validity, 500);
    chunk.reset(0);
    assertTrue(Validity.isValid(validity, 500), "the reset rewrote bits nobody wrote");
    // Once a tracked path covers the bit, the reset clears it.
    longs.openWriteView(0, 501).validity();
    chunk.reset(0);
    assertFalse(Validity.isValid(validity, 500));
  }

  @Tag("allocation")
  @Test
  void aBatchVectorRefillsItsOwnViewShells() {
    chunk.reset(10);
    VectorView first = longs.view();
    longs.setBaseAndCount(2, 5);
    VectorView second = longs.view();
    assertSame(first, second, "one read shell per vector");
    assertEquals(2, second.base());
    assertEquals(5, second.count(), "the shell reflects the new window");
    VectorView write = longs.openWriteView(0, 3);
    assertNotSame(second, write, "a separate write shell");
    assertSame(write, longs.openWriteView(0, 4));
    assertEquals(4, write.count());
    long bytes =
        AllocationBudget.bytesPerIteration(
            () -> {
              if (longs.view().count() + ids.view().count() < 0) {
                throw new AssertionError();
              }
            });
    assertTrue(bytes <= 8, "a warm view allocated " + bytes + " bytes");
  }

  @Test
  void aShellStillRunsTheChecksAndStoresGetFreshViews() {
    chunk.reset(10);
    longs.view();
    longs.close();
    assertThrows(IllegalStateException.class, longs::view, "a closed vector has no view");
    ValueVector store =
        ValueVector.allocateChild(VectorLayout.fixedWidth(8, true), 16, governor, scope, 0);
    assertNotSame(store.storeView(), store.storeView(), "stores may be read by several workers");
    store.closeAndReleaseStorage();
  }
}
