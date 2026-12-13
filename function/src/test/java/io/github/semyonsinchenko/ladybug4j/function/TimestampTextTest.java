package io.github.semyonsinchenko.ladybug4j.function;

import static io.github.semyonsinchenko.ladybug4j.common.testing.NativeErrors.assertSameOutcome;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.function.scalar.DateParser;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;
import io.github.semyonsinchenko.ladybug4j.function.scalar.TimestampText;
import io.github.semyonsinchenko.ladybug4j.function.testing.ExpressionCases;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.SplittableRandom;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The timestamp parsers and value text against the native expression fixture's {@code temporal-*}
 * records and the binder corpus's {@code temporal-literal-*} captures, an independent {@code
 * java.time} reference over seeded values, and the steady-state allocation budget.
 */
class TimestampTextTest {

  private static final LogicalTypeId[] TIMESTAMP_TYPES = {
    LogicalTypeId.TIMESTAMP,
    LogicalTypeId.TIMESTAMP_SEC,
    LogicalTypeId.TIMESTAMP_MS,
    LogicalTypeId.TIMESTAMP_NS,
    LogicalTypeId.TIMESTAMP_TZ
  };

  /** A {@code timestamp(<string>)} call or a {@code CAST(<string> AS <type>)} in a query. */
  private static final Pattern STRING_CALL =
      Pattern.compile(
          "timestamp\\((?:'((?:[^'\\\\]|\\\\.)*)'|\"((?:[^\"\\\\]|\\\\.)*)\")\\)"
              + "|CAST\\('((?:[^'\\\\]|\\\\.)*)' AS (TIMESTAMP\\w*)\\)");

  @Test
  void everyFixtureStringParsesOrFailsAsNative() {
    int checked = 0;
    for (String[] record : ExpressionCases.records("temporal-parse")) {
      byte[] text = ExpressionCases.bytes(record[1]);
      assertEquals(
          Long.parseLong(record[2]), TimestampText.parse(form(record[0]), text), record[1]);
      assertEquals(record[3], TimestampText.format(form(record[0]), Long.parseLong(record[2])));
      checked++;
    }
    for (String[] record : ExpressionCases.records("temporal-parse-error")) {
      assertNativeFailure(record[0], ExpressionCases.bytes(record[1]), record[2]);
      checked++;
    }
    for (String[] record : ExpressionCases.records("temporal-parse-beyond-native")) {
      // Native wraps; the native text is still the text of the wrapped value.
      assertEquals(record[3], TimestampText.format(form(record[0]), Long.parseLong(record[2])));
      assertFailure(record[0], ExpressionCases.bytes(record[1]), record[4]);
      checked++;
    }
    int shifted = 0;
    for (String[] record : ExpressionCases.records("temporal-parse-offset-beyond-native")) {
      // Native's TIMESTAMP parser ignores the offset; Ladybug4j applies it.
      LogicalTypeId type = form(record[0]);
      assertEquals(LogicalTypeId.TIMESTAMP, type, record[1]);
      byte[] text = ExpressionCases.bytes(record[1]);
      assertEquals(record[3], TimestampText.format(type, Long.parseLong(record[2])));
      assertEquals(Long.parseLong(record[4]), TimestampText.parse(type, text), record[1]);
      assertEquals(record[5], TimestampText.format(type, Long.parseLong(record[4])));
      assertEquals(
          TimestampText.parse(LogicalTypeId.TIMESTAMP_TZ, text),
          TimestampText.parse(type, text),
          record[1]);
      checked++;
      shifted++;
    }
    assertEquals(2 * 8, shifted);
    assertEquals(49 * 6, checked);
  }

  /**
   * A UTC offset moves the value of every timestamp type, {@code TIMESTAMP} included, while
   * native's {@code TIMESTAMP} parser ignores it.
   */
  @Test
  void everyTimestampTypeAppliesTheOffset() {
    byte[] text = "1970-01-01 00:00:00-10".getBytes(StandardCharsets.UTF_8);
    assertEquals(36_000_000_000L, TimestampText.parse(LogicalTypeId.TIMESTAMP, text));
    assertEquals(36_000_000_000L, TimestampText.parse(LogicalTypeId.TIMESTAMP_TZ, text));
    assertEquals(36_000L, TimestampText.parse(LogicalTypeId.TIMESTAMP_SEC, text));
    assertEquals(36_000_000L, TimestampText.parse(LogicalTypeId.TIMESTAMP_MS, text));
    assertEquals(36_000_000_000_000L, TimestampText.parse(LogicalTypeId.TIMESTAMP_NS, text));
    byte[] plus = "2020-01-02 03:04:05+05".getBytes(StandardCharsets.UTF_8);
    byte[] utc = "2020-01-01 22:04:05".getBytes(StandardCharsets.UTF_8);
    for (LogicalTypeId type : TIMESTAMP_TYPES) {
      assertEquals(TimestampText.parse(type, utc), TimestampText.parse(type, plus), type.name());
    }
    // The grammar difference stays: only TIMESTAMP accepts a date with a lone separator.
    byte[] loneT = "2020-01-02T".getBytes(StandardCharsets.UTF_8);
    assertEquals(1_577_923_200_000_000L, TimestampText.parse(LogicalTypeId.TIMESTAMP, loneT));
    assertThrows(
        FunctionValueException.class, () -> TimestampText.parse(LogicalTypeId.TIMESTAMP_TZ, loneT));
  }

