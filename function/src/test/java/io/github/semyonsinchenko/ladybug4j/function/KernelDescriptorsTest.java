package io.github.semyonsinchenko.ladybug4j.function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ErrorSink;
import io.github.semyonsinchenko.ladybug4j.function.kernel.KernelBodies;
import java.lang.foreign.MemorySegment;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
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
        assertEquals(overload.codegenAbiVersion(), descriptor.kernelAbiVersion());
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
  void eachAggregateResolvesItsOwnDescriptor() {
    FunctionRegistry registry = FunctionRegistry.builtIn();
    KernelDescriptor count =
        KernelDescriptors.forOverload(
                registry
                    .lookup("COUNT")
                    .orElseThrow()
                    .matchAggregate(List.of(LogicalTypeId.INT64), false))
            .orElseThrow();
    KernelDescriptor sum =
        KernelDescriptors.forOverload(
                registry
                    .lookup("SUM")
                    .orElseThrow()
                    .matchAggregate(List.of(LogicalTypeId.INT64), false))
            .orElseThrow();
    assertEquals(ScalarImplementation.COUNT, count.implementation());
    assertEquals(PhysicalTypeId.INT64, count.outputType());
    assertEquals(ScalarImplementation.SUM, sum.implementation());
    assertEquals(PhysicalTypeId.INT128, sum.outputType());
    assertEquals(ErrorBehavior.OVERFLOW, sum.errorBehavior());
    KernelDescriptor minDate =
        KernelDescriptors.forOverload(
                registry
                    .lookup("MIN")
                    .orElseThrow()
                    .matchAggregate(List.of(LogicalTypeId.DATE), true))
            .orElseThrow();
    assertEquals(List.of(PhysicalTypeId.INT32), minDate.inputTypes());
    assertEquals(PhysicalTypeId.INT32, minDate.outputType());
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
        .append("COUNT[BOOL] -> v1\n")
        .append("COUNT[INT64] -> v1\n")
        .append("COUNT[INT32] -> v1\n")
        .append("COUNT[STRING] -> v1\n")
        .append("COUNT[INTERNAL_ID] -> v1\n")
        .append("COUNT[] -> v1\n")
        .append("SUM[INT64] -> v1\n")
        .append("AVG[INT64] -> v1\n");
    for (String minOrMax : List.of("MIN", "MAX")) {
      for (String type : List.of("BOOL", "INT64", "INT32", "STRING")) {
        expected.append(minOrMax).append("[" + type + "] -> v1\n");
      }
    }
    expected.append("bodies=8056f87122096550048f73832a8dd4098d920ff0aa786ff2ff9d6daf4235eeee\n");
    actual.append("bodies=").append(KernelBodies.FINGERPRINT).append('\n');
    assertEquals(expected.toString(), actual.toString());
  }

  /** Every named definition exists with the D1 parameter list and the descriptor's return type. */
  @Test
  void everyDescriptorNamesAnExistingDefinition() throws Exception {
    for (KernelDescriptor descriptor : KernelDescriptors.all()) {
      if (descriptor.definition().isNone()) {
        continue;
      }
      Class<?> owner =
          Class.forName(
              "io.github.semyonsinchenko.ladybug4j.function.kernel."
                  + descriptor.definition().owner());
      List<Class<?>> parameters = new ArrayList<>();
      if (descriptor.nullRule() == NullRule.NEVER_NULL_INPUT_SENSITIVE) {
        parameters.add(boolean.class);
      } else {
        for (PhysicalTypeId type : descriptor.inputTypes()) {
          switch (type) {
            case BOOL -> parameters.add(boolean.class);
            case INT64 -> parameters.add(long.class);
            case INT32 -> parameters.add(int.class);
            case STRING -> {
              parameters.add(MemorySegment.class);
              parameters.add(long.class);
              parameters.add(int.class);
            }
            case INTERNAL_ID -> {
              parameters.add(long.class);
              parameters.add(long.class);
            }
            case ANY -> throw new AssertionError("ANY input outside IS_NOT_NULL: " + descriptor);
            case INT16,
                INT8,
                UINT64,
                UINT32,
                UINT16,
                UINT8,
                INT128,
                DOUBLE,
                FLOAT,
                INTERVAL,
                ALP_EXCEPTION_FLOAT,
                ALP_EXCEPTION_DOUBLE,
                UINT128,
                JSON,
                LIST,
                ARRAY,
                STRUCT,
                POINTER ->
                throw new AssertionError("unexpected definition input type " + type);
          }
        }
      }
      if (descriptor.errorBehavior() != ErrorBehavior.NEVER) {
        parameters.add(ErrorSink.class);
      }
      Method method =
          owner.getMethod(descriptor.definition().method(), parameters.toArray(Class<?>[]::new));
      assertTrue(Modifier.isStatic(method.getModifiers()), descriptor.toString());
      assertTrue(Modifier.isPublic(method.getModifiers()), descriptor.toString());
      assertEquals(
          switch (descriptor.outputType()) {
            case BOOL -> boolean.class;
            case INT32 -> int.class;
            case INT64 -> long.class;
            case ANY,
                INT16,
                INT8,
                UINT64,
                UINT32,
                UINT16,
                UINT8,
                INT128,
                DOUBLE,
                FLOAT,
                INTERVAL,
                INTERNAL_ID,
                STRING,
                ALP_EXCEPTION_FLOAT,
                ALP_EXCEPTION_DOUBLE,
                UINT128,
                JSON,
                LIST,
                ARRAY,
                STRUCT,
                POINTER ->
                throw new AssertionError("unexpected definition output type");
          },
          method.getReturnType(),
          descriptor.toString());
    }
  }
}
