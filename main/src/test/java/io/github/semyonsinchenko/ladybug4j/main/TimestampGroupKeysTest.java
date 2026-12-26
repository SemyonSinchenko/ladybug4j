package io.github.semyonsinchenko.ladybug4j.main;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.binder.bound.ParameterValues;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.function.Consumer;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Timestamp keys over in-memory data, with 1 and 3 workers in interpreted, eager and adaptive
 * execution: grouping, {@code DISTINCT} and {@code MIN}/{@code MAX} over the stored values of every
 * timestamp type, with the result columns keeping their timestamp types. The ordering and window
 * queries over native's captures are in {@link TimestampKeysFixtureQueriesTest}.
 */
@Timeout(900)
class TimestampGroupKeysTest {

  private static final List<CodegenOptions.Mode> MODES =
      List.of(
          CodegenOptions.Mode.INTERPRETED, CodegenOptions.Mode.EAGER, CodegenOptions.Mode.ADAPTIVE);

  /** More rows than one batch, so groups span batches and workers. */
  private static final int ROWS = 3000;

  private static final List<String> UNITS = List.of("ts", "sec", "ms", "ns", "tz");

  private static final List<LogicalTypeId> UNIT_TYPES =
      List.of(
          LogicalTypeId.TIMESTAMP,
          LogicalTypeId.TIMESTAMP_SEC,
          LogicalTypeId.TIMESTAMP_MS,
          LogicalTypeId.TIMESTAMP_NS,
          LogicalTypeId.TIMESTAMP_TZ);

  /** Raw values a {@code _mix} column repeats: negative, around the epoch, positive, and limits. */
  private static final long[] MIX = {
    Long.MIN_VALUE + 1, -1_000_000_000L, -1L, 0L, 1L, 86_400L, 1_577_836_800L, Long.MAX_VALUE
  };

  private static final List<String> columnsN = new ArrayList<>();
  private static final List<LogicalTypeId> typesN = new ArrayList<>();
  private static final Map<String, Object[]> valuesN = new HashMap<>();
  private static final InMemoryStorage STORAGE = storage();
  private static final PlannerStatistics STATISTICS = InMemoryStatistics.of(STORAGE);

  /**
   * {@code N(id INT64, <unit>_mix, <unit>_full)} for every timestamp unit: a {@code _mix} column
   * draws from {@link #MIX} with every eleventh row null; a {@code _full} column draws across the
   * whole {@code INT64} range with every seventh row null, plus one repeated value.
   */
  private static InMemoryStorage storage() {
    List<TestCatalog.Property> properties = new ArrayList<>();
    properties.add(property("id", LogicalTypeId.INT64));
    columnsN.add("id");
    typesN.add(LogicalTypeId.INT64);
    for (int u = 0; u < UNITS.size(); u++) {
      for (String kind : List.of("_mix", "_full")) {
        columnsN.add(UNITS.get(u) + kind);
        typesN.add(UNIT_TYPES.get(u));
        properties.add(property(UNITS.get(u) + kind, UNIT_TYPES.get(u)));
      }
    }
    TestCatalog schema =
        new TestCatalog().node("N", "id", properties.toArray(new TestCatalog.Property[0]));
    SplittableRandom random = new SplittableRandom(124);
    Object[] ids = new Object[ROWS];
    for (int row = 0; row < ROWS; row++) {
      ids[row] = (long) row;
    }
    valuesN.put("id", ids);
    InMemoryTables.Builder builder = InMemoryTables.builder(schema).column("N", "id", ids);
    for (int c = 1; c < columnsN.size(); c++) {
      boolean mix = columnsN.get(c).endsWith("_mix");
      Object[] values = new Object[ROWS];
      for (int row = 0; row < ROWS; row++) {
        if (mix) {
          values[row] = row % 11 == 10 ? null : MIX[random.nextInt(MIX.length)];
        } else {
          values[row] =
              row % 7 == 6
                  ? null
                  : row % 5 == 0 ? 42L : random.nextLong(Long.MIN_VALUE + 1, Long.MAX_VALUE);
        }
      }
      valuesN.put(columnsN.get(c), values);
      builder.column("N", columnsN.get(c), values);
    }
    return InMemoryStorage.of(builder.build());
  }

