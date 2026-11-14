package io.github.semyonsinchenko.ladybug4j.benchmark;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The JIT facts of one fork (change 124.11, design D4). */
class JitFactsTest {

  private static final String KERNEL = "io.example.LessThanInt64Kernel::denseUF";
  private static final String HELPER = "io.example.Validity::loadWord";

  @Test
  void aMethodCompiledAtTheTopTierMoreThanTenTimesIsAStorm() {
    JitFacts facts = new JitFacts();
    long id = 0;
    facts.addCompilation(id++, KERNEL, 3);
    for (int i = 0; i <= JitFacts.STORM_COMPILATIONS; i++) {
      facts.addCompilation(id++, KERNEL, 4);
      facts.addDeoptimization(HELPER, "profile_predicate");
    }
    for (int i = 0; i < JitFacts.STORM_COMPILATIONS; i++) {
      facts.addCompilation(id++, HELPER, 4);
    }
    facts.addDeoptimization(KERNEL, "unstable_if");
    Map<String, Object> json = facts.toJson();
    assertEquals(12L, json.get("deoptimizationCount"));
    List<Map<String, Object>> storm = list(json.get("recompilationStorm"));
    assertEquals(1, storm.size(), "ten top-tier compilations are not a storm: " + storm);
    assertEquals(KERNEL, storm.get(0).get("method"));
    assertEquals(12, storm.get(0).get("count"));
    assertEquals(11, storm.get(0).get("topTierCount"));
    List<Map<String, Object>> deoptimizations = list(json.get("deoptimizations"));
    assertEquals(
        Map.of("method", HELPER, "reason", "profile_predicate", "count", 11),
        deoptimizations.get(0),
        "the most frequent first");
    assertEquals(KERNEL, list(json.get("compilations")).get(0).get("method"));
  }

  @Test
  void listsKeepTheTwentyMostFrequentAndFailuresNameTheirMethod() {
    JitFacts facts = new JitFacts();
    for (int m = 0; m < 30; m++) {
      for (int i = 0; i <= m; i++) {
        facts.addCompilation(1000L * m + i, "M" + m, 2);
        facts.addDeoptimization("M" + m, "class_check");
      }
    }
    // A failure may precede its compilation in the recording.
    facts.addFailure(29_000L, "out of virtual registers in LIR generator");
    facts.addFailure(-1L, "concurrent class loading");
    Map<String, Object> json = facts.toJson();
    List<Map<String, Object>> compilations = list(json.get("compilations"));
    assertEquals(JitFacts.LISTED, compilations.size());
    assertEquals("M29", compilations.get(0).get("method"));
    assertEquals(0, compilations.get(0).get("topTierCount"));
    assertEquals(JitFacts.LISTED, list(json.get("deoptimizations")).size());
    assertEquals(2L, json.get("failureCount"));
    List<Map<String, Object>> failures = list(json.get("failures"));
    assertEquals("M29", failures.get(0).get("method"));
    assertEquals("out of virtual registers in LIR generator", failures.get(0).get("message"));
    assertNull(failures.get(1).get("method"), "no compilation carries the id");
    assertTrue(list(json.get("recompilationStorm")).isEmpty());
  }

  @SuppressWarnings("unchecked")
  private static List<Map<String, Object>> list(Object value) {
    return (List<Map<String, Object>>) value;
  }
}
