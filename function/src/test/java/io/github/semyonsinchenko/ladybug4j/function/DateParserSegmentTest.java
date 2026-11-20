package io.github.semyonsinchenko.ladybug4j.function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.function.scalar.DateParser;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;
import io.github.semyonsinchenko.ladybug4j.function.testing.ExpressionCases;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** The segment overload of {@link DateParser#parse} against the {@code byte[]} overload. */
class DateParserSegmentTest {

  private static final List<String> INPUTS =
      List.of(
          "2020-01-01",
          " 2020-01-02 ",
          "2020/1/3",
          "2020 01 04",
          "2020\\01\\05",
          "1-1-1",
          "0-1-1",
          "1969-12-31",
          "2000-02-29",
          "1900-02-28",
          "294247-12-31",
          "\t1970-01-01\n",
          "1990-13-01",
          "2021-02-29",
          "1900-02-29",
          "294248-01-01",
          "abc",
          "",
          " ",
          "2020-01-01x",
          "2020-01/02",
          "-2020-01-01",
          "2020-1",
          "2020-1-",
          "é-01-01",
          "2020-01-0");

  @Test
  void segmentAndArrayOverloadsAgreeAtInteriorAndUnalignedOffsets() {
    try (Arena arena = Arena.ofConfined()) {
      for (String input : INPUTS) {
        byte[] bytes = input.getBytes(StandardCharsets.UTF_8);
        for (int offset : new int[] {0, 1, 3, 7, 13}) {
          MemorySegment segment = arena.allocate(offset + bytes.length + 5L);
          segment.fill((byte) '9');
          MemorySegment.copy(bytes, 0, segment, ValueLayout.JAVA_BYTE, offset, bytes.length);
          assertSameOutcome(input, bytes, segment, offset);
        }
      }
    }
  }

  @Test
  void rangeOutsideTheSegmentIsRejected() {
    MemorySegment segment = MemorySegment.ofArray(new byte[4]);
    assertThrows(IndexOutOfBoundsException.class, () -> DateParser.parse(segment, 2, 3));
    assertThrows(IndexOutOfBoundsException.class, () -> DateParser.parse(segment, -1, 1));
  }

  @Tag("allocation")
  @Test
  void successPathAllocatesNothing() {
    try (Arena arena = Arena.ofConfined()) {
      byte[] bytes = " 2000-02-29 ".getBytes(StandardCharsets.UTF_8);
      MemorySegment segment = arena.allocate(bytes.length + 3L);
      MemorySegment.copy(bytes, 0, segment, ValueLayout.JAVA_BYTE, 3, bytes.length);
      long[] sink = new long[1];
      AllocationBudget.assertAtMost(
          "DateParser.parse(MemorySegment)",
          0,
          () -> sink[0] += DateParser.parse(segment, 3, bytes.length));
      assertEquals(0, sink[0] % 11016);
      AllocationBudget.assertAtMost(
          "DateParser.tryParse(MemorySegment)",
          0,
          () -> sink[0] += DateParser.tryParse(segment, 3, bytes.length));
      assertEquals(0, sink[0] % 11016);
    }
  }

  @Test
  void tryParseReturnsTheParseResultOnValidAndInvalidOnErrors() {
    for (String[] record : ExpressionCases.records("to-date")) {
      byte[] bytes = ExpressionCases.bytes(record[0]);
      if (bytes == null) {
        continue;
      }
      Integer expected = ExpressionCases.int32(record[1]);
      assertEquals(
          expected,
          DateParser.tryParse(MemorySegment.ofArray(bytes), 0, bytes.length),
          String.join(" ", record));
    }
    for (String[] record : ExpressionCases.records("to-date-error")) {
      byte[] bytes = ExpressionCases.bytes(record[0]);
      assertEquals(
          DateParser.INVALID,
          DateParser.tryParse(MemorySegment.ofArray(bytes), 0, bytes.length),
          String.join(" ", record));
      assertThrows(
          FunctionValueException.class,
          () -> DateParser.parse(MemorySegment.ofArray(bytes), 0, bytes.length),
          String.join(" ", record));
    }
    assertThrows(
        IndexOutOfBoundsException.class,
        () -> DateParser.tryParse(MemorySegment.ofArray(new byte[4]), 2, 3));
  }

  private static void assertSameOutcome(
      String input, byte[] bytes, MemorySegment segment, int offset) {
    Integer expected;
    String expectedMessage = null;
    try {
      expected = DateParser.parse(bytes);
    } catch (FunctionValueException failure) {
      expected = null;
      expectedMessage = failure.getMessage();
    }
    if (expected != null) {
      assertEquals(expected, DateParser.parse(segment, offset, bytes.length), input);
    } else {
      FunctionValueException failure =
          assertThrows(
              FunctionValueException.class,
              () -> DateParser.parse(segment, offset, bytes.length),
              input);
      assertEquals(expectedMessage, failure.getMessage(), input);
    }
  }
}
