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
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/**
 * Change 112: LIST, ARRAY, STRUCT, MAP and UNION admission is one recursive walk over the complete
 * schema; a container's support row never promotes or demotes a descendant. Change 113: a complete
 * top-level NODE or REL is admitted by its own native base fields and property fields. Change 114:
 * a top-level list of complete values and a complete top-level RECURSIVE_REL path are admitted.
 */
class TypeAdmissionTest {

  /**
   * Since change 122 no type row is {@code SCAN}; the scan-only rules run under this synthetic
   * assignment, which makes the floating types scan-only again.
   */
  private static final Function<LogicalTypeId, TypeSupport> FLOATING_SCAN_ONLY =
      id ->
          id == LogicalTypeId.FLOAT || id == LogicalTypeId.DOUBLE ? TypeSupport.SCAN : id.support();

  /** A catalog-only type, the stable example of a type no query may read. */
  // A catalog-only leaf; BLOB, UUID and JSON became QUERY in change 158.
  private static final LogicalType UUID = LogicalType.of(LogicalTypeId.POINTER);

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

  private static LogicalType node(LogicalType... properties) {
    List<LogicalType.StructField> fields = new ArrayList<>();
    fields.add(new LogicalType.StructField("_ID", LogicalType.INTERNAL_ID));
    fields.add(new LogicalType.StructField("_LABEL", LogicalType.STRING));
    for (LogicalType property : properties) {
      fields.add(new LogicalType.StructField("p" + fields.size(), property));
    }
    return LogicalType.node(fields);
  }

  private static LogicalType rel(LogicalType... properties) {
    List<LogicalType.StructField> fields = new ArrayList<>();
    fields.add(new LogicalType.StructField("_SRC", LogicalType.INTERNAL_ID));
    fields.add(new LogicalType.StructField("_DST", LogicalType.INTERNAL_ID));
    fields.add(new LogicalType.StructField("_LABEL", LogicalType.STRING));
    fields.add(new LogicalType.StructField("_ID", LogicalType.INTERNAL_ID));
    for (LogicalType property : properties) {
      fields.add(new LogicalType.StructField("p" + fields.size(), property));
    }
    return LogicalType.rel(fields);
  }

  @Test
  void completeTopLevelGraphValuesAreQueryAdmitted() {
    LogicalType node =
        node(
            LogicalType.INT64,
            LogicalType.of(LogicalTypeId.INT32),
            LogicalType.list(LogicalType.STRING));
    LogicalType rel =
        rel(LogicalType.of(LogicalTypeId.DOUBLE), LogicalType.list(LogicalType.INT64));
    for (LogicalType type : List.of(node, rel)) {
      assertTrue(TypeAdmission.isQueryAdmitted(type), type.toString());
      assertTrue(TypeAdmission.isStorageReadable(type), type.toString());
      assertNull(TypeAdmission.firstRejectionPath(type), type.toString());
    }
    assertTrue(
        TypeAdmission.isQueryAdmitted(
            rel(LogicalType.of(LogicalTypeId.FLOAT), LogicalType.of(LogicalTypeId.INT16))));
  }

  @Test
  void incompleteOrMisplacedGraphBaseFieldsAreRejected() {
    List<LogicalType> rejected =
        List.of(
            LogicalType.NODE,
            LogicalType.REL,
            LogicalType.node(List.of(new LogicalType.StructField("_LABEL", LogicalType.STRING))),
            LogicalType.node(
                List.of(
                    new LogicalType.StructField("_LABEL", LogicalType.STRING),
                    new LogicalType.StructField("_ID", LogicalType.INTERNAL_ID))),
            LogicalType.rel(
                List.of(
                    new LogicalType.StructField("_SRC", LogicalType.INTERNAL_ID),
                    new LogicalType.StructField("_LABEL", LogicalType.STRING),
                    new LogicalType.StructField("_ID", LogicalType.INTERNAL_ID))));
    for (LogicalType type : rejected) {
      assertFalse(TypeAdmission.isQueryAdmitted(type), type.toString());
      assertFalse(TypeAdmission.isStorageReadable(type), type.toString());
      assertTrue(TypeAdmission.firstRejectionPath(type) != null, type.toString());
    }
    assertTrue(
        TypeAdmission.firstRejectionPath(LogicalType.NODE).contains("incomplete graph value"),
        TypeAdmission.firstRejectionPath(LogicalType.NODE));
  }

