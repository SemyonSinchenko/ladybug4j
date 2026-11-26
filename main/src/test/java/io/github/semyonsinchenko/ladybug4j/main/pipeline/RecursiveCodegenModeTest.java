package io.github.semyonsinchenko.ladybug4j.main.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.main.testing.BenchmarkData;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Change 111 design D9: a recursive extend's relationship step always runs the build-time kernels,
 * so its results are identical in interpreted, eager, tiered, adaptive and verify modes, and the
 * code generation report names the edge step as build-time kernels in each.
 */
class RecursiveCodegenModeTest {

  private static final String QUERY =
      "MATCH (p:Person)-[e:studyAt*1..3 (r, n | WHERE r.classYear > 2000)]->(o:Organisation) "
          + "WHERE p.ID = 1000007 RETURN count(*);";

  private static final InMemoryStorage STORAGE = BenchmarkData.standard();

  @Test
  void edgeStepRunsBuildTimeKernelsInEveryMode() {
    List<List<List<Object>>> results = new ArrayList<>();
    CodegenOptions.Mode[] modes = {
      CodegenOptions.Mode.INTERPRETED,
      CodegenOptions.Mode.EAGER,
      CodegenOptions.Mode.TIERED,
      CodegenOptions.Mode.ADAPTIVE
    };
    for (CodegenOptions.Mode mode : modes) {
      results.add(runInMode(CodegenOptions.defaults().withMode(mode)));
    }
    results.add(
        runInMode(CodegenOptions.defaults().withMode(CodegenOptions.Mode.EAGER).withVerify(true)));
    assertTrue(
        (Long) results.getFirst().getFirst().getFirst() > 0,
        "person 1000007 studies somewhere after 2000: " + results.getFirst());
    for (int i = 1; i < results.size(); i++) {
      assertEquals(results.getFirst(), results.get(i), "mode " + i);
    }
  }

  private static List<List<Object>> runInMode(CodegenOptions options) {
    InMemoryQueries.Outcome outcome =
        InMemoryQueries.execute(
            STORAGE,
            InMemoryStatistics.of(STORAGE),
            QUERY,
            ExecutionOptions.withThreads(1),
            options);
    assertTrue(
        outcome.codegenReport().contains("EDGE STEP build-time kernels"),
        options.mode() + " report:\n" + outcome.codegenReport());
    return outcome.rows();
  }
}
