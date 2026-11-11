package io.github.semyonsinchenko.ladybug4j.function.row;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType.StructField;
import io.github.semyonsinchenko.ladybug4j.common.types.TypeAdmission;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Complete key-schema admission: nested keys are admitted from their whole parameterized type with
 * the scalar leaf rule of {@link KeyType}, empty structs, graph semantic types, and unsupported
 * leaves are rejected, schema identity separates names, sizes and members, and ordered comparison
 * is admitted only over BOOL, INT64, DATE and STRING leaves.
 */
class KeyShapeTest {

  private static final LogicalType INT64 = LogicalType.INT64;
  private static final LogicalType STRING = LogicalType.STRING;

  @Test
  void scalarShapesFollowTheKeyTypeTable() {
    KeyShape shape = KeyShape.of(INT64);
    assertFalse(shape.nested());
    assertEquals(KeyType.INT64, shape.scalar());
    assertTrue(shape.orderable());
    assertEquals(KeyType.DOUBLE, KeyShape.of(LogicalType.of(LogicalTypeId.DOUBLE)).scalar());
    // Change 122: floating keys order.
    assertTrue(KeyShape.of(LogicalType.of(LogicalTypeId.DOUBLE)).orderable());
    assertEquals(KeyType.STRING, KeyShape.scalar(PhysicalTypeId.STRING).scalar());
    assertThrows(IllegalArgumentException.class, () -> KeyShape.scalar(PhysicalTypeId.LIST));
  }

  @Test
  void nestedShapesCarryTheirCompleteChildren() {
    LogicalType type =
        LogicalType.struct(
            List.of(
                new StructField("a", LogicalType.list(INT64)),
                new StructField("b", LogicalType.array(STRING, 2))));
    KeyShape shape = KeyShape.of(type);
    assertTrue(shape.nested());
    assertNull(shape.scalar());
    assertEquals(2, shape.children().size());
    assertEquals(KeyType.INT64, shape.children().get(0).children().get(0).scalar());
    assertEquals(VectorLayout.Form.FIXED_LIST, shape.children().get(1).layout().form());
    assertTrue(shape.orderable());

    KeyShape map = KeyShape.of(LogicalType.map(STRING, INT64));
    assertEquals(VectorLayout.Form.LIST, map.layout().form());
    assertEquals(VectorLayout.Form.STRUCT, map.children().get(0).layout().form());

    KeyShape union =
        KeyShape.of(
            LogicalType.union(List.of(new StructField("i", INT64), new StructField("s", STRING))));
    assertEquals(VectorLayout.Form.DENSE_UNION, union.layout().form());
    assertEquals(2, union.children().size(), "the native tag is not a member");
  }

  @Test
  void unsupportedNestedKeysAreRejected() {
    assertNull(KeyShape.ofOrNull(LogicalType.struct(List.of())), "empty struct key");
    assertNull(
        KeyShape.ofOrNull(LogicalType.list(LogicalType.struct(List.of()))), "nested empty struct");
    assertNull(KeyShape.ofOrNull(LogicalType.list(LogicalType.of(LogicalTypeId.INT128))));
    assertNull(KeyShape.ofOrNull(LogicalType.list(LogicalType.NODE)));
    assertNull(KeyShape.ofOrNull(LogicalType.REL));
    // A complete top-level NODE or REL is a value, never a hash or comparison key.
    LogicalType completeNode =
        LogicalType.node(
            List.of(
                new StructField("_ID", LogicalType.INTERNAL_ID),
                new StructField("_LABEL", LogicalType.STRING),
                new StructField("id", INT64)));
    LogicalType completeRel =
        LogicalType.rel(
            List.of(
                new StructField("_SRC", LogicalType.INTERNAL_ID),
                new StructField("_DST", LogicalType.INTERNAL_ID),
                new StructField("_LABEL", LogicalType.STRING),
                new StructField("_ID", LogicalType.INTERNAL_ID)));
    assertNull(KeyShape.ofOrNull(completeNode), "a node value is keyed by its internal ID");
    assertNull(KeyShape.ofOrNull(completeRel), "a rel value is keyed by its internal ID");
    assertTrue(TypeAdmission.isQueryAdmitted(completeNode));
    assertNull(KeyShape.ofOrNull(LogicalType.list(LogicalType.of(LogicalTypeId.JSON))));
    IllegalArgumentException failure =
        assertThrows(
            IllegalArgumentException.class,
            () -> KeyShape.of(LogicalType.list(LogicalType.of(LogicalTypeId.INT128))));
    assertTrue(failure.getMessage().contains("INT128"), failure.getMessage());
  }

  @Test
  void schemaIdentitySeparatesNamesSizesAndMembers() {
    KeyShape ab =
        KeyShape.of(
            LogicalType.struct(List.of(new StructField("a", INT64), new StructField("b", INT64))));
    KeyShape ac =
        KeyShape.of(
            LogicalType.struct(List.of(new StructField("a", INT64), new StructField("c", INT64))));
    assertNotEquals(ab, ac);
    assertNotEquals(
        KeyShape.of(LogicalType.array(INT64, 2)), KeyShape.of(LogicalType.array(INT64, 3)));
    assertNotEquals(
        KeyShape.of(LogicalType.union(List.of(new StructField("i", INT64)))),
        KeyShape.of(LogicalType.union(List.of(new StructField("j", INT64)))));
    assertEquals(KeyShape.of(LogicalType.list(INT64)), KeyShape.of(LogicalType.list(INT64)));
  }

  @Test
  void orderedComparisonAdmitsBoolIntegerDateStringAndIdLeaves() {
    assertTrue(KeyShape.of(LogicalType.list(LogicalType.DATE)).orderable());
    assertTrue(KeyShape.of(LogicalType.list(LogicalType.BOOL)).orderable());
    // Change 121: every integer width and SERIAL orders.
    assertTrue(KeyShape.of(LogicalType.list(LogicalType.of(LogicalTypeId.INT32))).orderable());
    assertTrue(KeyShape.of(LogicalType.list(LogicalType.of(LogicalTypeId.UINT8))).orderable());
    assertTrue(KeyShape.of(LogicalType.list(LogicalType.of(LogicalTypeId.SERIAL))).orderable());
    assertTrue(KeyShape.of(LogicalType.list(LogicalType.of(LogicalTypeId.DOUBLE))).orderable());
    assertTrue(KeyShape.of(LogicalType.list(LogicalType.INTERNAL_ID)).orderable());
  }

  /** Change 114: paths and graph lists are admitted values but never keys. */
  @Test
  void pathsAndGraphListsHaveNoKeyShape() {
    LogicalType node =
        LogicalType.node(
            List.of(
                new StructField("_ID", LogicalType.INTERNAL_ID),
                new StructField("_LABEL", LogicalType.STRING)));
    LogicalType rel =
        LogicalType.rel(
            List.of(
                new StructField("_SRC", LogicalType.INTERNAL_ID),
                new StructField("_DST", LogicalType.INTERNAL_ID),
                new StructField("_LABEL", LogicalType.STRING),
                new StructField("_ID", LogicalType.INTERNAL_ID)));
    LogicalType path = LogicalType.recursiveRel(node, rel);
    for (LogicalType type : List.of(path, LogicalType.list(node), LogicalType.list(rel))) {
      assertTrue(TypeAdmission.isQueryAdmitted(type), type.toString());
      assertNull(KeyShape.ofOrNull(type), type.toString());
    }
  }
}
