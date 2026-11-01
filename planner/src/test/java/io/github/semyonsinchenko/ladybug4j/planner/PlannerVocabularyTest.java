package io.github.semyonsinchenko.ladybug4j.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.StableCode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

class PlannerVocabularyTest {

  private static final String MANIFEST =
      "fixtures/native-v49/planner/planner-fixture-manifest.json";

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
   * Each contiguous enum's last constant is cited in the planner fixture manifest as its native
   * {@code NAME = code,} line, so codes and names match the tag.
   */
  @Test
  void lastNativeCodesMatchTheManifestFacts() throws IOException {
    String manifest = Files.readString(repositoryRoot().resolve(MANIFEST));
    for (StableCode[] values :
        List.<StableCode[]>of(
            JoinType.values(),
            SemiMaskPosition.values(),
            SipDependency.values(),
            SipDirection.values(),
            SemiMaskKeyType.values(),
            AccumulateType.values())) {
      StableCode last = values[values.length - 1];
      String fact = "\"text\": \"" + last.stableName() + " = " + last.stableCode() + ",\"";
      assertTrue(manifest.contains(fact), fact);
      assertEquals(values.length - 1, last.stableCode(), last.stableName());
    }
  }

  private static Path repositoryRoot() {
    for (Path dir = Path.of("").toAbsolutePath(); dir != null; dir = dir.getParent()) {
      if (Files.exists(dir.resolve("settings.gradle.kts"))) {
        return dir;
      }
    }
    throw new IllegalStateException("cannot locate the repository root");
  }

  private static List<Integer> codes(StableCode[] values) {
    return Arrays.stream(values).map(StableCode::stableCode).toList();
  }
}