  /** Runs {@code check} with a query runner of every mode with 1 and 3 workers. */
  private static void forEveryMode(Consumer<Function<String, InMemoryQueries.Outcome>> check) {
    for (CodegenOptions.Mode mode : MODES) {
      for (int threads : new int[] {1, 3}) {
        try {
          check.accept(
              query ->
                  InMemoryQueries.executeRepeatedly(
                          STORAGE,
                          STATISTICS,
                          query,
                          ParameterValues.empty(),
                          ExecutionOptions.withThreads(threads),
                          CodegenOptions.defaults()
                              .withMode(mode)
                              .withAdaptiveTimeBudget(java.time.Duration.ZERO),
                          1)
                      .getFirst());
        } catch (RuntimeException | AssertionError failure) {
          throw new AssertionError(mode + ", " + threads + " workers", failure);
        }
      }
    }
  }

  /** The stored values of column {@code name} of table {@code N}, null for a null cell. */
  private static List<Long> columnN(String name) {
    List<Long> out = new ArrayList<>();
    for (Object value : valuesN.get(name)) {
      out.add((Long) value);
    }
    return out;
  }

  private static final Comparator<List<Object>> BY_FIRST =
      Comparator.comparing(
          row -> (Long) row.getFirst(), Comparator.nullsLast(Comparator.naturalOrder()));

  /**
   * Hash-aggregate scenarios "Timestamp group keys" and "Timestamp ordering" over stored values:
   * every timestamp column of table {@code N} grouped with {@code COUNT(*)}, its {@code DISTINCT}
   * values, and {@code COUNT(DISTINCT)}, {@code MIN} and {@code MAX}, which keep the column's type;
   * the expectations come from the builder's input values.
   */
  @Test
  void groupingDistinctMinAndMaxOverEveryTimestampColumn() {
    forEveryMode(
        run -> {
          for (int c = 1; c < columnsN.size(); c++) {
            String column = columnsN.get(c);
            LogicalTypeId type = typesN.get(c);
            List<Long> values = columnN(column);
            Map<Long, Long> groups = new HashMap<>();
            Set<Long> distinct = new HashSet<>();
            Long min = null;
            Long max = null;
            for (Long value : values) {
              groups.merge(value, 1L, Long::sum);
              if (value != null) {
                distinct.add(value);
                min = min == null || value < min ? value : min;
                max = max == null || value > max ? value : max;
              }
            }
            List<List<Object>> expectedGroups = new ArrayList<>();
            for (Map.Entry<Long, Long> group : groups.entrySet()) {
              expectedGroups.add(Arrays.asList(group.getKey(), group.getValue()));
            }
            expectedGroups.sort(BY_FIRST);
            InMemoryQueries.Outcome grouped =
                run.apply("MATCH (n:N) RETURN n." + column + ", count(*)");
            List<List<Object>> actual = new ArrayList<>(grouped.rows());
            actual.sort(BY_FIRST);
            assertEquals(expectedGroups, actual, column);
            assertEquals(type, grouped.plan().columnTypes().get(0), column);
            assertEquals(
                groups.size(),
                run.apply("MATCH (n:N) RETURN DISTINCT n." + column).rows().size(),
                column);
            InMemoryQueries.Outcome extremes =
                run.apply(
                    "MATCH (n:N) RETURN count(DISTINCT n."
                        + column
                        + "), min(n."
                        + column
                        + "), max(n."
                        + column
                        + ")");
            assertEquals(
                List.of(Arrays.asList((long) distinct.size(), min, max)), extremes.rows(), column);
            assertEquals(type, extremes.plan().columnTypes().get(1), column);
            assertEquals(type, extremes.plan().columnTypes().get(2), column);
          }
        });
  }
}
