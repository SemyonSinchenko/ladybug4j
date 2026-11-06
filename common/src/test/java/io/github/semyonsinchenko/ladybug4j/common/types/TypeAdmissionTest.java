package io.github.semyonsinchenko.ladybug4j.common.types;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.TypeSupport;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Change 112: LIST, ARRAY, STRUCT, MAP and UNION admission is one recursive walk over the complete
 * schema; a container's support row never promotes or demotes a descendant.
 */
class TypeAdmissionTest {

  private static final LogicalType STRUCT_A_INT64 =
      LogicalType.struct(List.of(new LogicalType.StructField("a", LogicalType.INT64)));

  private static LogicalType struct(String name, LogicalType field) {
    return LogicalType.struct(List.of(new LogicalType.StructField(name, field)));
  }

  @Test
  void everyNestedQueryShapeIsQueryAdmitted() {
    LogicalType union =
        LogicalType.union(
            List.of(
                new LogicalType.StructField("x", LogicalType.INT64),
                new LogicalType.StructField("y", struct("z", LogicalType.DATE))));
    List<LogicalType> admitted =
        List.of(
            STRUCT_A_INT64,
            LogicalType.struct(
                List.of(
                    new LogicalType.StructField("a", LogicalType.INT64),
                    new LogicalType.StructField("b", LogicalType.list(LogicalType.STRING)))),
            LogicalType.list(STRUCT_A_INT64),
            LogicalType.array(LogicalType.map(LogicalType.STRING, LogicalType.INT64), 2),
            LogicalType.map(LogicalType.STRING, LogicalType.INT64),
            LogicalType.map(LogicalType.INT64, LogicalType.list(LogicalType.STRING)),
            LogicalType.list(LogicalType.map(LogicalType.STRING, LogicalType.INT64)),
            union,
            LogicalType.list(union),
            LogicalType.struct(
                List.of(
                    new LogicalType.StructField(
                        "frames", LogicalType.array(LogicalType.list(LogicalType.INT64), 3)))));
    for (LogicalType type : admitted) {
      assertTrue(TypeAdmission.isQueryAdmitted(type), type.toString());
      assertTrue(TypeAdmission.isStorageReadable(type), type.toString());
      assertNull(TypeAdmission.firstNonQuery(type), type.toString());
      assertNull(TypeAdmission.firstRejectionPath(type), type.toString());
    }
  }

  @Test
  void structOfArrayOfStructIsAQueryType() {
    LogicalType type =
        LogicalType.array(
            LogicalType.struct(
                List.of(new LogicalType.StructField("a", LogicalType.list(LogicalType.INT64)))),
            1);
    assertTrue(TypeAdmission.isQueryAdmitted(type), type.toString());
  }

  @Test
  void scanOnlyLeavesStayScanOnlyInsideEveryNestedShape() {
    for (LogicalTypeId id : LogicalTypeId.values()) {
      if (id.support() != TypeSupport.SCAN) {
        continue;
      }
      LogicalType leaf = LogicalType.of(id);
      for (LogicalType type :
          List.of(
              LogicalType.list(leaf),
              LogicalType.array(leaf, 2),
              LogicalType.map(LogicalType.STRING, leaf),
              LogicalType.struct(List.of(new LogicalType.StructField("a", leaf))),
              LogicalType.union(List.of(new LogicalType.StructField("m", leaf))))) {
        assertFalse(TypeAdmission.isQueryAdmitted(type), type + " " + id.name());
        assertTrue(TypeAdmission.isStorageReadable(type), type + " " + id.name());
        assertEquals(leaf, TypeAdmission.firstNonQuery(type), id.name());
      }
    }
  }

  @Test
  void theUnionTagIsSkippedSoScanOnlyMembersStillReadFromStorage() {
    LogicalType union =
        LogicalType.union(
            List.of(new LogicalType.StructField("x", LogicalType.of(LogicalTypeId.INT32))));
    assertFalse(TypeAdmission.isQueryAdmitted(union), "the member is scan-only");
    assertTrue(TypeAdmission.isStorageReadable(union), "the UINT16 tag is not a member");
    assertEquals(LogicalType.of(LogicalTypeId.INT32), TypeAdmission.firstNonQuery(union));
  }

