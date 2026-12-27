package io.github.semyonsinchenko.ladybug4j.function.scalar;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.IntervalMath;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.TemporalMath;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.TimeZones;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ErrorSink;
import io.github.semyonsinchenko.ladybug4j.function.kernel.TemporalDefinitions;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** The per-value temporal paths allocate nothing after warm-up. */
@Tag(AllocationBudget.TAG)
class TemporalAllocationBudgetTest {

  private static final long VALUE = 1_710_674_553_456_789L;
  private static long sink;

  @Test
  void calendarAndZoneSteps() {
    long zone = TimeZones.resolve("America/New_York");
    AllocationBudget.assertAtMost(
        "calendar and zone steps",
        0,
        () -> {
          int days = TemporalMath.dateOfMicros(VALUE);
          sink += TemporalMath.part(TemporalMath.WEEK, days);
          sink += TemporalMath.partOfTimestamp(TemporalMath.HOUR, VALUE);
          sink += TemporalMath.truncTimestamp(TemporalMath.QUARTER, VALUE);
          sink += TemporalMath.instantTrunc(TemporalMath.DAY, zone, VALUE);
          sink += TemporalMath.instantAdd(zone, VALUE, IntervalMath.word0(1, 1), 5);
          sink += TemporalMath.localToInstant(zone, VALUE);
        });
  }

  @Test
  void sparkDateKernelsAndColumnZones() {
    MemorySegment names =
        MemorySegment.ofArray("Asia/Tokyo+05:30PSTTue".getBytes(StandardCharsets.UTF_8));
    ErrorSink errors = new ErrorSink();
    long tokyo = TimeZones.resolve("Asia/Tokyo");
    AllocationBudget.assertAtMost(
        "spark date kernels and column zones",
        0,
        () -> {
          long zone = TemporalDefinitions.zoneHandle(names, 0, 10, errors);
          sink += zone;
          sink += TemporalDefinitions.zoneHandle(names, 10, 6, errors);
          sink += TemporalDefinitions.zoneHandle(names, 16, 3, errors);
          sink += TemporalDefinitions.nextDay(19_000, names, 19, 3, errors);
          sink += TemporalDefinitions.makeTimestamp(2024, 3, 17, 11, 22, 33.5, zone, errors);
          sink += (long) TemporalDefinitions.monthsBetween(VALUE, VALUE / 3, true);
        });
    assertEquals(tokyo, TemporalDefinitions.zoneHandle(names, 0, 10, errors));
  }

  @Test
  void patternFormatAndParse() {
    DatetimePattern pattern =
        DatetimePattern.compile("yyyy-MM-dd HH:mm:ss.SSS EEE z XXX", "Asia/Kolkata");
    DatetimePattern parser = DatetimePattern.compile("yyyy-MM-dd HH:mm:ss", "UTC");
    byte[] out = new byte[DatetimePattern.MAX_FORMATTED_BYTES];
    byte[] text = "2024-03-17 11:22:33".getBytes(StandardCharsets.UTF_8);
    AllocationBudget.assertAtMost(
        "pattern format and parse",
        0,
        () -> {
          sink += pattern.format(VALUE, 19_800, out);
          sink += parser.parse(text, 0, text.length);
        });
  }

  @Test
  void intervalTextBothWays() {
    byte[] text = "1 year 2 months 3 days 04:05:06.5".getBytes(StandardCharsets.UTF_8);
    byte[] out = new byte[96];
    long[] fields = new long[IntervalText.FIELD_COUNT];
    AllocationBudget.assertAtMost(
        "interval text",
        0,
        () -> {
          IntervalText.parseInto(text, text.length, fields);
          sink +=
              IntervalText.formatTo(IntervalMath.word0(14, 3), fields[IntervalText.MICROS], out);
        });
    assertEquals(14, fields[IntervalText.MONTHS]);
    assertEquals(3, fields[IntervalText.DAYS]);
  }
}
