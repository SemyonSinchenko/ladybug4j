package io.github.semyonsinchenko.ladybug4j.expression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.testing.ForkedJvm;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Hot kernel loops keep rare paths out of the loop: in a fresh JVM, the steady-state dense loops of
 * representative kernels deoptimize no kernel method or bitmap helper more than twice after
 * warm-up. The bound is loose on purpose: it catches a recompilation storm - a trap that fires
 * again after every recompilation - not a single trap, and it counts events, not timings. The child
 * compiles in the foreground ({@code -Xbatch}): a method that reaches a compilation threshold waits
 * for its compiled code, so every compilation and every trap happens at the same invocation count
 * however busy the machine is. With background compilation, a busy machine delayed compilations
 * past the fixed warm-up and their first traps were counted as steady state.
 */
@Tag("slow")
class KernelJitStabilityTest {

  private static final int MAX_DEOPTIMIZATIONS = 2;

  @Test
  void steadyStateKernelLoopsDoNotDeoptimizeRepeatedly() throws Exception {
    ForkedJvm.Outcome outcome =
        ForkedJvm.run(
            KernelJitGuard.class,
            List.of(
                "-Xbatch",
                "--add-modules=jdk.incubator.vector",
                "--enable-native-access=ALL-UNNAMED"),
            List.of(),
            120);
    assertEquals(0, outcome.exitValue(), outcome.output());
    assertTrue(outcome.output().contains("DONE"), outcome.output());
    List<String> storms = new ArrayList<>();
    for (String line : outcome.output().split("\n")) {
      if (line.startsWith("DEOPT ") && Integer.parseInt(line.split(" ")[1]) > MAX_DEOPTIMIZATIONS) {
        storms.add(line);
      }
    }
    assertTrue(storms.isEmpty(), "repeated deoptimizations after warm-up:\n" + outcome.output());
  }
}
