package io.github.semyonsinchenko.ladybug4j.function.scalar;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

/** Expected texts and rejections were observed on Spark 4.0.1 with {@code date_format}. */
class DatetimePatternTest {

  private static final long VALUE = micros(LocalDateTime.of(2024, 3, 17, 11, 22, 33, 456_789_000));

  private static long micros(LocalDateTime time) {
    return time.toEpochSecond(ZoneOffset.UTC) * 1_000_000L + time.getNano() / 1000;
  }

  private static String format(String pattern) {
    byte[] out = new byte[DatetimePattern.MAX_FORMATTED_BYTES];
    int length = DatetimePattern.compile(pattern, "UTC").format(VALUE, 0, out);
    return new String(out, 0, length, StandardCharsets.UTF_8);
  }

  private static long parse(String pattern, String text) {
    byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
    return DatetimePattern.compile(pattern, "UTC").parse(bytes, 0, bytes.length);
  }

  @Test
  void lettersFormatAsSpark() {
    String[][] cases = {
      {"G", "AD"},
      {"y", "2024"},
      {"yy", "24"},
      {"yyy", "2024"},
      {"yyyy", "2024"},
      {"yyyyy", "02024"},
      {"D", "77"},
      {"DD", "77"},
      {"DDD", "077"},
      {"M", "3"},
      {"MM", "03"},
      {"MMM", "Mar"},
      {"MMMM", "March"},
      {"L", "3"},
      {"LL", "03"},
      {"LLL", "Mar"},
      {"LLLL", "March"},
      {"d", "17"},
      {"dd", "17"},
      {"Q", "1"},
      {"QQ", "01"},
      {"QQQ", "Q1"},
      {"QQQQ", "1st quarter"},
      {"q", "1"},
      {"E", "Sun"},
      {"EE", "Sun"},
      {"EEE", "Sun"},
      {"EEEE", "Sunday"},
      {"F", "3"},
      {"a", "AM"},
      {"h", "11"},
      {"hh", "11"},
      {"K", "11"},
      {"H", "11"},
      {"HH", "11"},
      {"k", "11"},
      {"m", "22"},
      {"mm", "22"},
      {"s", "33"},
      {"ss", "33"},
      {"S", "4"},
      {"SSS", "456"},
      {"SSSSSS", "456789"},
      {"SSSSSSS", "4567890"},
      {"VV", "UTC"},
      {"z", "UTC"},
      {"zz", "UTC"},
      {"zzzz", "Coordinated Universal Time"},
      {"O", "GMT"},
      {"OOOO", "GMT"},
      {"X", "Z"},
      {"XX", "Z"},
      {"XXX", "Z"},
      {"XXXX", "Z"},
      {"x", "+00"},
      {"xx", "+0000"},
      {"xxx", "+00:00"},
      {"Z", "+0000"},
      {"ZZ", "+0000"},
      {"ZZZZ", "GMT"},
      {"ZZZZZ", "Z"}
    };
    for (String[] entry : cases) {
      assertEquals(entry[1], format(entry[0]), entry[0]);
    }
    assertEquals(
        "2024-03-17 11:22:33.456789 Sun March", format("yyyy-MM-dd HH:mm:ss.SSSSSS EEE MMMM"));
    assertEquals("2024T03'17", format("yyyy'T'MM''dd"));
  }

  @Test
  void yearsOutsideFourDigitsFormatAsSpark() {
    String[][] cases = {
      {"3790000", "y", "12346"}, {"3790000", "yy", "46"}, {"3790000", "yyy", "12346"},
      {"3790000", "yyyy", "+12346"}, {"3790000", "yyyyy", "12346"}, {"3790000", "yyyyyy", "012346"},
      {"3790000", "G", "AD"}, {"-800000", "y", "-221"}, {"-800000", "yy", "21"},
      {"-800000", "yyy", "-221"}, {"-800000", "yyyy", "-0221"}, {"-800000", "yyyyy", "-00221"},
      {"-800000", "yyyyyy", "-000221"}, {"-800000", "G", "BC"}, {"-719528", "y", "0"},
      {"-719528", "yy", "00"}, {"-719528", "yyy", "000"}, {"-719528", "yyyy", "0000"},
      {"-719528", "G", "BC"}
    };
    byte[] out = new byte[DatetimePattern.MAX_FORMATTED_BYTES];
    for (String[] entry : cases) {
      long micros = Long.parseLong(entry[0]) * 86_400_000_000L;
      int length = DatetimePattern.compile(entry[1], "UTC").format(micros, 0, out);
      assertEquals(
          entry[2], new String(out, 0, length, StandardCharsets.UTF_8), entry[0] + entry[1]);
    }
  }

