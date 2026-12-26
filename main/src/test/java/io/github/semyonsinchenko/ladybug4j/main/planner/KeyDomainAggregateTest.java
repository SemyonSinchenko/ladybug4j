package io.github.semyonsinchenko.ladybug4j.main.planner;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassSequence;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Grouping by one key of a small domain reuses each worker's group handles instead of hashing
 * (processor "Small key domains skip hashing"): a key of a small type ({@code INT8}, {@code UINT8},
 * {@code BOOL}), or an integer key of a wider type whose values fit a window. The rows equal those
 * grouped by the same key cast to {@code DOUBLE}, which hashes, with null keys, selections, several
 * workers, and a directory so small that it resets during the run; a wider key whose values do not
 * fit the window hashes every batch after the first.
 */
@Timeout(300)
class KeyDomainAggregateTest {

  private static final int ROWS = 30_000;

  private static InMemoryTables tables;
  private static InMemoryStorage storage;
  private static PlannerStatistics statistics;

  @BeforeAll
  static void openTables() {
    TestCatalog catalog =
        new TestCatalog()
            .node(
                "X",
                "id",
                property("id", LogicalTypeId.INT64),
                property("k", LogicalTypeId.INT8),
                property("u", LogicalTypeId.UINT8),
                property("b", LogicalTypeId.BOOL),
                property("v", LogicalTypeId.INT64),
                property("s", LogicalTypeId.INT16),
                property("w", LogicalTypeId.UINT32),
                property("i", LogicalTypeId.INT32))
            .rel("E", "X", "X");
    Object[] ids = new Object[ROWS];
    Object[] ks = new Object[ROWS];
    Object[] us = new Object[ROWS];
    Object[] bs = new Object[ROWS];
    Object[] vs = new Object[ROWS];
    Object[] ss = new Object[ROWS];
    Object[] ws = new Object[ROWS];
    Object[] is = new Object[ROWS];
    for (int i = 0; i < ROWS; i++) {
      ids[i] = (long) i;
      // Every INT8 value, the extremes included, and a null key now and then.
      ks[i] = i % 97 == 0 ? null : (long) ((i * 31) % 256 - 128);
      us[i] = (long) ((i * 7) % 256);
      bs[i] = i % 13 == 0 ? null : i % 3 == 0;
      vs[i] = (long) (i % 1000) - 400;
      // A window's worth of INT16 values around zero with nulls, UINT32 values near the type's top,
      // and INT32 values of a range far wider than a window.
      ss[i] = i % 89 == 0 ? null : (long) ((i * 17) % 1024 - 512);
      ws[i] = 4_294_967_295L - (i * 13) % 700;
      is[i] = (long) (i * 7919) % 1_000_003 - 500_000;
    }
    InMemoryTables.Builder builder =
        InMemoryTables.builder(catalog)
            .column("X", "id", ids)
            .column("X", "k", ks)
            .column("X", "u", us)
            .column("X", "b", bs)
            .column("X", "v", vs)
            .column("X", "s", ss)
            .column("X", "w", ws)
            .column("X", "i", is);
    for (int i = 0; i < ROWS; i++) {
      // Two to four neighbours each, so a source key is flat over its neighbours.
      for (int n = 0; n < 2 + i % 3; n++) {
        builder.edge("E", i, (i * 7 + n * 13 + 1) % ROWS);
      }
    }
    tables = builder.build();
    storage = InMemoryStorage.of(tables);
    statistics = InMemoryStatistics.of(storage);
  }

  @AfterAll
  static void closeTables() {
    tables.close();
  }

  private static List<String> rows(String query, ExecutionOptions options) {
    InMemoryQueries.Outcome outcome =
        InMemoryQueries.execute(
            storage,
            statistics,
            query,
            options,
            CodegenOptions.defaults(),
            PassSequence.nativeOrder());
    long domainBatches = outcome.profile().total(QueryProfile.Metric.AGGREGATE_KEY_DOMAIN_BATCHES);
    if (query.contains("CAST(") || query.contains("CASE ") || query.matches(".*\\bx\\.i\\b.*")) {
      // A DOUBLE key hashes; an INT32 key of a range wider than a window gives its domain up.
      assertEquals(0, domainBatches, query);
    } else if (options.aggregateDirectorySlots() > 512) {
      // A key of a small type takes its handles from the worker's domain after the first batches,
      // unless the directory is so small that it resets in every batch.
      assertTrue(domainBatches > 0, query + " " + options);
    }
    List<String> rendered = new ArrayList<>();
    for (List<Object> row : outcome.rows()) {
      List<Object> normalized = new ArrayList<>(row);
      // The key compares by value whatever its width.
      Object key = normalized.getFirst();
      normalized.set(0, key instanceof Number number ? number.longValue() : key);
      rendered.add(normalized.toString());
    }
    rendered.sort(Comparator.naturalOrder());
    return rendered;
  }

