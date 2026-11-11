package io.github.semyonsinchenko.ladybug4j.function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
        if (overload.scalarImplementation().isList()
            || overload.scalarImplementation().isNested()) {
          // List, struct, map and union kernels are chosen by complete operand types: one per
          // element, key, or operand form.
          List<KernelDescriptor> list =
              KernelDescriptors.all().stream()
                  .filter(d -> d.implementation() == overload.scalarImplementation())
                  .filter(
                      d ->
                          overload.scalarImplementation().isVarLength()
                              || (d.inputTypes().size() == overload.parameterTypes().size()
                                  && d.inputTypes().get(0)
                                      == overload.parameterTypes().get(0).physicalType()))
                  .toList();
          assertFalse(list.isEmpty(), "no descriptor for " + overload);
          for (KernelDescriptor descriptor : list) {
            assertEquals(overload.nullRule(), descriptor.nullRule(), overload.toString());
            assertEquals(overload.errorBehavior(), descriptor.errorBehavior(), overload.toString());
            assertEquals(overload.vectorCapability(), descriptor.capability(), overload.toString());
            assertFalse(descriptor.unfusableReason().isEmpty(), descriptor.toString());
          }
          used.addAll(list);
          continue;
        }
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
    // LABEL, PATTERN_PACK and PATH_PACK are the internal descriptors: the binder's _LABEL
    // rewrite, the node/rel pattern evaluator and the path evaluator use them, name lookup never
    // reaches them, so no registered overload names them. Their internal overloads still match
    // them exactly.
    for (FunctionOverload internal :
        List.of(
            FunctionRegistry.LABEL, FunctionRegistry.PATTERN_PACK, FunctionRegistry.PATH_PACK)) {
      KernelDescriptor descriptor =
          KernelDescriptors.lookup(
                  internal.scalarImplementation(),
                  internal.parameterTypes().stream().map(LogicalTypeId::physicalType).toList())
              .orElseThrow();
      assertEquals(internal.nullRule(), descriptor.nullRule(), internal.toString());
      assertEquals(internal.errorBehavior(), descriptor.errorBehavior(), internal.toString());
      assertEquals(internal.vectorCapability(), descriptor.capability(), internal.toString());
    }
    Set<KernelDescriptor> registered = new HashSet<>(KernelDescriptors.all());
    registered.removeIf(
        d ->
            d.implementation() == ScalarImplementation.LABEL
                || d.implementation() == ScalarImplementation.PATTERN_PACK
                || d.implementation() == ScalarImplementation.PATH_PACK);
    assertEquals(Set.copyOf(registered), used, "descriptors without an overload");
  }

  @Test
  void anyTypedDescriptorsMatchEveryPhysicalType() {
    KernelDescriptor isNotNull =
        KernelDescriptors.lookup(ScalarImplementation.IS_NOT_NULL, List.of(PhysicalTypeId.STRING))
            .orElseThrow();
    assertEquals(List.of(PhysicalTypeId.ANY), isNotNull.inputTypes());
    assertTrue(
        KernelDescriptors.lookup(
                ScalarImplementation.EQUALS, List.of(PhysicalTypeId.INT128, PhysicalTypeId.INT128))
            .isEmpty());
    // Change 122: "=" over the floating types names the equality bodies change 106 left in place.
    assertEquals(
        "equalsDouble",
        KernelDescriptors.lookup(
                ScalarImplementation.EQUALS, List.of(PhysicalTypeId.DOUBLE, PhysicalTypeId.DOUBLE))
            .orElseThrow()
            .definition()
            .method());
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
        .append("OR[BOOL, BOOL] -> v1\n")
        .append("NOT[BOOL] -> v1\n")
        .append("IS_NOT_NULL[ANY] -> v1\n")
        .append("IS_NULL[ANY] -> v1\n")
        .append("CONTAINS[STRING, STRING] -> v1\n")
        .append("TO_DATE[STRING] -> v1\n");
    // Change 121: the narrow and unsigned comparisons follow the original compared types.
    for (String comparison :
        List.of(
            "EQUALS",
            "NOT_EQUALS",
            "LESS_THAN",
            "LESS_THAN_EQUALS",
            "GREATER_THAN",
            "GREATER_THAN_EQUALS")) {
      for (String type : List.of("INT16", "INT8", "UINT64", "UINT32", "UINT16", "UINT8")) {
        expected.append(comparison).append("[" + type + ", " + type + "] -> v1\n");
      }
    }
    for (String arithmetic : List.of("ADD", "SUBTRACT", "MULTIPLY", "DIVIDE", "MODULO")) {
      expected.append(arithmetic).append("[INT64, INT64] -> v1\n");
    }
    expected.append("NEGATE[INT64] -> v1\n");
    for (String type : List.of("INT32", "INT16", "INT8", "UINT64", "UINT32", "UINT16", "UINT8")) {
      for (String arithmetic : List.of("ADD", "SUBTRACT", "MULTIPLY", "DIVIDE", "MODULO")) {
        expected.append(arithmetic).append("[" + type + ", " + type + "] -> v1\n");
      }
      expected.append("NEGATE[" + type + "] -> v1\n");
    }
    for (String target :
        List.of("INT64", "INT32", "INT16", "INT8", "UINT64", "UINT32", "UINT16", "UINT8")) {
      for (String source :
          List.of("INT64", "INT32", "INT16", "INT8", "UINT64", "UINT32", "UINT16", "UINT8")) {
        expected.append("CAST_TO_" + target + "[" + source + "] -> v1\n");
      }
    }
    expected.append("LIST_CREATION[ANY] -> v1\n").append("ARRAY_VALUE[ANY] -> v1\n");
    for (String operand : List.of("LIST", "ARRAY")) {
      expected
          .append("LIST_SIZE[" + operand + "] -> v1\n")
          .append("LIST_EXTRACT[" + operand + ", INT64] -> v1\n")
          .append("LIST_SLICE[" + operand + ", INT64, INT64] -> v1\n");
    }
    for (String element :
        List.of("BOOL", "INT64", "INT32", "STRING", "INTERNAL_ID", "LIST", "ARRAY", "STRUCT")) {
      expected
          .append("LIST_CONTAINS[LIST, " + element + "] -> v1\n")
          .append("LIST_POSITION[LIST, " + element + "] -> v1\n");
    }
    expected
        .append("LIST_POSITION[LIST, ANY] -> v1\n")
        .append("LIST_CONCAT[LIST, LIST] -> v1\n")
        .append("LIST_APPEND[LIST, ANY] -> v1\n")
        .append("LIST_PREPEND[LIST, ANY] -> v1\n")
        .append("LIST_REVERSE[LIST] -> v1\n")
        .append("RANGE[INT64, INT64] -> v1\n")
        .append("RANGE[INT64, INT64, INT64] -> v1\n");
    for (String type : List.of("INT32", "INT16", "INT8", "UINT64", "UINT32", "UINT16", "UINT8")) {
      expected.append("RANGE[" + type + ", " + type + "] -> v1\n");
      expected.append("RANGE[" + type + ", " + type + ", " + type + "] -> v1\n");
    }
    expected
        .append("LIST_TRANSFORM[LIST, ANY] -> v1\n")
        .append("LIST_FILTER[LIST, ANY] -> v1\n")
        .append("QUANTIFIER_ALL[LIST, ANY] -> v1\n")
        .append("QUANTIFIER_ANY[LIST, ANY] -> v1\n")
        .append("QUANTIFIER_NONE[LIST, ANY] -> v1\n")
        .append("QUANTIFIER_SINGLE[LIST, ANY] -> v1\n");
    for (String comparison :
        List.of(
            "EQUALS",
            "NOT_EQUALS",
            "LESS_THAN",
            "LESS_THAN_EQUALS",
            "GREATER_THAN",
            "GREATER_THAN_EQUALS")) {
      for (String operand : List.of("LIST", "ARRAY")) {
        expected.append(comparison).append("[" + operand + ", " + operand + "] -> v1\n");
      }
    }
    expected
        .append("LABEL[INTERNAL_ID, LIST] -> v1\n")
        .append("PATTERN_PACK[ANY] -> v1\n")
        .append("STRUCT_PACK[ANY] -> v1\n")
        .append("STRUCT_EXTRACT[STRUCT, STRING] -> v1\n")
        .append("MAP_CREATION[LIST, LIST] -> v1\n")
        .append("MAP_KEYS[LIST] -> v1\n")
        .append("MAP_VALUES[LIST] -> v1\n");
    for (String key :
        List.of("BOOL", "INT64", "INT32", "STRING", "INTERNAL_ID", "LIST", "ARRAY", "STRUCT")) {
      expected.append("MAP_EXTRACT[LIST, " + key + "] -> v1\n");
    }
    expected
        .append("UNION_VALUE[ANY] -> v1\n")
        .append("UNION_TAG[STRUCT] -> v1\n")
        .append("UNION_EXTRACT[STRUCT, STRING] -> v1\n");
    for (String comparison :
        List.of(
            "EQUALS",
            "NOT_EQUALS",
            "LESS_THAN",
            "LESS_THAN_EQUALS",
            "GREATER_THAN",
            "GREATER_THAN_EQUALS")) {
      expected.append(comparison).append("[STRUCT, STRUCT] -> v1\n");
    }
    expected
        .append("PATH_PACK[ANY] -> v1\n")
        .append("PATH_NODES[STRUCT] -> v1\n")
        .append("PATH_RELS[STRUCT] -> v1\n")
        .append("IS_TRAIL[STRUCT] -> v1\n")
        .append("IS_ACYCLIC[STRUCT] -> v1\n")
        .append("PROPERTIES[LIST, STRING] -> v1\n");
    expected
        .append("COUNT[BOOL] -> v1\n")
        .append("COUNT[INT64] -> v1\n")
        .append("COUNT[INT32] -> v1\n")
        .append("COUNT[STRING] -> v1\n")
        .append("COUNT[INTERNAL_ID] -> v1\n")
        .append("COUNT[LIST] -> v1\n")
        .append("COUNT[ARRAY] -> v1\n")
        .append("COUNT[STRUCT] -> v1\n")
        .append("COUNT[] -> v1\n");
    for (String type : List.of("INT16", "INT8", "UINT64", "UINT32", "UINT16", "UINT8")) {
      expected.append("COUNT[" + type + "] -> v1\n");
    }
    expected.append("SUM[INT64] -> v1\n").append("AVG[INT64] -> v1\n");
    for (String minOrMax : List.of("MIN", "MAX")) {
      for (String type : List.of("BOOL", "INT64", "INT32", "STRING")) {
        expected.append(minOrMax).append("[" + type + "] -> v1\n");
      }
    }
    for (String type : List.of("INT32", "INT16", "INT8")) {
      expected.append("SUM[" + type + "] -> v1\n");
    }
    for (String type : List.of("INT32", "INT16", "INT8", "UINT64", "UINT32", "UINT16", "UINT8")) {
      expected.append("AVG[" + type + "] -> v1\n");
    }
    for (String minOrMax : List.of("MIN", "MAX")) {
      for (String type : List.of("INT16", "INT8", "UINT64", "UINT32", "UINT16", "UINT8")) {
        expected.append(minOrMax).append("[" + type + "] -> v1\n");
      }
    }
    // Change 122 appends the floating kernels; every earlier line above is unchanged.
    for (String comparison :
        List.of(
            "EQUALS",
            "NOT_EQUALS",
            "LESS_THAN",
            "LESS_THAN_EQUALS",
            "GREATER_THAN",
            "GREATER_THAN_EQUALS")) {
      for (String type : List.of("FLOAT", "DOUBLE")) {
        expected.append(comparison).append("[" + type + ", " + type + "] -> v1\n");
      }
    }
    for (String type : List.of("FLOAT", "DOUBLE")) {
      for (String arithmetic : List.of("ADD", "SUBTRACT", "MULTIPLY", "DIVIDE", "MODULO")) {
        expected.append(arithmetic).append("[" + type + ", " + type + "] -> v1\n");
      }
      expected.append("NEGATE[" + type + "] -> v1\n");
    }
    expected.append("POWER[DOUBLE, DOUBLE] -> v1\n");
    List<String> integerWidths =
        List.of("INT64", "INT32", "INT16", "INT8", "UINT64", "UINT32", "UINT16", "UINT8");
    for (String target : List.of("FLOAT", "DOUBLE")) {
      for (String source : integerWidths) {
        expected.append("CAST_TO_" + target + "[" + source + "] -> v1\n");
      }
      expected.append("CAST_TO_" + target + "[FLOAT] -> v1\n");
      expected.append("CAST_TO_" + target + "[DOUBLE] -> v1\n");
    }
    for (String target : integerWidths) {
      for (String source : List.of("FLOAT", "DOUBLE")) {
        expected.append("CAST_TO_" + target + "[" + source + "] -> v1\n");
      }
    }
    for (String type : List.of("FLOAT", "DOUBLE")) {
      for (String aggregate : List.of("COUNT", "SUM", "AVG", "MIN", "MAX")) {
        expected.append(aggregate).append("[" + type + "] -> v1\n");
      }
    }
    expected.append("bodies=da3f28cec114d79fdd05245fbdccd3f85b5772be339ea80949d8dedba316f291\n");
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
      if (descriptor.capability() == VectorCapability.STRUCTURAL) {
        // A structural definition takes borrowed accesses and output cursors: it exists once by
        // name, with the parameter types its extracted body records.
        List<Method> named =
            java.util.Arrays.stream(owner.getMethods())
                .filter(m -> m.getName().equals(descriptor.definition().method()))
                .filter(m -> Modifier.isStatic(m.getModifiers()))
                .toList();
        assertEquals(1, named.size(), descriptor.toString());
        Method method = named.getFirst();
        assertTrue(Modifier.isStatic(method.getModifiers()), descriptor.toString());
        List<String> types = new ArrayList<>();
        for (Class<?> type : method.getParameterTypes()) {
          types.add(type.getSimpleName());
        }
        assertEquals(
            KernelBodies.body(descriptor.definition().owner(), descriptor.definition().method())
                .parameterTypes(),
            types,
            descriptor.toString());
        continue;
      }
      List<Class<?>> parameters = new ArrayList<>();
      if (descriptor.nullRule() == NullRule.NEVER_NULL_INPUT_SENSITIVE) {
        parameters.add(boolean.class);
      } else {
        for (PhysicalTypeId type : descriptor.inputTypes()) {
          switch (type) {
            case BOOL -> parameters.add(boolean.class);
            case INT64, UINT64 -> parameters.add(long.class);
            case INT32, UINT32 -> parameters.add(int.class);
            case INT16, UINT16 -> parameters.add(short.class);
            case INT8, UINT8 -> parameters.add(byte.class);
            case DOUBLE -> parameters.add(double.class);
            case FLOAT -> parameters.add(float.class);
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
            case INT128,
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
            case INT32, UINT32 -> int.class;
            case INT64, UINT64 -> long.class;
            case INT16, UINT16 -> short.class;
            case INT8, UINT8 -> byte.class;
            case DOUBLE -> double.class;
            case FLOAT -> float.class;
            case ANY,
                INT128,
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
