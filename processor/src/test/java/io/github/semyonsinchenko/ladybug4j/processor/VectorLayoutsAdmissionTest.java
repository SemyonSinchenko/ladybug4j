package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Processor vector layouts follow recursive admission for every nested type (change 112). */
class VectorLayoutsAdmissionTest {

  @Test
  void admittedStructMapAndUnionGetStructuralLayouts() {
    for (LogicalType type :
        List.of(
            LogicalType.struct(List.of(new LogicalType.StructField("a", LogicalType.INT64))),
            LogicalType.map(LogicalType.STRING, LogicalType.INT64),
            LogicalType.union(List.of(new LogicalType.StructField("a", LogicalType.INT64))),
            LogicalType.list(
                LogicalType.struct(
                    List.of(new LogicalType.StructField("a", LogicalType.INT64)))))) {
      VectorLayout layout = VectorLayouts.of(type);
      assertTrue(layout.isSupported(), type + " -> " + layout);
      assertTrue(layout.isNested(), type + " -> " + layout);
    }
    assertEquals(
        VectorLayout.Form.STRUCT,
        VectorLayouts.of(
                LogicalType.struct(List.of(new LogicalType.StructField("a", LogicalType.INT64))))
            .form());
    assertEquals(
        VectorLayout.Form.LIST,
        VectorLayouts.of(LogicalType.map(LogicalType.STRING, LogicalType.INT64)).form());
    assertEquals(
        VectorLayout.Form.DENSE_UNION,
        VectorLayouts.of(
                LogicalType.union(List.of(new LogicalType.StructField("a", LogicalType.INT64))))
            .form());
  }

  @Test
  void aNestedTypeWithAnUnsupportedDescendantHasNoStructuralLayout() {
    for (LogicalType type :
        List.of(
            LogicalType.struct(
                List.of(new LogicalType.StructField("a", LogicalType.of(LogicalTypeId.INT32)))),
            LogicalType.map(LogicalType.STRING, LogicalType.of(LogicalTypeId.DOUBLE)),
            LogicalType.union(
                List.of(
                    new LogicalType.StructField("a", LogicalType.INT64),
                    new LogicalType.StructField("b", LogicalType.of(LogicalTypeId.TIMESTAMP)))),
            LogicalType.struct(List.of()),
            LogicalType.list(LogicalType.decimal(10, 2)))) {
      VectorLayout layout = VectorLayouts.of(type);
      assertTrue(!layout.isSupported(), type + " -> " + layout);
      assertTrue(layout.unsupportedKind().contains(type.toString()), layout.unsupportedKind());
    }
  }
}