  private static void assertSameAsWidened(String key, String filter) {
    assertSameAsWidened(
        "MATCH (x:X)", key, filter, ", count(*), count(x.v), sum(x.v), min(x.v), max(x.v)");
  }

  private static void assertSameAsWidened(
      String match, String key, String filter, String aggregates) {
    String small = match + filter + " RETURN " + key + aggregates;
    String wide = match + filter + " RETURN CAST(" + key + " AS DOUBLE)" + aggregates;
    for (ExecutionOptions options :
        List.of(
            ExecutionOptions.withThreads(1),
            ExecutionOptions.withThreads(4).withRowsPerWorker(1),
            // The smallest directory resets within a batch once 8 groups are open.
            ExecutionOptions.withThreads(2).withAggregateDirectorySlots(16))) {
      List<String> actual = rows(small, options);
      assertFalse(actual.isEmpty(), small);
      assertEquals(rows(wide, options), actual, small + " " + options);
    }
  }

  @Test
  void anInt8KeyGroupsAsItsWidenedKey() {
    assertSameAsWidened("x.k", "");
    assertSameAsWidened("x.k", " WHERE x.v % 3 = 0");
  }

  @Test
  void aUint8KeyGroupsAsItsWidenedKey() {
    assertSameAsWidened("x.u", "");
    assertSameAsWidened("x.u", " WHERE x.id % 5 <> 1");
  }

  @Test
  void widerIntegerKeysWithinAWindowGroupAsTheirWidenedKey() {
    assertSameAsWidened("x.v", "");
    assertSameAsWidened("x.s", " WHERE x.id % 7 <> 2");
    assertSameAsWidened("x.w", "");
    assertSameAsWidened("x.v % 50", "");
  }

  @Test
  void anIntegerKeyWiderThanAWindowHashes() {
    assertSameAsWidened("x.i", "");
    assertSameAsWidened("x.i % 300000", "");
  }

  @Test
  void aSourceKeyFlatOverItsNeighboursGroupsAsItsWidenedKey() {
    String match = "MATCH (x:X)-[:E]->(y:X)";
    String aggregates = ", count(*), sum(y.v), max(y.v)";
    assertSameAsWidened(match, "x.k", "", aggregates);
    assertSameAsWidened(match, "x.u", " WHERE y.v > 0", aggregates);
  }

  @Test
  void aBooleanKeyWithoutNullsGroupsAsItsWidenedKey() {
    String aggregates = ", count(*), sum(x.v)";
    String key = "x.v % 2 = 0";
    String small = "MATCH (x:X) RETURN " + key + aggregates;
    String wide = "MATCH (x:X) RETURN CASE WHEN " + key + " THEN 1.0 ELSE 0.0 END" + aggregates;
    for (ExecutionOptions options :
        List.of(ExecutionOptions.withThreads(1), ExecutionOptions.withThreads(4))) {
      List<String> actual = new ArrayList<>();
      for (String row : rows(small, options)) {
        actual.add(row.replace("[true,", "[1,").replace("[false,", "[0,"));
      }
      actual.sort(Comparator.naturalOrder());
      assertEquals(2, actual.size(), actual.toString());
      assertEquals(rows(wide, options), actual, small + " " + options);
    }
  }

  @Test
  void aBooleanKeyKeepsItsNullGroup() {
    String query = "MATCH (x:X) RETURN x.b, count(*), sum(x.v)";
    long nulls = 0;
    long trues = 0;
    for (int i = 0; i < ROWS; i++) {
      if (i % 13 == 0) {
        nulls++;
      } else if (i % 3 == 0) {
        trues++;
      }
    }
    for (ExecutionOptions options :
        List.of(ExecutionOptions.withThreads(1), ExecutionOptions.withThreads(4))) {
      List<String> rows = rows(query, options);
      assertEquals(3, rows.size(), rows.toString());
      long counted = 0;
      for (String row : rows) {
        counted += Long.parseLong(row.split(", ")[1]);
      }
      assertEquals(ROWS, counted);
      final long expectedNulls = nulls;
      final long expectedTrues = trues;
      assertEquals(
          1, rows.stream().filter(row -> row.startsWith("[null, " + expectedNulls + ",")).count());
      assertEquals(
          1, rows.stream().filter(row -> row.startsWith("[true, " + expectedTrues + ",")).count());
    }
  }
}
