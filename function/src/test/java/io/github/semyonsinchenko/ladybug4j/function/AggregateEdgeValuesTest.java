package io.github.semyonsinchenko.ladybug4j.function;

import static io.github.semyonsinchenko.ladybug4j.common.testing.NativeErrors.assertSameOutcome;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateEntries;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateFunction;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateKind;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateOverflowException;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.ExactAverage;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Every aggregate edge value native {@code v0.22.1} returned for an {@code INT64} literal list
 * ({@code aggregateEdgeValues} of the pipeline fixture manifest) is reproduced: the {@code INT128}
 * sum and the count bit for bit, and the {@code AVG} double as the exact quotient rounded once
 * ({@link ExactAverage}), which is within half an ulp of the exact value where native's x87 path
 * may differ in the last bit. The overflow message is native's.
 */
class AggregateEdgeValuesTest {

  private static final ValueLayout.OfLong LONG = ValueLayout.JAVA_LONG_UNALIGNED;

  private static final BigDecimal TWO = BigDecimal.valueOf(2);

  @SuppressWarnings("unchecked")
  private static Map<String, Object> edges() {
    String root = System.getProperty("ladybug4j.rootDir");
    Path base = root == null ? Path.of("..").toAbsolutePath().normalize() : Path.of(root);
    Map<String, Object> manifest =
        (Map<String, Object>)
            BinderOracleRecords.MiniJson.parse(
                base.resolve("fixtures/native-v49/pipeline/pipeline-fixture-manifest.json"));
    return (Map<String, Object>) manifest.get("aggregateEdgeValues");
  }

  @Test
  @SuppressWarnings("unchecked")
  void everyNativeEdgeValueMatchesBitForBit() {
    List<Map<String, Object>> values = (List<Map<String, Object>>) edges().get("values");
    assertTrue(values.size() >= 10);
    AggregateFunction sum = new AggregateFunction(AggregateKind.SUM, PhysicalTypeId.INT64, 0);
    AggregateFunction avg = new AggregateFunction(AggregateKind.AVG, PhysicalTypeId.INT64, 17);
    for (Map<String, Object> entry : values) {
      String name = (String) entry.get("name");
      List<String> inputs = (List<String>) entry.get("inputs");
      MemorySegment region = MemorySegment.ofArray(new byte[17 + 24]);
      AggregateEntries entries = new AggregateEntries(1);
      entries.set(0, region, 0, 1, 0, null);
      // One value per update, so the order of additions is native's.
      for (String input : inputs) {
        addOne(sum, avg, entries, Long.parseLong(input));
      }
      long low = region.get(LONG, 0);
      long high = region.get(LONG, 8);
      BigInteger total =
          BigInteger.valueOf(high).shiftLeft(64).add(new BigInteger(Long.toUnsignedString(low)));
      assertEquals(entry.get("sum"), total.toString(), name + " sum");
      long count = region.get(LONG, 17 + 16);
      assertEquals(entry.get("count"), Long.toString(count), name + " count");
      double average = ExactAverage.signed(low, high, count);
      BigDecimal error =
          new BigDecimal(total)
              .subtract(new BigDecimal(average).multiply(BigDecimal.valueOf(count)))
              .abs();
      BigDecimal halfUlp =
          new BigDecimal(Math.ulp(average)).multiply(BigDecimal.valueOf(count)).divide(TWO);
      assertTrue(error.compareTo(halfUlp) <= 0, name + " avg " + average + " is not rounded once");
      double nativeAverage =
          Double.longBitsToDouble(Long.parseUnsignedLong((String) entry.get("avgBits"), 16));
      assertTrue(
          Math.abs(average - nativeAverage) <= Math.ulp(nativeAverage),
          name + " avg " + average + " is more than an ulp from native's " + nativeAverage);
    }
  }

  /**
   * Adds one value to the SUM ({@code int128} sum and seen bit, bytes 0-16) and AVG ({@code int128}
   * sum and count, bytes 17-40) states by combining a one-row state holding only it.
   */
  private static void addOne(
      AggregateFunction sum, AggregateFunction avg, AggregateEntries entries, long value) {
    MemorySegment single = MemorySegment.ofArray(new byte[17 + 24]);
    single.set(LONG, 0, value);
    single.set(LONG, 8, value >> 63);
    single.set(ValueLayout.JAVA_BYTE, 16, (byte) 1);
    single.set(LONG, 17, value);
    single.set(LONG, 17 + 8, value >> 63);
    single.set(LONG, 17 + 16, 1);
    AggregateEntries source = new AggregateEntries(1);
    source.set(0, single, 0, 1, 0, null);
    sum.combine(entries, 0, source, 0);
    avg.combine(entries, 0, source, 0);
  }

  @Test
  @SuppressWarnings("unchecked")
  void theOverflowMessageIsNatives() {
    Map<String, Object> overflow = (Map<String, Object>) edges().get("overflow");
    assertSameOutcome((String) overflow.get("error"), AggregateOverflowException.INT128_ADD);
  }
}
