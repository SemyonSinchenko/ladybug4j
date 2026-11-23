package io.github.semyonsinchenko.ladybug4j.main.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.codegen.CodegenBackend;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.codegen.StatementStages;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.TaskScheduler;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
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

  private static PipelineFixture fixture;

  @BeforeAll
  static void open() {
    fixture = PipelineFixture.benchmark();
  }

  @AfterAll
  static void close() {
    fixture.close();
  }

  @Test
  void edgeStepRunsBuildTimeKernelsInEveryMode() {
    PhysicalPlan plan = fixture.map(QUERY);
    List<List<List<Object>>> results = new ArrayList<>();
    CodegenOptions.Mode[] modes = {
      CodegenOptions.Mode.INTERPRETED,
      CodegenOptions.Mode.EAGER,
      CodegenOptions.Mode.TIERED,
      CodegenOptions.Mode.ADAPTIVE
    };
    for (CodegenOptions.Mode mode : modes) {
      results.add(runInMode(plan, CodegenOptions.defaults().withMode(mode)));
    }
    results.add(
        runInMode(
            plan, CodegenOptions.defaults().withMode(CodegenOptions.Mode.EAGER).withVerify(true)));
    for (int i = 1; i < results.size(); i++) {
      assertEquals(results.getFirst(), results.get(i), "mode " + i);
    }
  }

  private static List<List<Object>> runInMode(PhysicalPlan plan, CodegenOptions options) {
    CodegenBackend backend = new CodegenBackend(options);
    try {
      StatementStages stages = backend.prepare(plan);
      assertTrue(
          stages.explain().contains("EDGE STEP build-time kernels"),
          options.mode() + " report:\n" + stages.explain());
      MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
      try (TaskScheduler scheduler = TaskScheduler.create(2)) {
        PipelineFixture.Run run =
            fixture.execute(
                plan,
                ExecutionOptions.withThreads(1),
                governor,
                scheduler,
                stages.bindingsForExecution());
        return run.rows();
      } finally {
        governor.close();
      }
    } finally {
      PipelineFixture.closeBackend(backend);
    }
  }
}
