package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.storage.model.ColumnPredicate;
import io.github.semyonsinchenko.ladybug4j.storage.model.ColumnPredicateSet;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Zone maps over the native statistics of {@code FLOAT}, {@code DOUBLE}, {@code INT128} and decimal
 * segments, on the committed fixtures {@code floats-db} and {@code exact-db}: a scan carrying one
 * pushed comparison returns every row the engine's comparison accepts (IEEE for floating values, so
 * a NaN row passes only {@code <>}), whatever the segments it skips, and the checks skip segments.
 * {@code UINT128} statistics are native placeholders and never skip.
 */
class FloatingAndWideZoneMapFixtureTest {

  private static final MemoryGovernor GOVERNOR = new MemoryGovernor(1L << 32, new MemoryMetrics());
  private static final MemoryScope SCOPE = MemoryScope.create("zone-fixtures", ScopeRole.QUERY);

  private static final int[] COMPARISONS = {
    ColumnPredicate.EQUALS,
    ColumnPredicate.NOT_EQUALS,
    ColumnPredicate.GREATER_THAN,
    ColumnPredicate.GREATER_THAN_EQUALS,
    ColumnPredicate.LESS_THAN,
    ColumnPredicate.LESS_THAN_EQUALS
  };

  @Test
  void floatingZoneMapsNeverDropARowTheComparisonAccepts() {
    long skipped = 0;
    for (String table : List.of("F", "S")) {
      Expected expected =
          Expected.load("floats-db", "ladybug4j.floats-scan-expected-values/1", table);
      try (NodeScanFixtures.Opened opened = NodeScanFixtures.open("floats-db", table)) {
        for (int c = 1; c < expected.types().size(); c++) {
          LogicalTypeId type = expected.types().get(c).id();
          double[] values = new double[expected.rows().size()];
          BitSet present = new BitSet();
          for (int row = 0; row < values.length; row++) {
            String bits = expected.rows().get(row).get(c);
            if (bits != null) {
              present.set(row);
              values[row] =
                  type == LogicalTypeId.DOUBLE
                      ? Double.longBitsToDouble(Long.parseUnsignedLong(bits, 16))
                      : Float.intBitsToFloat(Integer.parseUnsignedInt(bits, 16));
            }
          }
          for (double constant : floatingConstants(opened, c, values, present)) {
            for (int operator : COMPARISONS) {
              BitSet accepted = new BitSet();
              for (int row = present.nextSetBit(0); row >= 0; row = present.nextSetBit(row + 1)) {
                if (ieee(operator, values[row], constant)) {
                  accepted.set(row);
                }
              }
              ColumnPredicate predicate = ColumnPredicate.compareFloating(operator, constant);
              skipped += assertScanKeeps(opened.table(), c, predicate, accepted, table + "." + c);
            }
          }
        }
      }
    }
    assertTrue(skipped > 0, "no floating segment was skipped");
  }

  @Test
  void wideAndDecimalZoneMapsNeverDropARowTheComparisonAccepts() {
    long skipped = 0;
    for (String table : List.of("N", "X")) {
      Expected expected = Expected.load("exact-db", null, table);
      try (NodeScanFixtures.Opened opened = NodeScanFixtures.open("exact-db", table)) {
        for (int c = 1; c < expected.types().size(); c++) {
          LogicalType type = expected.types().get(c);
          if (type.id() != LogicalTypeId.INT128 && type.id() != LogicalTypeId.DECIMAL) {
            continue;
          }
          int scale =
              type.id() == LogicalTypeId.DECIMAL
                  ? ((LogicalType.DecimalTypeInfo) type.extraTypeInfo()).scale()
                  : 0;
          boolean wide = type.physicalType() == PhysicalTypeId.INT128;
          BigInteger[] values = new BigInteger[expected.rows().size()];
          for (int row = 0; row < values.length; row++) {
            String text = expected.rows().get(row).get(c);
            values[row] =
                text == null
                    ? null
                    : new BigDecimal(text).movePointRight(scale).toBigIntegerExact();
          }
          for (BigInteger constant : exactConstants(values)) {
            if (!wide && constant.bitLength() > 63) {
              continue;
            }
            for (int operator : COMPARISONS) {
              BitSet accepted = new BitSet();
              for (int row = 0; row < values.length; row++) {
                if (values[row] != null && exact(operator, values[row].compareTo(constant))) {
                  accepted.set(row);
                }
              }
              ColumnPredicate predicate =
                  wide
                      ? ColumnPredicate.compareWide(
                          operator, constant.longValue(), constant.shiftRight(64).longValue())
                      : ColumnPredicate.compare(operator, constant.longValue());
              skipped += assertScanKeeps(opened.table(), c, predicate, accepted, table + "." + c);
            }
          }
        }
      }
    }
    assertTrue(skipped > 0, "no INT128 or decimal segment was skipped");
  }

