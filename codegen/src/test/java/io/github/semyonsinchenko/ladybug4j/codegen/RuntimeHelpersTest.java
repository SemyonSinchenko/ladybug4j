package io.github.semyonsinchenko.ladybug4j.codegen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.codegen.runtime.DateOps;
import io.github.semyonsinchenko.ladybug4j.codegen.runtime.StageConstants;
import io.github.semyonsinchenko.ladybug4j.codegen.runtime.StageFrame;
import io.github.semyonsinchenko.ladybug4j.codegen.runtime.StringOps;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluationException;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluator;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluators;
import io.github.semyonsinchenko.ladybug4j.expression.SourceRef;
import io.github.semyonsinchenko.ladybug4j.function.string.StringEncodingFact;
import io.github.semyonsinchenko.ladybug4j.function.string.StringKernelPolicy;
import io.github.semyonsinchenko.ladybug4j.function.string.TestStringPolicies;
import io.github.semyonsinchenko.ladybug4j.function.string.Utf8Constant;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The generated-stage runtime: frame, constants, date conversion, and string dispatch (D5, D6). */
class RuntimeHelpersTest {

  @Test
  void resettingTheFrameBetweenBatchesAllocatesNothing() {
    StageFrame frame = new StageFrame(4, 2, 32, 2, 2, 2, 4, 1, 3);
    long bytes =
        AllocationBudget.bytesPerIteration(
            2_000,
            1_000,
            () -> {
              frame.resetResults();
              long[] mask = frame.mask[0];
              for (int w = 0; w < mask.length; w++) {
                mask[w] = -1L;
              }
              frame.end[0] = 2048;
              frame.dense[0] = true;
            });
    assertEquals(0, bytes);
  }

  @Test
  void dateOpsRaisesTheScalarEngineExceptionAndMessage() {
    String bad = "2010-13-45";
    SourceRef source = TestRegions.source("DATE(x)");
    var description =
        new io.github.semyonsinchenko.ladybug4j.expression.ExpressionDescription.Function(
            TestRegions.call("DATE", TestRegions.string(bad)).overload(),
            TestRegions.call("DATE", TestRegions.string(bad)).kernel(),
            List.of(TestRegions.string(bad)),
            io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId.DATE,
            source);
    ExpressionEvaluationException scalar;
    try (MemoryScope scope = MemoryScope.create("dates", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(1L << 20, new MemoryMetrics());
      try (ExpressionEvaluator evaluator =
          ExpressionEvaluators.create(description, List.of(), governor, scope)) {
        scalar = assertThrows(ExpressionEvaluationException.class, evaluator::evaluate);
      }
    }
    List<Object> slots = new ArrayList<>();
    slots.add(source);
    StageConstants constants = new StageConstants(slots);
    byte[] bytes = bad.getBytes(StandardCharsets.UTF_8);
    ExpressionEvaluationException generated =
        assertThrows(
            ExpressionEvaluationException.class,
            () -> DateOps.parse(MemorySegment.ofArray(bytes), 0, bytes.length, 0, constants, 0));
    assertEquals(scalar.getClass(), generated.getClass());
    assertEquals(scalar.getMessage(), generated.getMessage());
    assertEquals(scalar.nativeMessage(), generated.nativeMessage());
    assertEquals(scalar.row(), generated.row());
    assertEquals(scalar.source(), generated.source());
    byte[] good = "2010-01-01".getBytes(StandardCharsets.UTF_8);
    assertEquals(
        io.github.semyonsinchenko.ladybug4j.function.scalar.DateParser.parse(good),
        DateOps.parse(MemorySegment.ofArray(good), 0, good.length, 0, constants, 0));
  }

  @Test
  void stringOpsTakesThePathTheStringKernelPolicyDecides() {
    StringKernelPolicy.MachineFacts machine = StringKernelPolicy.currentMachineFacts();
    Utf8Constant jamaica = TestRegions.utf8("Jamaica");
    try (Arena arena = Arena.ofConfined()) {
      int rows = 16;
      MemorySegment offsets = arena.allocate((rows + 1) * 4L);
      for (int row = 0; row <= rows; row++) {
        offsets.set(
            ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN), row * 4L, row * 7);
      }
      MemorySegment validity = arena.allocate(8);
      for (StringKernelPolicy policy :
          List.of(
              new StringKernelPolicy(),
              StringKernelPolicy.scalarEverywhere(),
              TestStringPolicies.vectorFor(machine, StringKernelPolicy.Operation.EQUALS))) {
        for (SelectionForm form : SelectionForm.values()) {
          for (StringEncodingFact fact :
              List.of(StringEncodingFact.ASCII, StringEncodingFact.UNKNOWN)) {
            StringOps ops = new StringOps(policy, machine);
            boolean vector =
                ops.vectorPath(
                    StringKernelPolicy.Operation.EQUALS,
                    offsets,
                    validity,
                    0,
                    false,
                    rows,
                    form,
                    rows,
                    rows,
                    fact,
                    jamaica);
            StringKernelPolicy.Decision decision =
                policy.decide(
                    machine,
                    StringKernelPolicy.Operation.EQUALS,
                    7,
                    jamaica.length(),
                    form,
                    100,
                    0,
                    fact,
                    jamaica.encodingFact());
            assertEquals(decision.path() == StringKernelPolicy.Path.VECTOR, vector);
            assertTrue(ops.metrics().snapshot().decisionReason().startsWith(decision.reason()));
          }
        }
      }
      StringOps vectorOps =
          new StringOps(
              TestStringPolicies.vectorFor(machine, StringKernelPolicy.Operation.EQUALS), machine);
      assertTrue(
          vectorOps.vectorPath(
              StringKernelPolicy.Operation.EQUALS,
              offsets,
              validity,
              0,
              false,
              rows,
              SelectionForm.ALL,
              rows,
              rows,
              StringEncodingFact.ASCII,
              jamaica));
      assertFalse(
          vectorOps.vectorPath(
              StringKernelPolicy.Operation.EQUALS,
              offsets,
              validity,
              0,
              false,
              rows,
              SelectionForm.INDEXED,
              rows,
              rows,
              StringEncodingFact.ASCII,
              jamaica),
          "an indexed selection keeps scalar row order");
    }
  }

  @Test
  void stringEqualityComparesLengthsBeforeBytes() {
    MemorySegment left = MemorySegment.ofArray("Jamaica".getBytes(StandardCharsets.UTF_8));
    MemorySegment right = MemorySegment.ofArray("Jamaicans".getBytes(StandardCharsets.UTF_8));
    assertFalse(StringOps.equalsBytes(false, left, 0, 7, right, 0, 9));
    assertTrue(StringOps.equalsBytes(false, left, 0, 7, right, 0, 7));
    assertTrue(StringOps.equalsBytes(true, left, 0, 7, right, 0, 7));
    assertTrue(StringOps.containsBytes(true, right, 0, 9, left, 0, 7));
    assertTrue(StringOps.compareBytes(left, 0, 7, right, 0, 9) < 0);
  }
}
