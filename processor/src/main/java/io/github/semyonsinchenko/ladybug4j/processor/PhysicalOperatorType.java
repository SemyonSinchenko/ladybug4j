package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.compat.StableCode;

/**
 * The native {@code PhysicalOperatorType} names of the operators the physical mapper knows,
 * implemented and deferred. Explain output and profiles render these names, as native {@code
 * PhysicalOperatorUtils::operatorTypeToString} does. {@link PhysicalOperatorKind} stays the coarse
 * classification later stages use.
 *
 * <p>Codes are explicit values, never ordinals.
 */
public enum PhysicalOperatorType implements StableCode {
  SCAN_NODE_TABLE(10),
  PRIMARY_KEY_SCAN_NODE_TABLE(11),
  SCAN_REL_TABLE(12),
  TABLE_FUNCTION_CALL(13),
  EMPTY_RESULT(14),
  FILTER(20),
  PROJECTION(21),
  FLATTEN(22),
  SKIP(23),
  LIMIT(24),
  MULTIPLICITY_REDUCER(25),
  UNWIND(26),
  RESULT_COLLECTOR(30),
  INDEX_LOOKUP(40),
  HASH_JOIN_BUILD(41),
  HASH_JOIN_PROBE(42),
  SEMI_MASKER(43),
  INTERSECT_BUILD(44),
  INTERSECT(45),
  CROSS_PRODUCT(46),
  AGGREGATE(47),
  AGGREGATE_SCAN(48),
  ORDER_BY(49),
  ORDER_BY_SCAN(50),
  TOP_K(51),
  COUNT_REL_TABLE(52),
  TOP_K_SCAN(53),
  QUERY_PRIMARY_KEY_LOOKUP(54),
  RECURSIVE_EXTEND(55),
  PATH_PROPERTY_PROBE(56),
  COUNT_EXTEND_CHAIN(57),
  COUNT_ANTI_EDGE_CHAIN(58),
  UNION_ALL_SCAN(59);

  private final int stableCode;

  PhysicalOperatorType(int stableCode) {
    this.stableCode = stableCode;
  }

  @Override
  public int stableCode() {
    return stableCode;
  }

  @Override
  public String stableName() {
    return name();
  }
}
