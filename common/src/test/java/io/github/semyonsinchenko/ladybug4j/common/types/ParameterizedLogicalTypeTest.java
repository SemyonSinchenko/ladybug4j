package io.github.semyonsinchenko.ladybug4j.common.types;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType.ArrayTypeInfo;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType.DecimalTypeInfo;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType.ListTypeInfo;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType.StructField;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType.StructTypeInfo;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Parameterized logical types: shapes, native layout, identity, names, and physical types. */
class ParameterizedLogicalTypeTest {

  private static final LogicalType DECIMAL_18_3 = LogicalType.decimal(18, 3);
  private static final LogicalType INT64_LIST = LogicalType.list(LogicalType.INT64);
  private static final LogicalType STRING_ARRAY_3 = LogicalType.array(LogicalType.STRING, 3);
  private static final LogicalType STRUCT_A_B =
      LogicalType.struct(
          List.of(
              new StructField("a", LogicalType.INT64), new StructField("b", LogicalType.STRING)));
  private static final LogicalType MAP_STRING_INT64 =
      LogicalType.map(LogicalType.STRING, LogicalType.INT64);
  private static final LogicalType UNION_X_Y =
      LogicalType.union(
          List.of(
              new StructField("x", LogicalType.INT64), new StructField("y", LogicalType.STRING)));

  private static LogicalType structOf(
      String firstName, LogicalType first, String secondName, LogicalType second) {
    return LogicalType.struct(
        List.of(new StructField(firstName, first), new StructField(secondName, second)));
  }

  @Test
  void everyExtraInfoShapeIsConstructible() {
    assertEquals(LogicalTypeId.DECIMAL, DECIMAL_18_3.id());
    assertEquals(new DecimalTypeInfo(18, 3), DECIMAL_18_3.extraTypeInfo());
    assertEquals(LogicalTypeId.LIST, INT64_LIST.id());
    assertEquals(new ListTypeInfo(LogicalType.INT64), INT64_LIST.extraTypeInfo());
    assertEquals(LogicalTypeId.ARRAY, STRING_ARRAY_3.id());
    assertEquals(new ArrayTypeInfo(LogicalType.STRING, 3), STRING_ARRAY_3.extraTypeInfo());
    assertEquals(LogicalTypeId.STRUCT, STRUCT_A_B.id());
    assertEquals(
        List.of("a", "b"),
        ((StructTypeInfo) STRUCT_A_B.extraTypeInfo())
            .fields().stream().map(StructField::name).toList());
    assertEquals(LogicalTypeId.MAP, MAP_STRING_INT64.id());
    assertEquals(LogicalTypeId.UNION, UNION_X_Y.id());

    LogicalType nested =
        LogicalType.list(
            LogicalType.struct(List.of(new StructField("a", LogicalType.list(LogicalType.INT64)))));
    ListTypeInfo outer = (ListTypeInfo) nested.extraTypeInfo();
    StructTypeInfo inner = (StructTypeInfo) outer.child().extraTypeInfo();
    assertEquals("a", inner.fields().getFirst().name());
    assertEquals(INT64_LIST, inner.fields().getFirst().type());
    assertEquals(
        new ListTypeInfo(LogicalType.INT64), inner.fields().getFirst().type().extraTypeInfo());
  }

  @Test
  void missingExtraInformationIsRejected() {
    for (LogicalTypeId id :
        List.of(
            LogicalTypeId.DECIMAL,
            LogicalTypeId.LIST,
            LogicalTypeId.ARRAY,
            LogicalTypeId.STRUCT,
            LogicalTypeId.MAP,
            LogicalTypeId.UNION)) {
      assertThrows(IllegalArgumentException.class, () -> LogicalType.of(id), id.name());
    }
    assertThrows(IllegalArgumentException.class, () -> LogicalType.array(LogicalType.INT64, 0));
  }

  @Test
  void mapIsAListOfAKeyValueStruct() {
    assertEquals(PhysicalTypeId.LIST, MAP_STRING_INT64.physicalType());
    LogicalType child = ((ListTypeInfo) MAP_STRING_INT64.extraTypeInfo()).child();
    assertEquals(structOf("KEY", LogicalType.STRING, "VALUE", LogicalType.INT64), child);
  }