  @Test
  void everyBinderLiteralCaptureParsesOrFailsAsNative() {
    int checked = 0;
    int beyond = 0;
    for (BinderOracleRecords.Entry entry : BinderOracleRecords.entries()) {
      if (!entry.id().startsWith("temporal-literal-")) {
        continue;
      }
      Matcher call = STRING_CALL.matcher(entry.query());
      int item = 0;
      while (call.find()) {
        String quoted = call.group(1) != null ? call.group(1) : call.group(2);
        LogicalTypeId type = LogicalTypeId.TIMESTAMP;
        if (quoted == null) {
          quoted = call.group(3);
          type = LogicalTypeId.valueOf(call.group(4));
        }
        byte[] input = quoted.replace("\\\\", "\\").getBytes(StandardCharsets.UTF_8);
        if (entry.intent().equals("beyond-native")) {
          // Native's TIMESTAMP parser ignores the offset; Ladybug4j applies it, as the
          // TIMESTAMP_TZ parser does.
          String nativeText = entry.rows().get(0).get(item);
          String text = TimestampText.format(type, TimestampText.parse(type, input));
          if (type == LogicalTypeId.TIMESTAMP) {
            assertTrue(!text.equals(nativeText), entry.id() + " " + quoted);
            assertEquals(
                TimestampText.parse(LogicalTypeId.TIMESTAMP_TZ, input),
                TimestampText.parse(type, input),
                entry.id());
            beyond++;
          } else {
            assertEquals(nativeText, text, entry.id());
          }
        } else if (entry.outcome().equals("bound")) {
          String expected = entry.rows().get(0).get(item);
          assertEquals(expected, TimestampText.format(type, TimestampText.parse(type, input)));
        } else {
          LogicalTypeId failing = type;
          FunctionValueException failure =
              assertThrows(
                  FunctionValueException.class,
                  () -> TimestampText.parse(failing, input),
                  entry.id());
          assertSameOutcome(entry.message(), failure.nativeMessage(), entry.id());
        }
        item++;
        checked++;
      }
      assertTrue(item > 0, entry.id());
    }
    assertEquals(39, checked);
    assertEquals(5, beyond);
  }

  @Test
  void everyFixtureValuePrintsAsNative() {
    int checked = 0;
    for (String[] record : ExpressionCases.records("temporal-value")) {
      if (!ExpressionCases.isNull(record[1])) {
        assertEquals(
            record[2], text(record[0], Long.parseLong(record[1])), String.join(" ", record));
        checked++;
      }
    }
    for (String kind : List.of("temporal-cast", "temporal-cast-beyond-native")) {
      for (String[] record : ExpressionCases.records(kind)) {
        if (!ExpressionCases.isNull(record[3])) {
          assertEquals(
              record[4], text(record[1], Long.parseLong(record[3])), String.join(" ", record));
          checked++;
        }
      }
    }
    assertTrue(checked > 500, "checked " + checked);
  }

  /** The vector-memory scenario "Units by type": one instant in each type's unit. */
  @Test
  void oneInstantInEveryUnit() {
    byte[] text = "2020-01-01 00:00:01".getBytes(StandardCharsets.US_ASCII);
    long[] expected = {
      1577836801000000L, 1577836801L, 1577836801000L, 1577836801000000000L, 1577836801000000L
    };
    for (int i = 0; i < TIMESTAMP_TYPES.length; i++) {
      assertEquals(
          expected[i], TimestampText.parse(TIMESTAMP_TYPES[i], text), TIMESTAMP_TYPES[i].name());
    }
  }

  @Test
  void wrappedTextOfExtremeMillisAndSecondsDoesNotFail() {
    assertEquals(
        "1969-12-31 23:59:59.999",
        TimestampText.format(LogicalTypeId.TIMESTAMP_MS, Long.MAX_VALUE));
    assertEquals(
        "1969-12-31 23:59:59", TimestampText.format(LogicalTypeId.TIMESTAMP_SEC, Long.MAX_VALUE));
  }

  @Test
  void nanosecondScalingOverflowNamesTheMicrosecondValue() {
    FunctionValueException failure =
        assertThrows(
            FunctionValueException.class,
            () ->
                TimestampText.parse(
                    LogicalTypeId.TIMESTAMP_NS, "2262-04-12".getBytes(StandardCharsets.UTF_8)));
    assertEquals(
        "Overflow exception: Value 9223372800000000 * 1000 is not within INT64 range.",
        failure.nativeMessage());
  }

