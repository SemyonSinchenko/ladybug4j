package io.github.semyonsinchenko.ladybug4j.processor;

import static io.github.semyonsinchenko.ladybug4j.processor.AggregateTestPlans.row;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateKind;
import io.github.semyonsinchenko.ladybug4j.function.scalar.TimestampText;
import io.github.semyonsinchenko.ladybug4j.processor.AggregateTestPlans.Agg;
import io.github.semyonsinchenko.ladybug4j.processor.AggregateTestPlans.Batch;
import io.github.semyonsinchenko.ladybug4j.processor.AggregateTestPlans.ChunkSpec;
import io.github.semyonsinchenko.ladybug4j.processor.AggregateTestPlans.Source;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Change 124, design D8: timestamp group keys, {@code DISTINCT} keys and {@code MIN}/{@code MAX}
 * through the hash and simple aggregates, with 1 and 3 workers, over hand-checked rows. A timestamp
 * key hashes and compares as its stored {@code INT64} value, and {@code MIN}/{@code MAX} fold it
 * through the {@code INT64} comparison definitions.
 */
@Timeout(300)
class TimestampAggregateTest {

  private static final LogicalTypeId TS = LogicalTypeId.TIMESTAMP;
  private static final LogicalTypeId NS = LogicalTypeId.TIMESTAMP_NS;
  private static final LogicalTypeId TZ = LogicalTypeId.TIMESTAMP_TZ;

  private final MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());

  private List<String> rows(PhysicalPlan plan, int threads) {
    return AggregateTestPlans.run(plan, ExecutionOptions.withThreads(threads), governor).rows();
  }

  private static DataPos at(int chunk, int slot) {
    return new DataPos(chunk, slot);
  }

  /** Columns {@code (ns TIMESTAMP_NS, tz TIMESTAMP_TZ, ts TIMESTAMP)}. */
  private static Source groupSource() {
    return new Source(
        0,
        List.of(ChunkSpec.unflat(NS, TZ, TS)),
        List.of(
            Batch.of(
                new Object[][] {
                  row(1500L, 1500L, 5L),
                  row(1500L, 1500L, -1L),
                  row(1000L, 1000L, 7L),
                  row(null, null, 3L)
                })));
  }

  /**
   * Spec scenario "Timestamp group keys": 1500 and 1000 nanoseconds print the same native text but
   * form separate groups, for a {@code TIMESTAMP_NS} and a {@code TIMESTAMP_TZ} key, with {@code
   * COUNT(*)}, {@code MIN} and {@code MAX} of a {@code TIMESTAMP} column; {@code COUNT(DISTINCT)}
   * counts both values.
   */
  @Test
  void timestampGroupKeysCompareTheStoredValue() {
    assertEquals(
        TimestampText.format(NS, 1500L), TimestampText.format(NS, 1000L), "same native text");
    List<Agg> aggregates =
        List.of(
            Agg.countStar(),
            Agg.of(AggregateKind.MIN, 0, 2, TS),
            Agg.of(AggregateKind.MAX, 0, 2, TS));
    for (int key : new int[] {0, 1}) {
      for (int threads : new int[] {1, 3}) {
        assertEquals(
            List.of("1000|1|7|7", "1500|2|-1|5", "null|1|3|3"),
            rows(AggregateTestPlans.plan(groupSource(), List.of(at(0, key)), aggregates), threads),
            "key " + key + ", " + threads + " workers");
        assertEquals(
            List.of("2"),
            rows(
                AggregateTestPlans.plan(
                    groupSource(),
                    List.of(),
                    List.of(Agg.distinct(AggregateKind.COUNT, 0, key, key == 0 ? NS : TZ))),
                threads));
        assertEquals(
            List.of("1000", "1500", "null"),
            rows(
                AggregateTestPlans.distinct(
                    groupSource(), List.of(at(0, key)), java.util.OptionalLong.empty()),
                threads));
      }
    }
  }

  /**
   * Spec scenario "Timestamp ordering": {@code MIN} and {@code MAX} over the {@code TIMESTAMP}
   * values -1, 0 and 1717200000000000 are -1, printed as {@code 1969-12-31 23:59:59.999999}, and
   * 1717200000000000; the same holds for every timestamp type and the {@code DISTINCT} forms.
   */
  @Test
  void minAndMaxOrderTimestampsNumerically() {
    assertEquals("1969-12-31 23:59:59.999999", TimestampText.format(TS, -1L));
    for (LogicalTypeId type :
        List.of(TS, LogicalTypeId.TIMESTAMP_SEC, LogicalTypeId.TIMESTAMP_MS, NS, TZ)) {
      Source source =
          new Source(
              0,
              List.of(ChunkSpec.unflat(type)),
              List.of(
                  Batch.of(
                      new Object[][] {
                        row(0L), row(-1L), row((Object) null), row(1717200000000000L), row(-1L)
                      })));
      for (int threads : new int[] {1, 3}) {
        for (boolean distinct : new boolean[] {false, true}) {
          List<Agg> aggregates =
              distinct
                  ? List.of(
                      Agg.distinct(AggregateKind.MIN, 0, 0, type),
                      Agg.distinct(AggregateKind.MAX, 0, 0, type))
                  : List.of(
                      Agg.of(AggregateKind.MIN, 0, 0, type), Agg.of(AggregateKind.MAX, 0, 0, type));
          assertEquals(
              List.of("-1|1717200000000000"),
              rows(AggregateTestPlans.plan(source, List.of(), aggregates), threads),
              type + ", " + threads + " workers, distinct=" + distinct);
        }
      }
    }
  }
}