  @Test
  void graphValuePropertyFieldsFollowTheValueRule() {
    // SCAN leaves are admitted inside a value; a nested property must be query-admitted.
    assertNull(
        TypeAdmission.firstNonQuery(
            node(LogicalType.of(LogicalTypeId.DOUBLE)), FLOATING_SCAN_ONLY));
    assertEquals(
        LogicalType.of(LogicalTypeId.FLOAT),
        TypeAdmission.firstNonQuery(
            node(
                LogicalType.struct(
                    List.of(
                        new LogicalType.StructField("a", LogicalType.of(LogicalTypeId.FLOAT))))),
            FLOATING_SCAN_ONLY));
    assertTrue(
        TypeAdmission.isQueryAdmitted(node(struct("a", LogicalType.of(LogicalTypeId.FLOAT)))));
    // Exact numeric property fields are query types since change 123.
    assertTrue(
        TypeAdmission.isQueryAdmitted(
            node(
                LogicalType.decimal(18, 2),
                LogicalType.of(LogicalTypeId.INT128),
                LogicalType.of(LogicalTypeId.UINT128))));
    for (LogicalTypeId unreadable : List.of(LogicalTypeId.POINTER, LogicalTypeId.ANY)) {
      LogicalType property = LogicalType.of(unreadable);
      LogicalType type = node(property);
      assertFalse(TypeAdmission.isQueryAdmitted(type), unreadable.name());
      assertFalse(TypeAdmission.isStorageReadable(type), unreadable.name());
      assertEquals(property, TypeAdmission.firstNonQuery(type), unreadable.name());
      String path = TypeAdmission.firstRejectionPath(type);
      assertTrue(path.startsWith("field p2: "), path);
      assertTrue(path.contains(unreadable.name()), path);
    }
    assertEquals(
        "field p3: POINTER is not a value property type in NODE",
        TypeAdmission.firstRejectionPath(node(LogicalType.INT64, UUID)));
    assertEquals(
        "field p4: POINTER is not a value property type in REL",
        TypeAdmission.firstRejectionPath(rel(UUID)));
    assertEquals(
        "field p2: FLOAT is not a query type in NODE",
        TypeAdmission.firstRejectionPath(
            node(struct("a", LogicalType.of(LogicalTypeId.FLOAT))), false, FLOATING_SCAN_ONLY));
  }

  @Test
  void integerWidthPropertyFieldsAreAdmitted() {
    LogicalType node =
        node(
            LogicalType.of(LogicalTypeId.SERIAL),
            LogicalType.of(LogicalTypeId.INT8),
            LogicalType.of(LogicalTypeId.UINT16),
            LogicalType.of(LogicalTypeId.UINT64));
    assertTrue(TypeAdmission.isQueryAdmitted(node));
    assertTrue(TypeAdmission.isStorageReadable(node));
    assertNull(TypeAdmission.firstRejectionPath(node));
    assertTrue(
        TypeAdmission.isQueryAdmitted(struct("a", LogicalType.of(LogicalTypeId.INT32))),
        "a nested integer-width leaf is a query type");
    for (LogicalType nested :
        List.of(
            LogicalType.list(LogicalType.of(LogicalTypeId.UINT8)),
            LogicalType.array(LogicalType.of(LogicalTypeId.INT16), 2),
            LogicalType.struct(
                List.of(
                    new LogicalType.StructField("a", LogicalType.of(LogicalTypeId.INT32)),
                    new LogicalType.StructField("b", LogicalType.of(LogicalTypeId.UINT64)))),
            LogicalType.map(
                LogicalType.of(LogicalTypeId.UINT32), LogicalType.of(LogicalTypeId.INT8)))) {
      assertTrue(TypeAdmission.isQueryAdmitted(nested), nested.toString());
    }
  }

