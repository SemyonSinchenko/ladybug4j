package io.github.semyonsinchenko.ladybug4j.spike.exec;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.lang.foreign.Arena;
import java.lang.management.ManagementFactory;
import java.util.stream.Stream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Steady-state batches allocate zero heap bytes in every variant, measured with the per-thread
 * allocation counter after a warm-up long enough for C2 to compile the loops.
 */
class AllocationBudgetTest {
  private static final int WARMUP_BATCHES = 20_000;
  private static final int MEASURED_BATCHES = 2_000;

  static Stream<Arguments> cases() {
    Stream.Builder<Arguments> cases = Stream.builder();
    for (String cell :
        new String[] {
          "arith:INT64:d4:s100:n10:all:cache:e0",
          "filter:DEC64:d4:s10:n0:idx:cache:e0",
          "conj:INT64:d3:s10:n0:bits:cache:e0",
          "case:INT64:d3:s100:n10:all:cache:e0",
          "classB:DEC64:d0:s100:n0:all:cache:e0",
          "csr:DEC64:d0:s10:n10:idx:cache:e0",
          "probe:DEC64:d0:s100:n0:all:cache:e0",
          "lin:INT64:d4:s100:n10:mix:cache:e0"
        }) {
      for (Variant variant : Variant.values()) {
        cases.add(Arguments.of(cell, variant));
      }
    }
    return cases.build();
  }

  @Tag("allocation")
  @ParameterizedTest
  @MethodSource("cases")
  void steadyStateBatchesAllocateNothing(String cell, Variant variant) {
    com.sun.management.ThreadMXBean threads =
        (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    try (Arena arena = Arena.ofShared()) {
      Grid.Dataset data = Grid.build(cell, arena, 1L << 20, 0, Grid.BATCH_ROWS);
      if (!variant.supports(data.stage())) {
        return;
      }
      Column out =
          data.stage().kind() == Stage.Kind.PROJECT
              ? Column.allocate(
                  arena, data.stage().expr().type(), data.stage().expr().scale(), 0, 2048)
              : null;
      Output output = new Output(Grid.BATCH_ROWS, out);
      Evaluator evaluator = variant.compile(data.stage(), KernelForm.CALL, arena, 2048);
      Batch[] batches = data.batches();
      long sink = 0;
      for (int i = 0; i < WARMUP_BATCHES; i++) {
        sink += evaluator.run(batches[i % batches.length], output);
      }
      long thread = Thread.currentThread().threadId();
      long before = threads.getThreadAllocatedBytes(thread);
      for (int i = 0; i < MEASURED_BATCHES; i++) {
        sink += evaluator.run(batches[i % batches.length], output);
      }
      long allocated = threads.getThreadAllocatedBytes(thread) - before;
      assertEquals(0, allocated, cell + " " + variant + " allocated bytes (sink " + sink + ")");
    }
  }
}
