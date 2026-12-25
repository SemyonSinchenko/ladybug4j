package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultCollector;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Processor vector layouts follow recursive admission for every nested type. */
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
                List.of(new LogicalType.StructField("a", LogicalType.of(LogicalTypeId.POINTER)))),
            LogicalType.map(LogicalType.STRING, LogicalType.of(LogicalTypeId.POINTER)),
            LogicalType.union(
                List.of(
                    new LogicalType.StructField("a", LogicalType.INT64),
                    new LogicalType.StructField("b", LogicalType.of(LogicalTypeId.POINTER)))),
            LogicalType.struct(List.of()),
            LogicalType.list(LogicalType.of(LogicalTypeId.POINTER)))) {
      VectorLayout layout = VectorLayouts.of(type);
      assertTrue(!layout.isSupported(), type + " -> " + layout);
      assertTrue(layout.unsupportedKind().contains(type.toString()), layout.unsupportedKind());
    }
  }

  /**
   * A complete top-level NODE or REL is a struct layout of its fields, SCAN leaves included; a
   * field-less one, and a value below another type, have no layout.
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
            LogicalType.list(LogicalType.list(node)),
            LogicalType.withExtraTypeInfo(
                LogicalTypeId.RECURSIVE_REL, new LogicalType.StructTypeInfo(List.of())),
            LogicalType.struct(List.of(new LogicalType.StructField("n", node))))) {
      assertTrue(!VectorLayouts.of(type).isSupported(), type.toString());
    }
  }

  /** A graph list is a list layout, a path a struct of two graph lists. */
  @Test
  void graphListsAndPathsGetNestedLayouts() {
    LogicalType node =
        LogicalType.node(
            List.of(
                new LogicalType.StructField("_ID", LogicalType.INTERNAL_ID),
                new LogicalType.StructField("_LABEL", LogicalType.STRING)));
    LogicalType rel =
        LogicalType.rel(
            List.of(
                new LogicalType.StructField("_SRC", LogicalType.INTERNAL_ID),
                new LogicalType.StructField("_DST", LogicalType.INTERNAL_ID),
                new LogicalType.StructField("_LABEL", LogicalType.STRING),
                new LogicalType.StructField("_ID", LogicalType.INTERNAL_ID)));
    VectorLayout list = VectorLayouts.of(LogicalType.list(node));
    assertEquals(VectorLayout.Form.LIST, list.form());
    assertEquals(VectorLayout.Form.STRUCT, list.child(0).form());
    LogicalType path = LogicalType.recursiveRel(node, rel);
    VectorLayout layout = VectorLayouts.of(path);
    assertEquals(VectorLayout.Form.STRUCT, layout.form());
    assertEquals(List.of("_NODES", "_RELS"), layout.names());
    assertEquals(layout, ResultCollector.layoutOf(path));
  }
}
