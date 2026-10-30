package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/** The hash-table constants accept exactly their documented ranges. */
class ExecutionOptionsTest {

  @Test
  void theChunkShiftAcceptsEightThroughFortySix() {
    ExecutionOptions options = ExecutionOptions.withThreads(1);
    assertEquals(ExecutionOptions.DEFAULT_JOIN_CHUNK_SHIFT, options.joinChunkShift());
    assertEquals(8, options.withJoinChunkShift(8).joinChunkShift());
    assertEquals(46, options.withJoinChunkShift(46).joinChunkShift());
    for (int shift : new int[] {7, 47}) {
      IllegalArgumentException failure =
          assertThrows(IllegalArgumentException.class, () -> options.withJoinChunkShift(shift));
      assertEquals("joinChunkShift outside [8, 46]: " + shift, failure.getMessage());
    }
  }

  @Test
  void thePartitionBitsAcceptZeroThroughEight() {
    ExecutionOptions options = ExecutionOptions.withThreads(1);
    assertEquals(4, options.joinPartitionBits());
    assertEquals(0, options.withJoinPartitionBits(0).joinPartitionBits());
    assertEquals(8, options.withJoinPartitionBits(8).joinPartitionBits());
    for (int bits : new int[] {-1, 9}) {
      IllegalArgumentException failure =
          assertThrows(IllegalArgumentException.class, () -> options.withJoinPartitionBits(bits));
      assertEquals("joinPartitionBits outside [0, 8]: " + bits, failure.getMessage());
    }
  }

  @Test
  void eachWitherKeepsTheOtherConstants() {
    ExecutionOptions options =
        ExecutionOptions.withThreads(3)
            .withJoinChunkShift(9)
            .withJoinPartitionBits(2)
            .withDirectJoin(false)
            .withVectorIdHash(true);
    assertEquals(3, options.maxThreads());
    assertEquals(9, options.joinChunkShift());
    assertEquals(2, options.joinPartitionBits());
    assertEquals(false, options.directJoinEnabled());
    assertEquals(true, options.vectorIdHash());
  }
}