  /** {@code java.time} as an independent reference inside the years both cover. */
  @Test
  void seededValuesAgreeWithJavaTime() {
    SplittableRandom random = new SplittableRandom(124);
    long min = LocalDateTime.of(1, 1, 1, 0, 0).toEpochSecond(ZoneOffset.UTC) * 1_000_000;
    long max = LocalDateTime.of(9999, 12, 31, 23, 59, 59).toEpochSecond(ZoneOffset.UTC) * 1_000_000;
    DateTimeFormatter seconds = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss");
    for (int i = 0; i < 20_000; i++) {
      long micros = random.nextLong(min, max);
      if (i % 3 == 0) {
        micros -= Math.floorMod(micros, 1_000_000);
      }
      LocalDateTime time =
          LocalDateTime.ofEpochSecond(
              Math.floorDiv(micros, 1_000_000),
              (int) Math.floorMod(micros, 1_000_000) * 1000,
              ZoneOffset.UTC);
      String expected = time.format(seconds) + fraction(Math.floorMod(micros, 1_000_000));
      assertEquals(expected, TimestampText.format(LogicalTypeId.TIMESTAMP, micros));
      assertEquals(expected + "+00", TimestampText.format(LogicalTypeId.TIMESTAMP_TZ, micros));
      byte[] text = expected.getBytes(StandardCharsets.US_ASCII);
      assertEquals(micros, TimestampText.parse(LogicalTypeId.TIMESTAMP, text));
      assertEquals(truncate(micros, 1000), TimestampText.parse(LogicalTypeId.TIMESTAMP_MS, text));
      assertEquals(
          truncate(micros, 1_000_000), TimestampText.parse(LogicalTypeId.TIMESTAMP_SEC, text));
      if (Math.abs(micros) <= Long.MAX_VALUE / 1000) {
        assertEquals(micros * 1000, TimestampText.parse(LogicalTypeId.TIMESTAMP_NS, text));
      }
      int days = (int) Math.floorDiv(micros, 86_400_000_000L);
      assertEquals(time.toLocalDate().toString(), DateParser.format(days));
    }
  }

  @Test
  void timestampParsesOnlyItsOwnTypes() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            TimestampText.tryParse(
                LogicalTypeId.DATE, MemorySegment.ofArray(new byte[] {'1'}), 0, 1));
    assertThrows(
        IndexOutOfBoundsException.class,
        () ->
            TimestampText.tryParse(
                LogicalTypeId.TIMESTAMP, MemorySegment.ofArray(new byte[4]), 2, 3));
  }

  @Tag("allocation")
  @Test
  @Timeout(120)
  void steadyStateFormattingAndParsingAllocateNothing() {
    byte[] out = new byte[TimestampText.MAX_TEXT_BYTES * 2];
    long[] values = {-1, 0, 1717200000000001L, Long.MIN_VALUE, Long.MAX_VALUE, -62167219200000000L};
    AllocationBudget.assertAtMost(
        "timestamp formatting into a reused buffer",
        0,
        () -> {
          for (LogicalTypeId type : TIMESTAMP_TYPES) {
            for (long value : values) {
              TimestampText.formatTo(type, value, out, 3);
            }
          }
        });
    byte[] text = "2020-01-02T03:04:05.123456-01:30".getBytes(StandardCharsets.US_ASCII);
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment segment = arena.allocate(text.length + 5);
      MemorySegment.copy(text, 0, segment, ValueLayout.JAVA_BYTE, 5, text.length);
      AllocationBudget.assertAtMost(
          "timestamp parsing from a segment",
          0,
          () -> {
            for (LogicalTypeId type : TIMESTAMP_TYPES) {
              TimestampText.tryParse(type, segment, 5, text.length);
            }
          });
    }
  }

  private static LogicalTypeId form(String field) {
    return field.equals("TIMESTAMP()") ? LogicalTypeId.TIMESTAMP : LogicalTypeId.valueOf(field);
  }

  private static void assertNativeFailure(String form, byte[] text, String nativeMessage) {
    FunctionValueException failure =
        assertThrows(FunctionValueException.class, () -> TimestampText.parse(form(form), text));
    assertSameOutcome(
        nativeMessage, failure.nativeMessage(), new String(text, StandardCharsets.UTF_8));
  }

  private static void assertFailure(String form, byte[] text, String message) {
    FunctionValueException failure =
        assertThrows(FunctionValueException.class, () -> TimestampText.parse(form(form), text));
    assertEquals(message, failure.nativeMessage(), new String(text, StandardCharsets.UTF_8));
  }

  private static String text(String type, long value) {
    return type.equals("DATE")
        ? DateParser.format((int) value)
        : TimestampText.format(LogicalTypeId.valueOf(type), value);
  }

  private static String fraction(long micros) {
    if (micros == 0) {
      return "";
    }
    String digits = String.format("%06d", micros);
    return "." + digits.replaceAll("0+$", "");
  }

  private static long truncate(long value, long divisor) {
    return value / divisor;
  }
}
