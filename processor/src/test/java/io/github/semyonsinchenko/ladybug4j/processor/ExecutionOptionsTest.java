package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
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
    assertEquals(4, options.hashPartitionBits());
    assertEquals(0, options.withHashPartitionBits(0).hashPartitionBits());
    assertEquals(8, options.withHashPartitionBits(8).hashPartitionBits());
    for (int bits : new int[] {-1, 9}) {
      IllegalArgumentException failure =
          assertThrows(IllegalArgumentException.class, () -> options.withHashPartitionBits(bits));
      assertEquals("hashPartitionBits outside [0, 8]: " + bits, failure.getMessage());
    }
  }

  @Test
  void theAggregateDirectoryAcceptsPowersOfTwoFromSixteenThroughTwoToTheTwentySecond() {
    ExecutionOptions options = ExecutionOptions.withThreads(1);
    assertEquals(1 << 16, options.aggregateDirectorySlots());
    assertEquals(16, options.withAggregateDirectorySlots(16).aggregateDirectorySlots());
    assertEquals(1 << 22, options.withAggregateDirectorySlots(1 << 22).aggregateDirectorySlots());
    for (int slots : new int[] {8, 15, 17, 1 << 23, (1 << 22) + 1}) {
      IllegalArgumentException failure =
          assertThrows(
              IllegalArgumentException.class, () -> options.withAggregateDirectorySlots(slots));
      assertEquals(
          "aggregateDirectorySlots is not a power of two in [16, 4194304]: " + slots,
          failure.getMessage());
    }
  }

  @Test
  void eachWitherKeepsTheOtherConstants() {
    ExecutionOptions options =
        ExecutionOptions.withThreads(3)
            .withJoinChunkShift(9)
            .withHashPartitionBits(2)
            .withDirectJoin(false)
            .withVectorIdHash(true)
            .withAggregateDirectorySlots(32)
            .withSingleWorkerPipelines(true);
    assertEquals(3, options.maxThreads());
    assertEquals(9, options.joinChunkShift());
    assertEquals(2, options.hashPartitionBits());
    assertEquals(false, options.directJoinEnabled());
    assertEquals(true, options.vectorIdHash());
    assertEquals(32, options.aggregateDirectorySlots());
    assertEquals(true, options.singleWorkerPipelines());
    assertEquals(2, options.withAggregateDirectorySlots(64).hashPartitionBits());
    assertEquals(true, options.withAggregateDirectorySlots(64).singleWorkerPipelines());
    assertEquals(32, options.withSingleWorkerPipelines(false).aggregateDirectorySlots());
    assertEquals(false, ExecutionOptions.withThreads(3).singleWorkerPipelines());
  }

  @Test
  void theVectorCapacityAcceptsPowersOfTwoFrom1024Through65536() {
    ExecutionOptions options = ExecutionOptions.withThreads(1);
    assertEquals(ExecutionOptions.DEFAULT_VECTOR_CAPACITY, options.vectorCapacity());
    assertEquals(1024, options.withVectorCapacity(1024).vectorCapacity());
    assertEquals(1 << 16, options.withVectorCapacity(1 << 16).vectorCapacity());
    assertEquals(3, options.withVectorCapacity(4096).withRowsPerWorker(3).rowsPerWorker());
    assertEquals(4096, options.withVectorCapacity(4096).withRowsPerWorker(3).vectorCapacity());
    assertEquals(true, ExecutionOptions.withThreads(3).splitEveryNodeTable());
    assertEquals(false, options.withSplitEveryNodeTable(false).splitEveryNodeTable());
    assertEquals(3, options.withRowsPerWorker(3).withSplitEveryNodeTable(true).rowsPerWorker());
    for (int capacity : new int[] {0, 512, 1025, 3000, 1 << 17}) {
      IllegalArgumentException failure =
          assertThrows(IllegalArgumentException.class, () -> options.withVectorCapacity(capacity));
      assertEquals(
          "vectorCapacity is not a power of two in [1024, 65536]: " + capacity,
          failure.getMessage());
    }
  }

  @Test
  void theDefaultVectorCapacityIsTheContractConstantUnlessTheCapacityTaskSetsIt() {
    String property = System.getProperty(ExecutionOptions.VECTOR_CAPACITY_PROPERTY);
    int expected = property == null ? Limits.DEFAULT_VECTOR_CAPACITY : Integer.parseInt(property);
    assertEquals(expected, ExecutionOptions.DEFAULT_VECTOR_CAPACITY);
    assertEquals(expected, ExecutionOptions.defaults().vectorCapacity());
  }

  @Test
  void theTimeRespectingSettingsDefaultToTheKeptMechanismsAndKeepTheirRules() {
    ExecutionOptions options = ExecutionOptions.withThreads(1);
    assertEquals(ExecutionOptions.TimeRespectingSettings.DEFAULTS, options.timeRespecting());
    ExecutionOptions.TimeRespectingSettings base =
        ExecutionOptions.TimeRespectingSettings.SINGLE_SOURCE_PER_WALK;
    assertEquals(base, options.withTimeRespecting(base).timeRespecting());
    assertEquals(base, options.withTimeRespecting(base).withVectorCapacity(4096).timeRespecting());
    assertEquals(3, base.withSourceBatch(3).sourceBatch());
    for (int sources : new int[] {-1, (1 << 16) + 1}) {
      IllegalArgumentException failure =
          assertThrows(IllegalArgumentException.class, () -> base.withSourceBatch(sources));
      assertEquals("sourceBatch outside [0, 65536]: " + sources, failure.getMessage());
    }
    IllegalArgumentException failure =
        assertThrows(IllegalArgumentException.class, () -> base.withDominance(true));
    assertEquals("dominance needs resultForms", failure.getMessage());
    assertEquals(
        false, ExecutionOptions.TimeRespectingSettings.DEFAULTS.withResultForms(false).dominance());
  }
}
