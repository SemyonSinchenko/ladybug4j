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

  /**
   * Change 113: a complete top-level NODE or REL is a struct layout of its fields, SCAN leaves
   * included; a field-less one, and a value below another type, have no layout.
   */
  @Test
  void graphValuesGetStructLayoutsOnlyWhenComplete() {
    LogicalType node =
        LogicalType.node(
            List.of(
                new LogicalType.StructField("_ID", LogicalType.INTERNAL_ID),
                new LogicalType.StructField("_LABEL", LogicalType.STRING),
                new LogicalType.StructField("score", LogicalType.of(LogicalTypeId.INT32))));
    VectorLayout layout = VectorLayouts.of(node);
    assertEquals(VectorLayout.Form.STRUCT, layout.form());
    assertEquals(List.of("_ID", "_LABEL", "score"), layout.names());
    assertEquals(layout, ResultCollector.layoutOf(node));
    for (LogicalType type :
        List.of(
            LogicalType.NODE,
            LogicalType.REL,
            LogicalType.list(node),
            LogicalType.struct(List.of(new LogicalType.StructField("n", node))))) {
      assertTrue(!VectorLayouts.of(type).isSupported(), type.toString());
    }
  }
}
