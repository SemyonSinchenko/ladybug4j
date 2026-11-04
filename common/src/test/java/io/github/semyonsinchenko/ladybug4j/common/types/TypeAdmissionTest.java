package io.github.semyonsinchenko.ladybug4j.common.types;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.TypeSupport;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Change 109: LIST and ARRAY admission is resolved per complete schema; the container's support row
 * never promotes a descendant.
 */
class TypeAdmissionTest {

  private static final LogicalType STRUCT =
      LogicalType.struct(List.of(new LogicalType.StructField("a", LogicalType.INT64)));

  @Test
  void listsAndArraysOfQueryLeavesAreQueryAdmittedAtEveryDepth() {
    for (LogicalType leaf :
        List.of(
            LogicalType.BOOL,
            LogicalType.INT64,
            LogicalType.DATE,
            LogicalType.STRING,
            LogicalType.INTERNAL_ID)) {
      for (LogicalType type :
          List.of(
              LogicalType.list(leaf),
              LogicalType.array(leaf, 3),
              LogicalType.list(LogicalType.array(leaf, 2)),
              LogicalType.array(LogicalType.list(LogicalType.list(leaf)), 1))) {
        assertTrue(TypeAdmission.isQueryAdmitted(type), type.toString());
        assertTrue(TypeAdmission.isStorageReadable(type), type.toString());
        assertNull(TypeAdmission.firstNonQuery(type));
      }
    }
    assertTrue(
        TypeAdmission.isQueryAdmitted(LogicalType.array(LogicalType.STRING, 2)),
        "arrays of differing sizes are independent shapes");
  }

  @Test
  void scanOnlyLeavesStayScanOnlyInsideLists() {
    for (LogicalTypeId id : LogicalTypeId.values()) {
      if (id.support() != TypeSupport.SCAN) {
        continue;
      }
      LogicalType list = LogicalType.list(LogicalType.of(id));
      assertFalse(TypeAdmission.isQueryAdmitted(list), id.name());
      assertTrue(TypeAdmission.isStorageReadable(list), id.name());
      assertEquals(LogicalType.of(id), TypeAdmission.firstNonQuery(list), id.name());
    }
  }

  @Test
  void structuredGraphResultOnlyAndCatalogDescendantsAreNeverAdmitted() {
    for (LogicalType type :
        List.of(
            LogicalType.list(STRUCT),
            LogicalType.list(LogicalType.map(LogicalType.STRING, LogicalType.INT64)),
            LogicalType.array(
                LogicalType.union(List.of(new LogicalType.StructField("i", LogicalType.INT64))), 2),
            LogicalType.list(LogicalType.NODE),
            LogicalType.list(LogicalType.of(LogicalTypeId.INT128)),
            LogicalType.list(LogicalType.TIMESTAMP),
            LogicalType.list(LogicalType.decimal(18, 3)),
            STRUCT)) {
      assertFalse(TypeAdmission.isQueryAdmitted(type), type.toString());
      assertFalse(TypeAdmission.isStorageReadable(type), type.toString());
    }
    assertEquals(STRUCT, TypeAdmission.firstNonQuery(LogicalType.list(LogicalType.list(STRUCT))));
  }

  @Test
  void aNestingDeeperThanTheContractLimitIsNotAdmitted() {
    LogicalType type = LogicalType.INT64;
    for (int depth = 0; depth < Limits.MAX_NESTING_DEPTH; depth++) {
      type = LogicalType.list(type);
    }
    assertTrue(TypeAdmission.isQueryAdmitted(type), "the limit itself");
    assertFalse(TypeAdmission.isQueryAdmitted(LogicalType.list(type)), "one level deeper");
  }

  @Test
  void bareScalarsFollowTheirSupportRow() {
    for (LogicalTypeId id : LogicalTypeId.values()) {
      if (id == LogicalTypeId.LIST
          || id == LogicalTypeId.ARRAY
          || id == LogicalTypeId.DECIMAL
          || id == LogicalTypeId.STRUCT
          || id == LogicalTypeId.MAP
          || id == LogicalTypeId.UNION
          || id == LogicalTypeId.NODE
          || id == LogicalTypeId.REL
          || id == LogicalTypeId.RECURSIVE_REL) {
        continue;
      }
      LogicalType type = LogicalType.of(id);
      assertEquals(
          id.support() == TypeSupport.QUERY, TypeAdmission.isQueryAdmitted(type), id.name());
    }
  }
}