  @Test
  void graphDecimalResultOnlyAndCatalogDescendantsAreRejected() {
    for (LogicalType type :
        List.of(
            LogicalType.list(LogicalType.NODE),
            LogicalType.list(LogicalType.REL),
            LogicalType.struct(List.of(new LogicalType.StructField("n", LogicalType.NODE))),
            LogicalType.union(List.of(new LogicalType.StructField("n", LogicalType.REL))),
            LogicalType.list(LogicalType.of(LogicalTypeId.INT128)),
            LogicalType.struct(
                List.of(new LogicalType.StructField("big", LogicalType.of(LogicalTypeId.INT128)))),
            LogicalType.list(LogicalType.TIMESTAMP),
            LogicalType.list(LogicalType.decimal(18, 3)))) {
      assertFalse(TypeAdmission.isQueryAdmitted(type), type.toString());
      assertFalse(TypeAdmission.isStorageReadable(type), type.toString());
      assertTrue(TypeAdmission.firstNonQuery(type) != null, type.toString());
    }
  }

  @Test
  void storageReadableButNotQueryableShapesNameTheOffendingLeaf() {
    LogicalType structInt32 = struct("a", LogicalType.of(LogicalTypeId.INT32));
    LogicalType mapDouble =
        LogicalType.map(LogicalType.STRING, LogicalType.of(LogicalTypeId.DOUBLE));
    for (LogicalType type : List.of(structInt32, mapDouble)) {
      assertFalse(TypeAdmission.isQueryAdmitted(type), type.toString());
      assertTrue(TypeAdmission.isStorageReadable(type), type.toString());
    }
    assertEquals(LogicalType.of(LogicalTypeId.INT32), TypeAdmission.firstNonQuery(structInt32));
    assertEquals(LogicalType.of(LogicalTypeId.DOUBLE), TypeAdmission.firstNonQuery(mapDouble));
    assertTrue(
        TypeAdmission.firstRejectionPath(structInt32).contains("STRUCT(a INT32)"),
        TypeAdmission.firstRejectionPath(structInt32));
  }

  @Test
  void emptyStructsAndEmptyUnionsFailBeforeAnyAllocation() {
    LogicalType emptyStruct = LogicalType.struct(List.of());
    LogicalType emptyUnion = LogicalType.union(List.of());
    for (LogicalType type : List.of(emptyStruct, emptyUnion)) {
      assertFalse(TypeAdmission.isQueryAdmitted(type), type.toString());
      assertFalse(TypeAdmission.isStorageReadable(type), type.toString());
      assertTrue(TypeAdmission.firstRejectionPath(type) != null, type.toString());
    }
    assertTrue(TypeAdmission.firstRejectionPath(emptyStruct).contains("empty STRUCT"));
    assertEquals(emptyUnion, TypeAdmission.firstNonQuery(emptyUnion));
  }

  @Test
  void aUnionOverTheMemberLimitIsRejectedNamingTheCount() {
    List<LogicalType.StructField> members = new ArrayList<>();
    for (int i = 0; i <= VectorLayout.MAX_UNION_MEMBERS; i++) {
      members.add(new LogicalType.StructField("m" + i, LogicalType.INT64));
    }
    LogicalType tooWide = LogicalType.union(members);
    assertFalse(TypeAdmission.isQueryAdmitted(tooWide));
    assertFalse(TypeAdmission.isStorageReadable(tooWide));
    String path = TypeAdmission.firstRejectionPath(tooWide);
    assertTrue(path.contains("129"), path);

    LogicalType widest = LogicalType.union(members.subList(0, VectorLayout.MAX_UNION_MEMBERS));
    assertTrue(TypeAdmission.isQueryAdmitted(widest), "the limit itself is admitted");
  }

  @Test
  void aNestingDeeperThanTheContractLimitIsNotAdmittedInEitherMode() {
    LogicalType listChain = LogicalType.INT64;
    for (int depth = 0; depth < Limits.MAX_NESTING_DEPTH; depth++) {
      listChain = LogicalType.list(listChain);
    }
    assertTrue(TypeAdmission.isQueryAdmitted(listChain), "the limit itself");
    assertFalse(TypeAdmission.isQueryAdmitted(LogicalType.list(listChain)), "one level deeper");

    LogicalType structChain = LogicalType.INT64;
    for (int depth = 0; depth < Limits.MAX_NESTING_DEPTH; depth++) {
      structChain = struct("s" + depth, structChain);
    }
    assertTrue(TypeAdmission.isQueryAdmitted(structChain), "a depth-32 struct chain");
    LogicalType tooDeep = struct("s32", structChain);
    assertFalse(TypeAdmission.isQueryAdmitted(tooDeep), "a depth-33 struct chain");
    assertFalse(TypeAdmission.isStorageReadable(tooDeep));
    assertTrue(
        TypeAdmission.firstRejectionPath(tooDeep).contains("nesting depth 33"),
        TypeAdmission.firstRejectionPath(tooDeep));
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
      assertEquals(
          id.support() == TypeSupport.QUERY || id.support() == TypeSupport.SCAN,
          TypeAdmission.isStorageReadable(type),
          id.name());
    }
  }
}