  @Test
  void zoneLettersFollowTheOffset() {
    byte[] out = new byte[DatetimePattern.MAX_FORMATTED_BYTES];
    long local = micros(LocalDateTime.of(2024, 7, 1, 8, 0));
    int length =
        DatetimePattern.compile("yyyy-MM-dd HH:mm XXX z VV", "America/New_York")
            .format(local, -4 * 3600, out);
    assertEquals(
        "2024-07-01 08:00 -04:00 EDT America/New_York",
        new String(out, 0, length, StandardCharsets.UTF_8));
    length =
        DatetimePattern.compile("yyyy-MM-dd HH:mm XXX z VV", "Asia/Kolkata")
            .format(micros(LocalDateTime.of(2024, 7, 1, 17, 30)), 19_800, out);
    assertEquals(
        "2024-07-01 17:30 +05:30 IST Asia/Kolkata",
        new String(out, 0, length, StandardCharsets.UTF_8));
  }

  @Test
  void rejectsWhatSparkRejects() {
    for (String pattern :
        new String[] {
          "u", "MMMMM", "EEEEE", "V", "w", "W", "e", "c", "A", "n", "N", "B", "yyyy#"
        }) {
      assertThrows(
          IllegalArgumentException.class, () -> DatetimePattern.compile(pattern, "UTC"), pattern);
    }
  }

  @Test
  void parsesAsSpark() {
    assertEquals(micros(LocalDateTime.of(2024, 3, 5, 0, 0)), parse("dd MMM yyyy", "05 Mar 2024"));
    assertEquals(
        micros(LocalDateTime.of(2024, 3, 5, 13, 0)), parse("yyyy-MM-dd HH", "2024-03-05 13"));
    assertEquals(micros(LocalDateTime.of(2024, 3, 5, 0, 0)), parse("yy-MM-dd", "24-03-05"));
    assertEquals(
        micros(LocalDateTime.of(2024, 3, 5, 13, 0)), parse("yyyy-MM-dd hh a", "2024-03-05 01 PM"));
    byte[] text = "2024-07-01 12:00 +0530".getBytes(StandardCharsets.UTF_8);
    DatetimePattern offset = DatetimePattern.compile("yyyy-MM-dd HH:mm Z", "UTC");
    assertEquals(micros(LocalDateTime.of(2024, 7, 1, 12, 0)), offset.parse(text, 0, text.length));
    assertTrue(offset.hasParsedOffset());
    assertEquals(19_800, offset.parsedOffsetSeconds());
  }

  @Test
  void rejectsInvalidText() {
    assertEquals(DatetimePattern.INVALID, parse("dd/MM/yyyy", "31/02/2024"));
    assertEquals(DatetimePattern.INVALID, parse("yyyy-MM-dd", "2024-03-05 tail"));
    assertEquals(DatetimePattern.INVALID, parse("yyyy-MM-dd", "garbage"));
    assertEquals(
        DatetimePattern.INVALID,
        parse("yyyy-MM-dd HH:mm:ss.SSSSSS", "2024-03-05 01:02:03.1234567"));
    DatetimePattern plain = DatetimePattern.compile("yyyy", "UTC");
    byte[] text = "2024".getBytes(StandardCharsets.UTF_8);
    plain.parse(text, 0, text.length);
    assertFalse(plain.hasParsedOffset());
  }
}
