package io.github.semyonsinchenko.ladybug4j.function.row;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.testing.ForkedJvm;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Every fixed-width order-key encoder compiles at every JIT tier (change 132.2). The single encoder
 * of all widths failed C1's profiling tier ("out of virtual registers in linear scan") in every
 * LDBC fork that sorted, so it reached C2 only at random, and those queries settled into a slow
 * steady state in a random share of JVMs (q17 2.4 against 14 ms per fork). The child runs with that
 * tier as the top one, where the failure is certain.
 */
class OrderKeyJitTest {

  @Test
  void everyOrderKeyEncoderCompilesAtTheProfilingTier() throws Exception {
    ForkedJvm.Outcome outcome =
        ForkedJvm.run(
            OrderKeyJitGuard.class,
            List.of("--enable-native-access=ALL-UNNAMED", "-XX:TieredStopAtLevel=3"),
            List.of(),
            120);
    assertEquals(0, outcome.exitValue(), outcome.output());
    assertTrue(outcome.output().contains("DONE"), outcome.output());
    assertFalse(outcome.output().contains("FAILED "), outcome.output());
  }
}
