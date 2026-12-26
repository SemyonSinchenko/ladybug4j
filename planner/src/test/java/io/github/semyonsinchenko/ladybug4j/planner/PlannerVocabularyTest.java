package io.github.semyonsinchenko.ladybug4j.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.compat.StableCode;
import io.github.semyonsinchenko.ladybug4j.planner.plan.AccumulateType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.ExtendDirection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.JoinType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.ScanNodeTableType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SemiMaskKeyType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SemiMaskPosition;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SemiMaskTargetType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SipDependency;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SipDirection;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class PlannerVocabularyTest {

  /** {@code LogicalOperatorType} of {@code v0.22.1 logical_operator.h}, in declaration order. */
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
          "GROUPED_REACHABLE_COUNT",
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
    assertEquals(List.of(0, 1, 2, 3, 4), codes(SemiMaskPosition.values()));
    assertEquals(List.of(0, 1, 2), codes(SipDependency.values()));
    assertEquals(List.of(0, 1, 2, 3), codes(SipDirection.values()));
    assertEquals(List.of(0, 1, 2), codes(SemiMaskKeyType.values()));
    assertEquals(List.of(0, 1), codes(AccumulateType.values()));
  }

  /**
   * Each contiguous enum's last constant as its native {@code NAME = code,} line at {@code v0.22.1}
   * ({@code src/include/common/enums/join_type.h:12}, {@code
   * src/include/planner/operator/sip/side_way_info_passing.h:13,23,36}, {@code
   * src/include/planner/operator/sip/logical_semi_masker.h:23}, {@code
   * src/include/common/enums/accumulate_type.h:11}), so codes and names match the tag.
   */
  @Test
  void lastNativeCodesMatchThePinnedSource() {
    Map<StableCode[], String> lastLines =
        Map.of(
            JoinType.values(), "COUNT = 3,",
            SemiMaskPosition.values(), "PROHIBIT = 4,",
            SipDependency.values(), "BUILD_DEPENDS_ON_PROBE = 2,",
            SipDirection.values(), "FORCE_BUILD_TO_PROBE = 3,",
            SemiMaskKeyType.values(), "NODE_ID_LIST = 2,",
            AccumulateType.values(), "OPTIONAL_ = 1,");
    for (Map.Entry<StableCode[], String> entry : lastLines.entrySet()) {
      StableCode[] values = entry.getKey();
      StableCode last = values[values.length - 1];
      assertEquals(entry.getValue(), last.stableName() + " = " + last.stableCode() + ",");
      assertEquals(values.length - 1, last.stableCode(), last.stableName());
    }
  }

  private static List<Integer> codes(StableCode[] values) {
    return Arrays.stream(values).map(StableCode::stableCode).toList();
  }
}
