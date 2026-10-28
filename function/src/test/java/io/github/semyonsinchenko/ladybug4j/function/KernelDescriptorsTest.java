package io.github.semyonsinchenko.ladybug4j.function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class KernelDescriptorsTest {

  @Test
  void everyImplementedOverloadHasExactlyOneMatchingDescriptor() {
    Set<KernelDescriptor> used = new HashSet<>();
    int overloads = 0;
    for (FunctionDescriptor function : FunctionRegistry.builtIn().descriptors()) {
      for (FunctionOverload overload : function.overloads()) {
        if (!overload.isImplemented()) {
          continue;
        }
        overloads++;
        KernelDescriptor descriptor =
            KernelDescriptors.forOverload(overload)
                .orElseThrow(() -> new AssertionError("no descriptor for " + overload));
        long exact =
            KernelDescriptors.all().stream()
                .filter(d -> d.implementation() == descriptor.implementation())
                .filter(d -> d.inputTypes().equals(descriptor.inputTypes()))
                .count();
        assertEquals(1, exact, overload.toString());
        assertEquals(overload.nullRule(), descriptor.nullRule(), overload.toString());
        assertEquals(overload.errorBehavior(), descriptor.errorBehavior(), overload.toString());
        assertEquals(overload.sideEffect(), descriptor.sideEffect(), overload.toString());
        assertEquals(overload.vectorCapability(), descriptor.capability(), overload.toString());
        assertEquals(overload.codegenAbiVersion(), descriptor.templateAbiVersion());
        assertEquals(overload.returnType().physicalType(), descriptor.outputType());
        used.add(descriptor);
      }
    }
    assertTrue(overloads > 30);
    assertEquals(Set.copyOf(KernelDescriptors.all()), used, "descriptors without an overload");
  }

  @Test
  void anyTypedDescriptorsMatchEveryPhysicalType() {
    KernelDescriptor isNotNull =
        KernelDescriptors.lookup(ScalarImplementation.IS_NOT_NULL, List.of(PhysicalTypeId.STRING))
            .orElseThrow();
    assertEquals(List.of(PhysicalTypeId.ANY), isNotNull.inputTypes());
    assertTrue(
        KernelDescriptors.lookup(
                ScalarImplementation.EQUALS, List.of(PhysicalTypeId.DOUBLE, PhysicalTypeId.DOUBLE))
            .isEmpty());
  }

  @Test
  void anotherAggregateDoesNotBorrowTheCountDescriptor() {
    FunctionOverload sum =
        new FunctionOverload(
            "SUM",
            List.of(LogicalTypeId.INT64),
            LogicalTypeId.INT64,
            false,
            NullRule.IGNORE_NULLS,
            Determinism.DETERMINISTIC,
            SideEffect.NONE,
            ErrorBehavior.NEVER,
            ScalarImplementation.AGGREGATE,
            VectorCapability.SCALAR_ONLY,
            FunctionOverload.CODEGEN_ABI_VERSION);
    assertTrue(KernelDescriptors.forOverload(sum).isEmpty());
  }

  /** A semantic change to a kernel must bump its version here, visibly. */
  @Test
  void kernelVersionsArePinned() {
    StringBuilder actual = new StringBuilder();
    for (KernelDescriptor descriptor : KernelDescriptors.all()) {
      actual
          .append(descriptor.implementation())
          .append(descriptor.inputTypes())
          .append(" -> v")
          .append(descriptor.kernelVersion())
          .append('\n');
    }
    StringBuilder expected = new StringBuilder();
    for (String comparison :
        List.of(
            "EQUALS",
            "NOT_EQUALS",
            "LESS_THAN",
            "LESS_THAN_EQUALS",
            "GREATER_THAN",
            "GREATER_THAN_EQUALS")) {
      for (String type : List.of("BOOL", "INT64", "INT32", "STRING", "INTERNAL_ID")) {
        expected.append(comparison).append("[" + type + ", " + type + "] -> v1\n");
      }
    }
    expected
        .append("AND[BOOL, BOOL] -> v1\n")
        .append("IS_NOT_NULL[ANY] -> v1\n")
        .append("CONTAINS[STRING, STRING] -> v1\n")
        .append("TO_DATE[STRING] -> v1\n")
        .append("AGGREGATE[BOOL] -> v1\n")
        .append("AGGREGATE[INT64] -> v1\n")
        .append("AGGREGATE[INT32] -> v1\n")
        .append("AGGREGATE[STRING] -> v1\n")
        .append("AGGREGATE[INTERNAL_ID] -> v1\n")
        .append("AGGREGATE[] -> v1\n");
    assertEquals(expected.toString(), actual.toString());
  }
}