  @Test
  void graphTypesBelowAnotherTypeStayRejected() {
    for (LogicalType type :
        List.of(
            LogicalType.list(LogicalType.NODE),
            LogicalType.list(LogicalType.REL),
            LogicalType.struct(List.of(new LogicalType.StructField("n", LogicalType.NODE))),
            LogicalType.union(List.of(new LogicalType.StructField("n", LogicalType.REL))),
            node(node(LogicalType.INT64)),
            node(LogicalType.list(LogicalType.NODE)),
            node(
                LogicalType.withExtraTypeInfo(
                    LogicalTypeId.RECURSIVE_REL, new LogicalType.StructTypeInfo(List.of()))))) {
      assertFalse(TypeAdmission.isQueryAdmitted(type), type.toString());
      assertFalse(TypeAdmission.isStorageReadable(type), type.toString());
    }
    assertEquals(
        "field p2: graph value below another type in NODE",
        TypeAdmission.firstRejectionPath(node(node(LogicalType.INT64))));
    // A top-level list of field-less values is an incomplete graph list.
    assertEquals(
        "list element: incomplete graph value: expected 2 base fields, found 0 in NODE[]",
        TypeAdmission.firstRejectionPath(LogicalType.list(LogicalType.NODE)));
    // Field-less graph types below another container carry the same reason as complete ones.
    for (LogicalType type :
        List.of(
            struct("n", LogicalType.NODE),
            LogicalType.union(List.of(new LogicalType.StructField("n", LogicalType.REL))))) {
      String path = TypeAdmission.firstRejectionPath(type);
      assertTrue(path.startsWith("graph value below another type in "), path);
    }
  }

  @Test
  void completeGraphValuesBelowAContainerNameTheNestedReasonAndPath() {
    LogicalType node = node(LogicalType.INT64);
    LogicalType structOfNode = struct("a", node);
    LogicalType unionWithNode =
        LogicalType.union(
            List.of(
                new LogicalType.StructField("a", LogicalType.INT64),
                new LogicalType.StructField("b", node)));
    LogicalType nestedRecursiveRel = LogicalType.list(recursiveRel());
    LogicalType listOfNodeLists = LogicalType.list(LogicalType.list(node));
    LogicalType structOfRelList = struct("a", LogicalType.list(rel()));
    LogicalType arrayOfNodes = LogicalType.array(node, 2);
    LogicalType mapOfRels = LogicalType.map(LogicalType.STRING, rel(LogicalType.INT64));
    for (LogicalType type :
        List.of(
            structOfNode,
            unionWithNode,
            nestedRecursiveRel,
            listOfNodeLists,
            structOfRelList,
            arrayOfNodes,
            mapOfRels)) {
      assertFalse(TypeAdmission.isQueryAdmitted(type), type.toString());
      assertFalse(TypeAdmission.isStorageReadable(type), type.toString());
      assertEquals(
          "graph value below another type in " + type,
          TypeAdmission.firstRejectionPath(type),
          type.toString());
    }
    assertEquals(
        "graph value below another type in UNION(a INT64, b NODE)",
        TypeAdmission.firstRejectionPath(unionWithNode));
  }

  @Test
  void topLevelListsOfCompleteGraphValuesAreAdmitted() {
    LogicalType nodes = LogicalType.list(node(LogicalType.INT64));
    LogicalType rels = LogicalType.list(rel());
    for (LogicalType type : List.of(nodes, rels)) {
      assertTrue(TypeAdmission.isGraphList(type), type.toString());
      assertTrue(TypeAdmission.isQueryAdmitted(type), type.toString());
      assertNull(TypeAdmission.firstRejectionPath(type), type.toString());
    }
    assertFalse(TypeAdmission.isGraphList(LogicalType.list(LogicalType.INT64)));
    LogicalType uuidNodes = LogicalType.list(node(UUID));
    assertFalse(TypeAdmission.isQueryAdmitted(uuidNodes));
    assertEquals(
        "list element: field p2: POINTER is not a value property type in NODE[]",
        TypeAdmission.firstRejectionPath(uuidNodes));
  }

