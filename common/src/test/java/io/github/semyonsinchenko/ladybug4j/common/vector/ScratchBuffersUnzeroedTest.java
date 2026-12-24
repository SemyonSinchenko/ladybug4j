package io.github.semyonsinchenko.ladybug4j.common.vector;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import java.lang.foreign.ValueLayout;
import org.junit.jupiter.api.Test;

/**
 * An unzeroed scratch allocation arrives filled with a nonzero pattern while assertions are on, so
 * every test of a caller that skips zeroing reads garbage wherever it reads a byte it did not
 * write; a zeroed allocation stays zero.
 */
class ScratchBuffersUnzeroedTest {

  @Test
  void anUnzeroedAllocationIsPoisonedUnderAssertionsAndAZeroedOneIsZero() {
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("scratch", ScopeRole.WORKER)) {
      ScratchBuffers.Allocation unzeroed = ScratchBuffers.allocateUnzeroed(4096, governor, scope);
      ScratchBuffers.Allocation zeroed = ScratchBuffers.allocate(4096, governor, scope);
      try {
        boolean assertions = false;
        assert assertions = true;
        for (long at = 0; at < 4096; at += 511) {
          assertEquals(
              assertions ? (byte) 0xA5 : unzeroed.segment().get(ValueLayout.JAVA_BYTE, at),
              unzeroed.segment().get(ValueLayout.JAVA_BYTE, at));
          assertEquals((byte) 0, zeroed.segment().get(ValueLayout.JAVA_BYTE, at));
        }
      } finally {
        unzeroed.lease().close();
        unzeroed.owner().close();
        zeroed.lease().close();
        zeroed.owner().close();
      }
    }
  }
}
