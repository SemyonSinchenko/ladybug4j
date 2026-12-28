package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.SupportStatus;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerContracts;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassSequence;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The optimizer pass list against the native pass order recorded in the optimizer fixture manifest,
 * a native default guarded here, with one support entry per native pass.
 */
class OptimizerPassOrderTest {

  private static final List<String> REQUIRED_PLACEHOLDERS =
      List.of("UnwindDedupOptimizer", "ForeignJoinPushDownOptimizer", "OrderByPushDownOptimizer");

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
    for (io.github.semyonsinchenko.ladybug4j.optimizer.PassSequence.Step pass :
        PassSequence.nativeOrder().steps()) {
      if (!pass.nativePass()) {
        continue;
      }
      SupportEntry entry = entries.get(pass.name());
      List<String> subRules = OptimizerContracts.placeholderSubRules(pass.name());
      if (pass.status() == PassSequence.Status.PLACEHOLDER
          && entry.status() == SupportStatus.PARTIAL) {
        // CountRelTableOptimizer runs twice: basic rewrite first, degree top-k placeholder second.
        assertTrue(subRules.contains("second-run degree top-k"), pass.name());
        continue;
      }
      assertEquals(pass.status().name(), entry.status().name(), pass.name());
      assertEquals(entry.status() == SupportStatus.PARTIAL, !subRules.isEmpty(), pass.name());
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
    // The group-key predicate pushdown is implemented.
    assertEquals(
        SupportStatus.IMPLEMENTED, entries.get("GroupKeyPredicatePushDownOptimizer").status());
    // The aggregate-key dependency pass is implemented.
    assertEquals(SupportStatus.IMPLEMENTED, entries.get("AggKeyDependencyOptimizer").status());
    // The correlated-subquery unnest solver is implemented.
    assertEquals(SupportStatus.IMPLEMENTED, entries.get("CorrelatedSubqueryUnnestSolver").status());
  }
}
