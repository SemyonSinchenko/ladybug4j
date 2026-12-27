package io.github.semyonsinchenko.ladybug4j.main.expression;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.math.BigInteger;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Run-time {@code CAST(<integer> AS STRING)} over every 8- to 64-bit integer type, at the range
 * edges, with nulls, in every tier with 1 and 4 workers.
 */
@Timeout(300)
class IntegerToStringCastTest {

  private static final InMemoryTables TABLES = table();

  private static final InMemoryStorage STORAGE = InMemoryStorage.of(TABLES);

  @AfterAll
  static void close() {
    TABLES.close();
  }

  private static InMemoryTables table() {
    CatalogSnapshot catalog =
        new TestCatalog()
            .node(
                "T",
                "id",
                property("id", LogicalTypeId.INT64),
                property("i8", LogicalTypeId.INT8),
                property("i16", LogicalTypeId.INT16),
                property("i32", LogicalTypeId.INT32),
                property("i64", LogicalTypeId.INT64),
                property("u8", LogicalTypeId.UINT8),
                property("u16", LogicalTypeId.UINT16),
                property("u32", LogicalTypeId.UINT32),
                property("u64", LogicalTypeId.UINT64))
            .build();
    return InMemoryTables.builder(catalog)
        .column("T", "id", 0L, 1L, 2L, 3L)
        .column("T", "i8", -128L, 0L, 127L, null)
        .column("T", "i16", -32768L, 7L, 32767L, null)
        .column("T", "i32", -2147483648L, 2010L, 2147483647L, null)
        .column("T", "i64", Long.MIN_VALUE, -1L, Long.MAX_VALUE, null)
        .column("T", "u8", 0L, 9L, 255L, null)
        .column("T", "u16", 0L, 10L, 65535L, null)
        .column("T", "u32", 0L, 100L, 4294967295L, null)
        .column("T", "u64", 0L, 1000L, new BigInteger("18446744073709551615"), null)
        .build();
  }

  private static List<List<Object>> query(String cypher, CodegenOptions.Mode mode, int threads) {
    List<List<Object>> rows =
        new ArrayList<>(
            InMemoryQueries.execute(
                    STORAGE,
                    InMemoryStatistics.of(STORAGE),
                    cypher,
                    ExecutionOptions.withThreads(threads),
                    CodegenOptions.defaults().withMode(mode).withAdaptiveTimeBudget(Duration.ZERO))
                .rows());
    rows.sort(Comparator.comparing(r -> (Long) r.getFirst()));
    return rows;
  }

  private static void check(String cypher, List<List<Object>> expected) {
    for (CodegenOptions.Mode mode : CodegenOptions.Mode.values()) {
      for (int threads : new int[] {1, 4}) {
        assertEquals(expected, query(cypher, mode, threads), cypher + " " + mode + " x" + threads);
      }
    }
  }

  @Test
  void signedIntegers() {
    check(
        "MATCH (t:T) RETURN t.id, CAST(t.i8 AS STRING), CAST(t.i16 AS STRING),"
            + " CAST(t.i32 AS STRING), CAST(t.i64 AS STRING)",
        List.of(
            Arrays.asList(0L, "-128", "-32768", "-2147483648", "-9223372036854775808"),
            Arrays.asList(1L, "0", "7", "2010", "-1"),
            Arrays.asList(2L, "127", "32767", "2147483647", "9223372036854775807"),
            Arrays.asList(3L, null, null, null, null)));
  }

  @Test
  void unsignedIntegers() {
    check(
        "MATCH (t:T) RETURN t.id, CAST(t.u8 AS STRING), CAST(t.u16 AS STRING),"
            + " CAST(t.u32 AS STRING), CAST(t.u64 AS STRING)",
        List.of(
            Arrays.asList(0L, "0", "0", "0", "0"),
            Arrays.asList(1L, "9", "10", "100", "1000"),
            Arrays.asList(2L, "255", "65535", "4294967295", "18446744073709551615"),
            Arrays.asList(3L, null, null, null, null)));
  }

  @Test
  void concatenatedAsInSnbIc1() {
    check(
        "MATCH (t:T) WHERE t.i32 > 0 RETURN t.id, 'year' + '\\u0001' + CAST(t.i32 AS STRING)",
        List.of(Arrays.asList(1L, "year\u00012010"), Arrays.asList(2L, "year\u00012147483647")));
  }
}
