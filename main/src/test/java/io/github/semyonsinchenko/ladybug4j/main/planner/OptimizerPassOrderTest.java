package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.SupportStatus;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerContracts;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerPass;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassSequence;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The optimizer pass list against the native pass order recorded in the optimizer fixture manifest,
 * a native default (change 135.15) guarded here, with one support entry per native pass.
 */
class OptimizerPassOrderTest {

  private static final List<String> REQUIRED_PLACEHOLDERS =
      List.of(
          "UnwindDedupOptimizer",
          "ForeignJoinPushDownOptimizer",
          "OrderByPushDownOptimizer",
          "AggKeyDependencyOptimizer");

  @SuppressWarnings("unchecked")
  @Test
  void passListMatchesTheNativeOrderOfTheManifest() {
    List<String> nativeOrder = (List<String>) NativeFixtures.optimizerManifest().get("passOrder");
    assertEquals(20, nativeOrder.size());
    assertEquals(nativeOrder, PassSequence.nativeOrder().nativePassNames());
    Map<String, SupportEntry> entries = new HashMap<>();
    for (SupportEntry entry : OptimizerContracts.passes()) {
      assertTrue(entries.put(entry.contract(), entry) == null, "one entry per pass");
    }
    assertEquals(new java.util.TreeSet<>(nativeOrder), new java.util.TreeSet<>(entries.keySet()));
    for (OptimizerPass pass : PassSequence.nativeOrder().passes()) {
      if (!pass.isNative()) {
        continue;
      }
      SupportEntry entry = entries.get(pass.nativeName());
      List<String> subRules = OptimizerContracts.placeholderSubRules(pass.nativeName());
      if (pass.status() == OptimizerPass.Status.PLACEHOLDER
          && entry.status() == SupportStatus.PARTIAL) {
        // CountRelTableOptimizer runs twice: basic rewrite first, degree top-k placeholder second.
        assertTrue(subRules.contains("second-run degree top-k"), pass.nativeName());
        continue;
      }
      assertEquals(pass.status().name(), entry.status().name(), pass.nativeName());
      assertEquals(entry.status() == SupportStatus.PARTIAL, !subRules.isEmpty(), pass.nativeName());
      for (String subRule : subRules) {
        assertTrue(entry.supportedScope().contains(subRule), entry.supportedScope());
      }
    }
    for (SupportEntry entry : OptimizerContracts.passes()) {
      if (entry.status() == SupportStatus.PARTIAL) {
        assertTrue(
            entry
                .supportedScope()
                .endsWith(
                    "; placeholder sub-rules: "
                        + String.join(
                            ", ", OptimizerContracts.placeholderSubRules(entry.contract()))),
            entry.supportedScope());
      }
    }
    for (String placeholder : REQUIRED_PLACEHOLDERS) {
      assertEquals(SupportStatus.PLACEHOLDER, entries.get(placeholder).status(), placeholder);
      assertEquals("", entries.get(placeholder).supportedScope());
    }
    // Change 115 implements the group-key predicate pushdown.
    assertEquals(
        SupportStatus.IMPLEMENTED, entries.get("GroupKeyPredicatePushDownOptimizer").status());
    // Change 116 implements the correlated-subquery unnest solver.
    assertEquals(SupportStatus.IMPLEMENTED, entries.get("CorrelatedSubqueryUnnestSolver").status());
  }
}
