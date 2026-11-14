package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.testing.ForkedJvm;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Every generated unpack routine compiles at every JIT tier (change 124.11, design D3). A whole
 * 32-value routine of a wide width once failed C1's profiling tier ("out of virtual registers in
 * LIR generator"), so the routine never reached C2 and decoding ran about five times slower in a
 * random share of JVMs. The child runs with that tier as the top one, where the failure is certain
 * rather than a matter of the tiered policy's timing.
 */
class BlockUnpackJitTest {

  @Test
  void everyUnpackRoutineCompilesAtTheProfilingTier() throws Exception {
    ForkedJvm.Outcome outcome =
        ForkedJvm.run(
            BlockUnpackJitGuard.class,
            List.of("--enable-native-access=ALL-UNNAMED", "-XX:TieredStopAtLevel=3"),
            List.of(),
            120);
    assertEquals(0, outcome.exitValue(), outcome.output());
    assertTrue(outcome.output().contains("DONE"), outcome.output());
    assertFalse(outcome.output().contains("FAILED "), outcome.output());
  }
}
