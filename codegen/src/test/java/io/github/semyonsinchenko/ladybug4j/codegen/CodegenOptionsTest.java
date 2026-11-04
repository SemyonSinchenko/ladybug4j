package io.github.semyonsinchenko.ladybug4j.codegen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/** The adaptive options and their validation (design D7). */
class CodegenOptionsTest {

  @Test
  void theDefaultsNameTheChange104TieringPolicy() {
    CodegenOptions options = CodegenOptions.defaults();
    assertEquals(CodegenOptions.Mode.INTERPRETED, options.mode(), "interpreted stays the default");
    assertEquals(CodegenOptions.DEFAULT_ADAPTIVE_BATCH_THRESHOLD, options.adaptiveBatchThreshold());
    assertEquals(10_000, options.adaptiveBatchThreshold());
    assertEquals(1, options.compileThreads());
    assertEquals(16, options.compileQueueCapacity());
  }

  @Test
  void adaptiveModeIsSelectable() {
    assertEquals(
        CodegenOptions.Mode.ADAPTIVE,
        CodegenOptions.defaults().withMode(CodegenOptions.Mode.ADAPTIVE).mode());
  }

  @Test
  void nonPositiveAdaptiveValuesAreRejected() {
    CodegenOptions options = CodegenOptions.defaults();
    assertThrows(IllegalArgumentException.class, () -> options.withAdaptiveBatchThreshold(0));
    assertThrows(IllegalArgumentException.class, () -> options.withCompileThreads(0));
    assertThrows(IllegalArgumentException.class, () -> options.withCompileQueueCapacity(0));
    assertThrows(IllegalArgumentException.class, () -> options.withAdaptiveBatchThreshold(-1));
    assertThrows(IllegalArgumentException.class, () -> options.withCompileThreads(-1));
    assertThrows(IllegalArgumentException.class, () -> options.withCompileQueueCapacity(-1));
  }

  @Test
  void withersKeepTheOtherFields() {
    CodegenOptions options =
        CodegenOptions.defaults()
            .withAdaptiveBatchThreshold(4)
            .withCompileThreads(2)
            .withCompileQueueCapacity(3);
    assertEquals(4, options.adaptiveBatchThreshold());
    assertEquals(2, options.compileThreads());
    assertEquals(3, options.compileQueueCapacity());
    assertEquals(CodegenOptions.Mode.INTERPRETED, options.mode());
  }
}