  @Test
  void aCompleteTopLevelPathIsAdmitted() {
    LogicalType path = recursiveRel();
    assertTrue(TypeAdmission.isQueryAdmitted(path));
    assertNull(TypeAdmission.firstRejectionPath(path));
    assertEquals(path, LogicalType.recursiveRel(node(LogicalType.INT64), rel()), "factory shape");
  }

  @Test
  void incompleteOrMisorderedPathsAreRejectedNamingThePath() {
    LogicalType fieldless =
        LogicalType.withExtraTypeInfo(
            LogicalTypeId.RECURSIVE_REL, new LogicalType.StructTypeInfo(List.of()));
    assertEquals(
        "incomplete path value: expected fields _NODES and _RELS, found 0 fields: RECURSIVE_REL",
        TypeAdmission.firstRejectionPath(fieldless));
    LogicalType reversed =
        LogicalType.withExtraTypeInfo(
            LogicalTypeId.RECURSIVE_REL,
            new LogicalType.StructTypeInfo(
                List.of(
                    new LogicalType.StructField("_RELS", LogicalType.list(rel())),
                    new LogicalType.StructField(
                        "_NODES", LogicalType.list(node(LogicalType.INT64))))));
    assertTrue(
        TypeAdmission.firstRejectionPath(reversed).startsWith("path value field 0 is _RELS"),
        TypeAdmission.firstRejectionPath(reversed));
    LogicalType uuidNodes = LogicalType.recursiveRel(node(UUID), rel());
    assertEquals(
        "field _NODES: list element: field p2: POINTER is not a value property type in"
            + " RECURSIVE_REL",
        TypeAdmission.firstRejectionPath(uuidNodes));
    assertEquals(UUID, TypeAdmission.firstNonQuery(uuidNodes));
    LogicalType listOfPaths = LogicalType.list(recursiveRel());
    for (LogicalType type : List.of(fieldless, reversed, uuidNodes, listOfPaths)) {
      assertFalse(TypeAdmission.isQueryAdmitted(type), type.toString());
      assertFalse(TypeAdmission.isStorageReadable(type), type.toString());
    }
    assertEquals(
        "graph value below another type in RECURSIVE_REL[]",
        TypeAdmission.firstRejectionPath(listOfPaths));
  }

