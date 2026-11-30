package io.github.semyonsinchenko.ladybug4j.codegen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Duration;
import org.junit.jupiter.api.Test;

/** The adaptive options and their validation (design D7). */
class CodegenOptionsTest {

  @Test
  void theDefaultsNameTheMeasuredTimeTrigger() {
    CodegenOptions options = CodegenOptions.defaults();
    assertEquals(CodegenOptions.Mode.INTERPRETED, options.mode(), "interpreted stays the default");
    assertEquals(CodegenOptions.DEFAULT_ADAPTIVE_TIME_BUDGET, options.adaptiveTimeBudget());
    assertEquals(Duration.ofMillis(200), options.adaptiveTimeBudget());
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
  void invalidAdaptiveValuesAreRejected() {
    CodegenOptions options = CodegenOptions.defaults();
    assertThrows(
        IllegalArgumentException.class, () -> options.withAdaptiveTimeBudget(Duration.ofNanos(-1)));
    assertThrows(IllegalArgumentException.class, () -> options.withAdaptiveTimeBudget(null));
    assertThrows(IllegalArgumentException.class, () -> options.withCompileThreads(0));
    assertThrows(IllegalArgumentException.class, () -> options.withCompileQueueCapacity(0));
    assertThrows(IllegalArgumentException.class, () -> options.withCompileThreads(-1));
    assertThrows(IllegalArgumentException.class, () -> options.withCompileQueueCapacity(-1));
  }

  @Test
  void withersKeepTheOtherFields() {
    CodegenOptions options =
        CodegenOptions.defaults()
            .withAdaptiveTimeBudget(Duration.ofMillis(4))
            .withCompileThreads(2)
            .withCompileQueueCapacity(3);
    assertEquals(Duration.ofMillis(4), options.adaptiveTimeBudget());
    assertEquals(Duration.ZERO, options.withAdaptiveTimeBudget(Duration.ZERO).adaptiveTimeBudget());
    assertEquals(2, options.compileThreads());
    assertEquals(3, options.compileQueueCapacity());
    assertEquals(CodegenOptions.Mode.INTERPRETED, options.mode());
  }
}