  @Test
  void unionIsAStructLedByItsTagField() {
    assertEquals(PhysicalTypeId.STRUCT, UNION_X_Y.physicalType());
    assertEquals(
        List.of(
            new StructField("tag", LogicalType.of(LogicalTypeId.UINT16)),
            new StructField("x", LogicalType.INT64),
            new StructField("y", LogicalType.STRING)),
        ((StructTypeInfo) UNION_X_Y.extraTypeInfo()).fields());
    assertEquals("UNION(x INT64, y STRING)", UNION_X_Y.toString());
  }

  @Test
  void decodedShapesAreValidatedAgainstTheirId() {
    LogicalType child = structOf("KEY", LogicalType.STRING, "VALUE", LogicalType.INT64);
    assertEquals(
        MAP_STRING_INT64,
        LogicalType.withExtraTypeInfo(LogicalTypeId.MAP, new ListTypeInfo(child)));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            LogicalType.withExtraTypeInfo(
                LogicalTypeId.MAP,
                new ListTypeInfo(structOf("K", LogicalType.STRING, "V", LogicalType.INT64))));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            LogicalType.withExtraTypeInfo(
                LogicalTypeId.UNION,
                new StructTypeInfo(List.of(new StructField("x", LogicalType.INT64)))));
    assertThrows(
        IllegalArgumentException.class,
        () -> LogicalType.withExtraTypeInfo(LogicalTypeId.LIST, new DecimalTypeInfo(18, 3)));
    assertEquals(
        UNION_X_Y, LogicalType.withExtraTypeInfo(LogicalTypeId.UNION, UNION_X_Y.extraTypeInfo()));
  }

  @Test
  void identityIsStructuralWithCachedHashes() {
    LogicalType first = structOf("a", LogicalType.INT64, "b", LogicalType.list(LogicalType.STRING));
    LogicalType second =
        structOf("a", LogicalType.INT64, "b", LogicalType.list(LogicalType.STRING));
    assertEquals(first, second);
    assertEquals(first.hashCode(), second.hashCode());
    assertNotEquals(
        first, structOf("b", LogicalType.list(LogicalType.STRING), "a", LogicalType.INT64));
    assertNotEquals(
        first, structOf("a", LogicalType.INT64, "b", LogicalType.array(LogicalType.STRING, 2)));
    assertNotEquals(
        first, structOf("a", LogicalType.INT64, "c", LogicalType.list(LogicalType.STRING)));
    assertNotEquals(LogicalType.decimal(18, 3), LogicalType.decimal(18, 2));
    assertEquals(LogicalType.INT64, LogicalType.of(LogicalTypeId.INT64));
  }

  @Test
  void namesRenderAsNative() {
    assertEquals("DECIMAL(18, 3)", DECIMAL_18_3.toString());
    assertEquals("INT64[]", INT64_LIST.toString());
    assertEquals("STRING[3]", STRING_ARRAY_3.toString());
    assertEquals("STRUCT(a INT64, b STRING)", STRUCT_A_B.toString());
    assertEquals("MAP(STRING, INT64)", MAP_STRING_INT64.toString());
    assertEquals("UNION(x INT64, y STRING)", UNION_X_Y.toString());
    assertEquals(
        "STRUCT(a INT64[])[]",
        LogicalType.list(LogicalType.struct(List.of(new StructField("a", INT64_LIST)))).toString());
    assertEquals("NODE", LogicalType.NODE.toString());
    assertEquals("INT64", LogicalType.INT64.toString());
  }

  @Test
  void decimalPhysicalTypeFollowsPrecision() {
    assertEquals(PhysicalTypeId.INT16, LogicalType.decimal(4, 0).physicalType());
    assertEquals(PhysicalTypeId.INT32, LogicalType.decimal(9, 2).physicalType());
    assertEquals(PhysicalTypeId.INT64, LogicalType.decimal(18, 3).physicalType());
    assertEquals(PhysicalTypeId.INT128, LogicalType.decimal(38, 10).physicalType());
    assertThrows(IllegalArgumentException.class, () -> LogicalType.decimal(39, 0));
    assertThrows(IllegalArgumentException.class, () -> LogicalType.decimal(5, 6));
  }

  @Test
  void otherPhysicalTypesAndSupportComeFromTheContract() {
    for (LogicalType type :
        List.of(INT64_LIST, STRING_ARRAY_3, STRUCT_A_B, MAP_STRING_INT64, UNION_X_Y)) {
      assertEquals(type.id().physicalType(), type.physicalType(), type.toString());
    }
    assertEquals(PhysicalTypeId.ARRAY, STRING_ARRAY_3.physicalType());
    assertEquals(LogicalTypeId.DECIMAL.support(), DECIMAL_18_3.id().support(), "support is per ID");
  }
}