  private static LogicalType recursiveRel() {
    return LogicalType.withExtraTypeInfo(
        LogicalTypeId.RECURSIVE_REL,
        new LogicalType.StructTypeInfo(
            List.of(
                new LogicalType.StructField("_NODES", LogicalType.list(node(LogicalType.INT64))),
                new LogicalType.StructField("_RELS", LogicalType.list(rel())))));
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
            List.of(new LogicalType.StructField("x", LogicalType.of(LogicalTypeId.FLOAT))));
    assertEquals(
        LogicalType.of(LogicalTypeId.FLOAT),
        TypeAdmission.firstNonQuery(union, FLOATING_SCAN_ONLY),
        "the member is scan-only");
    assertNull(
        TypeAdmission.firstRejectionPath(union, true, FLOATING_SCAN_ONLY),
        "the UINT16 tag is not a member");
    assertTrue(TypeAdmission.isQueryAdmitted(union));
  }

  @Test
  void graphAndCatalogDescendantsAreRejected() {
    for (LogicalType type :
        List.of(
            LogicalType.list(LogicalType.NODE),
            LogicalType.list(LogicalType.REL),
            LogicalType.struct(List.of(new LogicalType.StructField("n", LogicalType.NODE))),
            LogicalType.union(List.of(new LogicalType.StructField("n", LogicalType.REL))),
            LogicalType.list(UUID),
            LogicalType.struct(List.of(new LogicalType.StructField("id", UUID))))) {
      assertFalse(TypeAdmission.isQueryAdmitted(type), type.toString());
      assertFalse(TypeAdmission.isStorageReadable(type), type.toString());
      assertTrue(TypeAdmission.firstNonQuery(type) != null, type.toString());
    }
  }

  /** Change 124: "Timestamp property fields" and "Timestamp leaves in nested shapes". */
  @Test
  void timestampPropertyFieldsAndNestedLeavesAreAdmitted() {
    LogicalType node =
        node(LogicalType.of(LogicalTypeId.TIMESTAMP), LogicalType.of(LogicalTypeId.TIMESTAMP_TZ));
    LogicalType rel = rel(LogicalType.of(LogicalTypeId.TIMESTAMP_NS));
    for (LogicalType value : List.of(node, rel)) {
      assertTrue(TypeAdmission.isQueryAdmitted(value), value.toString());
      assertNull(TypeAdmission.firstRejectionPath(value), value.toString());
    }
    for (LogicalType type :
        List.of(
            LogicalType.list(LogicalType.of(LogicalTypeId.TIMESTAMP)),
            LogicalType.array(LogicalType.of(LogicalTypeId.TIMESTAMP_NS), 2),
            LogicalType.struct(
                List.of(
                    new LogicalType.StructField("a", LogicalType.of(LogicalTypeId.TIMESTAMP_TZ)),
                    new LogicalType.StructField("b", LogicalType.of(LogicalTypeId.TIMESTAMP_SEC)))),
            LogicalType.map(LogicalType.STRING, LogicalType.of(LogicalTypeId.TIMESTAMP_MS)))) {
      assertTrue(TypeAdmission.isQueryAdmitted(type), type.toString());
      assertNull(TypeAdmission.firstNonQuery(type), type.toString());
    }
  }

  @Test
  void exactNumericLeavesAreAdmittedInNestedShapes() {
    for (LogicalType type :
        List.of(
            LogicalType.list(LogicalType.decimal(9, 2)),
            LogicalType.struct(
                List.of(
                    new LogicalType.StructField("a", LogicalType.decimal(38, 10)),
                    new LogicalType.StructField("b", LogicalType.of(LogicalTypeId.INT128)))),
            LogicalType.map(LogicalType.STRING, LogicalType.decimal(4, 1)),
            LogicalType.list(LogicalType.of(LogicalTypeId.UINT128)))) {
      assertTrue(TypeAdmission.isQueryAdmitted(type), type.toString());
      assertTrue(TypeAdmission.isStorageReadable(type), type.toString());
      assertNull(TypeAdmission.firstNonQuery(type), type.toString());
    }
  }

  @Test
  void storageReadableButNotQueryableShapesNameTheOffendingLeaf() {
    LogicalType structFloat = struct("a", LogicalType.of(LogicalTypeId.FLOAT));
    LogicalType mapDouble =
        LogicalType.map(LogicalType.STRING, LogicalType.of(LogicalTypeId.DOUBLE));
    for (LogicalType type : List.of(structFloat, mapDouble)) {
      assertNull(TypeAdmission.firstRejectionPath(type, true, FLOATING_SCAN_ONLY), type.toString());
      assertTrue(TypeAdmission.isQueryAdmitted(type), type.toString());
    }
    assertEquals(
        LogicalType.of(LogicalTypeId.FLOAT),
        TypeAdmission.firstNonQuery(structFloat, FLOATING_SCAN_ONLY));
    assertEquals(
        LogicalType.of(LogicalTypeId.DOUBLE),
        TypeAdmission.firstNonQuery(mapDouble, FLOATING_SCAN_ONLY));
    String path = TypeAdmission.firstRejectionPath(structFloat, false, FLOATING_SCAN_ONLY);
    assertTrue(path.contains("STRUCT(a FLOAT)"), path);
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