  @Test
  void uint128PlaceholderStatisticsNeverSkip() {
    int checked = 0;
    Expected expected = Expected.load("exact-db", null, "N");
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.open("exact-db", "N")) {
      for (int c = 1; c < expected.types().size(); c++) {
        if (expected.types().get(c).id() != LogicalTypeId.UINT128) {
          continue;
        }
        // Every value lies above the placeholder maximum UINT64_MAX, read as a signed bound.
        ColumnPredicate predicate =
            ColumnPredicate.compareWide(ColumnPredicate.GREATER_THAN, -1L, Long.MAX_VALUE >>> 1);
        long skipped = assertScanKeeps(opened.table(), c, predicate, new BitSet(), "N." + c);
        assertTrue(skipped == 0, "N." + c + " skipped on placeholder statistics");
        checked++;
      }
    }
    assertTrue(checked == 2, "checked " + checked + " UINT128 columns");
  }

  /**
   * Scans {@code column} under {@code predicate} and asserts every accepted row comes back; returns
   * the segments the scan skipped.
   */
  private static long assertScanKeeps(
      NodeTable table, int column, ColumnPredicate predicate, BitSet accepted, String where) {
    BitSet returned = new BitSet();
    long skipped;
    try (NodeTableScanState scan =
        TestReads.scan(
            table,
            List.of(0, column),
            Map.of(1, ColumnPredicateSet.of(List.of(predicate))),
            null)) {
      DataChunk chunk = chunkFor(scan);
      try {
        while (scan.next(chunk)) {
          ValueVector ids = chunk.vector(0);
          for (int i = 0; i < chunk.rowCount(); i++) {
            returned.set(Math.toIntExact(ids.getLong(i)));
          }
        }
      } finally {
        chunk.close();
      }
      skipped = scan.metrics().segmentsSkipped() + scan.metrics().chunkedGroupsSkipped();
    }
    BitSet missing = (BitSet) accepted.clone();
    missing.andNot(returned);
    assertFalse(!missing.isEmpty(), where + " " + predicate + " dropped accepted rows " + missing);
    return skipped;
  }

  /**
   * Every segment's stored bounds and their neighbours, signed zeros, infinities, NaN, and a sample
   * of the column's values.
   */
  private static Set<Double> floatingConstants(
      NodeScanFixtures.Opened opened, int column, double[] values, BitSet present) {
    Set<Double> constants = new LinkedHashSet<>();
    for (StorageMetadata.NodeGroupMetadata group : opened.storage().nodeGroups()) {
      for (StorageMetadata.ColumnChunkData segment :
          group.checkpointed().body().chunks().get(column).segments()) {
        for (double bound :
            new double[] {
              Double.longBitsToDouble(segment.metadata().compression().min().low()),
              Double.longBitsToDouble(segment.metadata().compression().max().low())
            }) {
          constants.add(bound);
          constants.add(Math.nextUp(bound));
          constants.add(Math.nextDown(bound));
        }
      }
    }
    for (double special :
        new double[] {0.0, -0.0, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY}) {
      constants.add(special);
    }
    int step = Math.max(1, present.cardinality() / 16);
    int seen = 0;
    for (int row = present.nextSetBit(0); row >= 0; row = present.nextSetBit(row + 1)) {
      if (seen++ % step == 0) {
        constants.add(values[row]);
      }
    }
    return constants;
  }

  /** The extreme and boundary values of the column, their neighbours, zero, and a sample. */
  private static Set<BigInteger> exactConstants(BigInteger[] values) {
    Set<BigInteger> constants = new LinkedHashSet<>();
    BigInteger min = null;
    BigInteger max = null;
    List<BigInteger> present = new ArrayList<>();
    for (BigInteger value : values) {
      if (value != null) {
        present.add(value);
        min = min == null ? value : min.min(value);
        max = max == null ? value : max.max(value);
      }
    }
    constants.add(BigInteger.ZERO);
    if (min != null) {
      for (BigInteger bound : List.of(min, max)) {
        constants.add(bound);
        constants.add(bound.add(BigInteger.ONE));
        constants.add(bound.subtract(BigInteger.ONE));
      }
      int step = Math.max(1, present.size() / 16);
      for (int i = 0; i < present.size(); i += step) {
        constants.add(present.get(i));
      }
    }
    constants.removeIf(value -> value.bitLength() > 127);
    return constants;
  }

  private static boolean ieee(int operator, double value, double constant) {
    return switch (operator) {
      case ColumnPredicate.EQUALS -> value == constant;
      case ColumnPredicate.NOT_EQUALS -> value != constant;
      case ColumnPredicate.GREATER_THAN -> value > constant;
      case ColumnPredicate.GREATER_THAN_EQUALS -> value >= constant;
      case ColumnPredicate.LESS_THAN -> value < constant;
      case ColumnPredicate.LESS_THAN_EQUALS -> value <= constant;
      default -> throw new AssertionError(operator);
    };
  }

  private static boolean exact(int operator, int order) {
    return switch (operator) {
      case ColumnPredicate.EQUALS -> order == 0;
      case ColumnPredicate.NOT_EQUALS -> order != 0;
      case ColumnPredicate.GREATER_THAN -> order > 0;
      case ColumnPredicate.GREATER_THAN_EQUALS -> order >= 0;
      case ColumnPredicate.LESS_THAN -> order < 0;
      case ColumnPredicate.LESS_THAN_EQUALS -> order <= 0;
      default -> throw new AssertionError(operator);
    };
  }

  private static DataChunk chunkFor(NodeTableScanState scan) {
    DataChunk chunk = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, GOVERNOR, SCOPE);
    for (int slot = 0; slot < scan.vectorLayouts().size(); slot++) {
      chunk.setVector(
          slot,
          ValueVector.allocate(
              scan.vectorLayouts().get(slot), chunk.capacity(), chunk.state(), GOVERNOR, SCOPE));
    }
    return chunk;
  }

  /** The expected rows of one fixture table with each column's logical type. */
  private record Expected(List<LogicalType> types, List<List<String>> rows) {

    @SuppressWarnings("unchecked")
    static Expected load(String database, String schema, String table) {
      Map<String, Object> doc =
          (Map<String, Object>)
              NodeScanFixtures.MiniJson.parse(
                  NodeScanFixtures.root().resolve(database + "/expected-values.json"));
      if (schema != null) {
        assertTrue(schema.equals(doc.get("schema")), "schema " + doc.get("schema"));
      }
      Map<String, Object> entry =
          (Map<String, Object>) ((Map<String, Object>) doc.get("tables")).get(table);
      List<LogicalType> types = new ArrayList<>();
      for (Object column : (List<Object>) entry.get("columns")) {
        types.add(type((String) ((List<Object>) column).get(1)));
      }
      List<List<String>> rows = new ArrayList<>();
      for (Object row : (List<Object>) entry.get("rows")) {
        List<String> values = new ArrayList<>();
        for (Object value : (List<Object>) row) {
          values.add((String) value);
        }
        rows.add(values);
      }
      return new Expected(types, rows);
    }

    /** {@code DECIMAL(p, s)} or a plain type name. */
    private static LogicalType type(String name) {
      if (name.startsWith("DECIMAL(")) {
        String[] parts = name.substring(8, name.length() - 1).split(",");
        return LogicalType.decimal(
            Integer.parseInt(parts[0].trim()), Integer.parseInt(parts[1].trim()));
      }
      return LogicalType.of(LogicalTypeId.valueOf(name));
    }
  }
}
