package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.common.compat.StableCode;

/**
 * Native {@code planner::LogicalOperatorType} of Ladybug {@code v0.21.1}: every constant with its
 * implicit native ordinal as stable code and the {@code logicalOperatorTypeToString} print name.
 */
public enum LogicalOperatorType implements StableCode {
  ACCUMULATE(0, "ACCUMULATE"),
  AGGREGATE(1, "AGGREGATE"),
  ALTER(2, "ALTER"),
  ANALYZE(3, "ANALYZE"),
  ATTACH_DATABASE(4, "ATTACH_DATABASE"),
  COPY_FROM(5, "COPY_FROM"),
  COPY_TO(6, "COPY_TO"),
  COUNT_ANTI_EDGE_CHAIN(7, "COUNT_ANTI_EDGE_CHAIN"),
  COUNT_EXTEND_CHAIN(8, "COUNT_EXTEND_CHAIN"),
  COUNT_REL_TABLE(9, "COUNT_REL_TABLE"),
  CREATE_GRAPH(10, "CREATE_GRAPH"),
  CREATE_INDEX(11, "CREATE_INDEX"),
  CREATE_MACRO(12, "CREATE_MACRO"),
  CREATE_SEQUENCE(13, "CREATE_SEQUENCE"),
  CREATE_TABLE(14, "CREATE_TABLE"),
  CREATE_TYPE(15, "CREATE_TYPE"),
  CROSS_PRODUCT(16, "CROSS_PRODUCT"),
  DELETE(17, "DELETE_NODE"),
  DETACH_DATABASE(18, "DETACH_DATABASE"),
  DISTINCT(19, "DISTINCT"),
  DROP(20, "DROP"),
  DUMMY_SCAN(21, "DUMMY_SCAN"),
  DUMMY_SINK(22, "DUMMY_SINK"),
  EMPTY_RESULT(23, "EMPTY_RESULT"),
  EXPLAIN(24, "EXPLAIN"),
  EXPRESSIONS_SCAN(25, "EXPRESSIONS_SCAN"),
  EXTEND(26, "EXTEND"),
  EXTENSION(27, "LOAD"),
  EXPORT_DATABASE(28, "EXPORT_DATABASE"),
  FILTER(29, "FILTER"),
  FLATTEN(30, "FLATTEN"),
  HASH_JOIN(31, "HASH_JOIN"),
  IMPORT_DATABASE(32, "IMPORT_DATABASE"),
  INDEX_LOOK_UP(33, "INDEX_LOOK_UP"),
  INTERSECT(34, "INTERSECT"),
  INSERT(35, "INSERT"),
  LIMIT(36, "LIMIT"),
  MERGE(37, "MERGE"),
  MULTIPLICITY_REDUCER(38, "MULTIPLICITY_REDUCER"),
  NODE_LABEL_FILTER(39, "NODE_LABEL_FILTER"),
  NOOP(40, "NOOP"),
  ORDER_BY(41, "ORDER_BY"),
  PARTITIONER(42, "PARTITIONER"),
  PACKED_EXTEND(43, "PACKED_EXTEND"),
  PATH_PROPERTY_PROBE(44, "PATH_PROPERTY_PROBE"),
  PROJECTION(45, "PROJECTION"),
  QUERY_PRIMARY_KEY_LOOKUP(46, "QUERY_PRIMARY_KEY_LOOKUP"),
  REACHABLE_COUNT(47, "REACHABLE_COUNT"),
  RECURSIVE_EXTEND(48, "RECURSIVE_EXTEND"),
  REL_DEGREE_TABLE(49, "REL_DEGREE_TABLE"),
  SCAN_NODE_TABLE(50, "SCAN_NODE_TABLE"),
  SEMI_MASKER(51, "SEMI_MASKER"),
  SET_PROPERTY(52, "SET_PROPERTY"),
  STANDALONE_CALL(53, "STANDALONE_CALL"),
  TABLE_FUNCTION_CALL(54, "TABLE_FUNCTION_CALL"),
  TRANSACTION(55, "TRANSACTION"),
  UNION_ALL(56, "UNION_ALL"),
  UNWIND(57, "UNWIND"),
  USE_DATABASE(58, "USE_DATABASE"),
  USE_GRAPH(59, "USE_GRAPH"),
  EXTENSION_CLAUSE(60, "EXTENSION_CLAUSE"),
  UNWIND_DEDUPLICATE(61, "UNWIND_DEDUPLICATE");

  private final int nativeCode;
  private final String printName;

  LogicalOperatorType(int nativeCode, String printName) {
    this.nativeCode = nativeCode;
    this.printName = printName;
  }

  @Override
  public int stableCode() {
    return nativeCode;
  }

  @Override
  public String stableName() {
    return name();
  }

  /** Native {@code LogicalOperatorUtils::logicalOperatorTypeToString}. */
  public String printName() {
    return printName;
  }
}
