package io.github.semyonsinchenko.ladybug4j.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.compat.StableCode;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

class PlannerVocabularyTest {

  /** {@code LogicalOperatorType} of {@code v0.21.1 logical_operator.h}, in declaration order. */
  private static final List<String> NATIVE_OPERATOR_TYPES =
      List.of(
          "ACCUMULATE",
          "AGGREGATE",
          "ALTER",
          "ANALYZE",
          "ATTACH_DATABASE",
          "COPY_FROM",
          "COPY_TO",
          "COUNT_ANTI_EDGE_CHAIN",
          "COUNT_EXTEND_CHAIN",
          "COUNT_REL_TABLE",
          "CREATE_GRAPH",
          "CREATE_INDEX",
          "CREATE_MACRO",
          "CREATE_SEQUENCE",
          "CREATE_TABLE",
          "CREATE_TYPE",
          "CROSS_PRODUCT",
          "DELETE",
          "DETACH_DATABASE",
          "DISTINCT",
          "DROP",
          "DUMMY_SCAN",
          "DUMMY_SINK",
          "EMPTY_RESULT",
          "EXPLAIN",
          "EXPRESSIONS_SCAN",
          "EXTEND",
          "EXTENSION",
          "EXPORT_DATABASE",
          "FILTER",
          "FLATTEN",
          "HASH_JOIN",
          "IMPORT_DATABASE",
          "INDEX_LOOK_UP",
          "INTERSECT",
          "INSERT",
          "LIMIT",
          "MERGE",
          "MULTIPLICITY_REDUCER",
          "NODE_LABEL_FILTER",
          "NOOP",
          "ORDER_BY",
          "PARTITIONER",
          "PACKED_EXTEND",
          "PATH_PROPERTY_PROBE",
          "PROJECTION",
          "QUERY_PRIMARY_KEY_LOOKUP",
          "REACHABLE_COUNT",
          "RECURSIVE_EXTEND",
          "REL_DEGREE_TABLE",
          "SCAN_NODE_TABLE",
          "SEMI_MASKER",
          "SET_PROPERTY",
          "STANDALONE_CALL",
          "TABLE_FUNCTION_CALL",
          "TRANSACTION",
          "UNION_ALL",
          "UNWIND",
          "USE_DATABASE",
          "USE_GRAPH",
          "EXTENSION_CLAUSE",
          "UNWIND_DEDUPLICATE");

  @Test
  void operatorTypesCarryNativeOrdinalsAndPrintNames() {
    LogicalOperatorType[] types = LogicalOperatorType.values();
    assertEquals(NATIVE_OPERATOR_TYPES.size(), types.length);
    for (int i = 0; i < types.length; i++) {
      assertEquals(NATIVE_OPERATOR_TYPES.get(i), types[i].stableName());
      assertEquals(i, types[i].stableCode(), types[i].name());
      String expectedPrint =
          switch (types[i]) {
            case DELETE -> "DELETE_NODE";
            case EXTENSION -> "LOAD";
            default -> types[i].name();
          };
      assertEquals(expectedPrint, types[i].printName());
    }
  }

  @Test
  void smallEnumsCarryNativeCodes() {
    assertEquals(List.of(0, 1, 2), codes(ExtendDirection.values()));
    assertEquals(List.of(0, 1, 2, 3), codes(JoinType.values()));
    assertEquals(List.of(0, 1, 2), codes(ScanNodeTableType.values()));
    assertEquals(List.of(0, 2, 3, 4, 5, 6), codes(SemiMaskTargetType.values()));
  }

  private static List<Integer> codes(StableCode[] values) {
    return Arrays.stream(values).map(StableCode::stableCode).toList();
  }
}
