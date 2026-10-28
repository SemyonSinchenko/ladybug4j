package io.github.semyonsinchenko.ladybug4j.codegen;

import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.call;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.filter;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.ref;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.region;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.string;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.function.string.StringEncodingFact;
import io.github.semyonsinchenko.ladybug4j.function.string.StringKernelMetrics;
import io.github.semyonsinchenko.ladybug4j.function.string.StringKernelPolicy;
import io.github.semyonsinchenko.ladybug4j.function.string.TestStringPolicies;
import io.github.semyonsinchenko.ladybug4j.processor.ExpressionStageRegion;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorLocalState;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.RegionHarness;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

/** The string template takes the stage-08 path the string-kernel policy decides (design D6). */
class StringTemplatePathTest {

  private static int[] survivors(RegionHarness.Bench bench) {
    SelectionVector selection = bench.worker().chunk(0).state().selection();
    return io.github.semyonsinchenko.ladybug4j.common.testing.TestVectors.positions(selection);
  }

  private static StringKernelMetrics.Snapshot run(
      ExpressionStageRegion region,
      RegionHarness.Batch batch,
      StringKernelPolicy policy,
      StringEncodingFact fact,
      int[] expected) {
    RegionCompilation compiled = TestStages.compile(region, SpeciesPolicy.current());
    GeneratedRegionStage stage =
        new GeneratedRegionStage(
            compiled.ir,
            compiled.partition,
            compiled.stage.stage,
            CodegenOptions.DEFAULT_DENSE_THRESHOLD,
            policy,
            StringKernelPolicy.currentMachineFacts(),
            facts(compiled.ir, fact));
    RegionHarness.Spec spec =
        new RegionHarness.Spec(region, GeneratedRegionStateTest.CHUNKS, List.of(batch), List.of());
    try (RegionHarness.Bench bench = RegionHarness.bench(spec, 0);
        GeneratedRegionState state =
            new GeneratedRegionState(stage, bench.worker(), bench.input(), true)) {
      assertTrue(state.getNextTuple());
      assertEquals(
          java.util.Arrays.toString(expected), java.util.Arrays.toString(survivors(bench)));
      assertTrue(bench.worker().profile().get(QueryProfile.Metric.ISLAND_ROWS, 1) > 0);
      StringKernelMetrics.Snapshot metrics = state.strings().metrics().snapshot();
      // The execution profile carries the same path rows as the worker's string counters.
      assertEquals(
          metrics.vectorRows(),
          bench.worker().profile().get(QueryProfile.Metric.STRING_VECTOR_ROWS, 1));
      assertEquals(
          metrics.scalarRows(),
          bench.worker().profile().get(QueryProfile.Metric.STRING_SCALAR_ROWS, 1));
      return metrics;
    }
  }

  /** {@code fact} for the string column, input 0, and no declared fact for the others. */
  private static StringEncodingFact[] facts(StageIR ir, StringEncodingFact fact) {
    StringEncodingFact[] facts = new StringEncodingFact[ir.columns().size()];
    java.util.Arrays.fill(facts, StringEncodingFact.UNKNOWN);
    facts[0] = fact;
    return facts;
  }

  private static int[] scalar(ExpressionStageRegion region, RegionHarness.Batch batch) {
    RegionHarness.Spec spec =
        new RegionHarness.Spec(region, GeneratedRegionStateTest.CHUNKS, List.of(batch), List.of());
    try (RegionHarness.Bench bench = RegionHarness.bench(spec, 0);
        OperatorLocalState state = bench.scalarState()) {
      assertTrue(state.getNextTuple());
      return survivors(bench);
    }
  }

  private static RegionHarness.Batch batch(String[] words) {
    RegionHarness.Batch batch =
        TestStages.batch(
            new Random(4), GeneratedRegionStateTest.CHUNKS, 512, 0, SelectionForm.ALL, 100, 0);
    Object[] names = batch.chunks().getFirst().values()[1];
    for (int row = 0; row < names.length; row++) {
      names[row] = words[row % words.length];
    }
    return batch;
  }

  @Test
  void anAsciiConfirmedEqualityTakesTheVectorPathUnderAVectorPolicy() {
    ExpressionStageRegion region =
        region(filter(1, call("EQUALS", ref(LogicalTypeId.STRING, 0, 1), string("Jamaica")), 0));
    RegionHarness.Batch batch = batch(new String[] {"Jamaica", "Jamaicans", "jamaica", "x", ""});
    int[] expected = scalar(region, batch);
    assertTrue(expected.length > 0);
    StringKernelPolicy vector =
        TestStringPolicies.vectorFor(
            StringKernelPolicy.currentMachineFacts(), StringKernelPolicy.Operation.EQUALS);
    StringKernelMetrics.Snapshot ascii =
        run(region, batch, vector, StringEncodingFact.ASCII, expected);
    assertTrue(ascii.vectorRows() > 0, ascii.toString());
    assertEquals(0, ascii.scalarRows(), ascii.toString());
    StringKernelMetrics.Snapshot unconfirmed =
        run(region, batch, vector, StringEncodingFact.UNKNOWN, expected);
    assertEquals(0, unconfirmed.vectorRows(), unconfirmed.toString());
    assertTrue(
        unconfirmed.decisionReason().contains("not confirmed ASCII"), unconfirmed.toString());
    StringKernelMetrics.Snapshot conservative =
        run(region, batch, new StringKernelPolicy(), StringEncodingFact.ASCII, expected);
    assertEquals(0, conservative.vectorRows(), "the checked-in policy keeps scalar");
  }

  @Test
  void nonAsciiContainmentTakesTheStage08RoutingAndEqualsScalar() {
    ExpressionStageRegion region =
        region(filter(1, call("CONTAINS", ref(LogicalTypeId.STRING, 0, 1), string("é")), 0));
    RegionHarness.Batch batch = batch(new String[] {"café", "cafe", "éa", "日本é", "x"});
    int[] expected = scalar(region, batch);
    assertTrue(expected.length > 0);
    StringKernelPolicy vector =
        TestStringPolicies.vectorFor(
            StringKernelPolicy.currentMachineFacts(), StringKernelPolicy.Operation.CONTAINS);
    StringKernelMetrics.Snapshot snapshot =
        run(region, batch, vector, StringEncodingFact.VALID_UTF8_NON_ASCII, expected);
    assertEquals(0, snapshot.vectorRows(), snapshot.toString());
    assertTrue(snapshot.scalarRows() > 0, snapshot.toString());
  }
}
