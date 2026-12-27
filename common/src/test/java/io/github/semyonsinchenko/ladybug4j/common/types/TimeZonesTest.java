package io.github.semyonsinchenko.ladybug4j.common.types;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.common.types.internal.TimeZones;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.zone.ZoneOffsetTransition;
import java.time.zone.ZoneRules;
import java.time.zone.ZoneRulesProvider;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

class TimeZonesTest {

  private static final String[] ZONES = {
    "America/New_York", "Europe/Amsterdam", "Asia/Kolkata", "Australia/Lord_Howe",
    "Africa/Casablanca", "America/Sao_Paulo", "Pacific/Apia", "Asia/Tokyo"
  };

  /** Years 1 to 294247, the range of a microsecond timestamp. */
  private static final long MIN_SECOND = -62_135_596_800L;

  private static final long MAX_SECOND = 9_223_372_036_854L;

  @Test
  void instantOffsetsMatchTheJdkRules() {
    Random random = new Random(145);
    for (String id : ZONES) {
      long zone = TimeZones.resolve(id);
      ZoneRules rules = ZoneId.of(id).getRules();
      for (int i = 0; i < 20_000; i++) {
        long second = sample(random);
        assertEquals(
            rules.getOffset(Instant.ofEpochSecond(second)).getTotalSeconds(),
            TimeZones.offsetAtInstant(zone, second),
            id + " at " + second);
      }
    }
  }

  @Test
  void localOffsetsMatchTheJdkRules() {
    Random random = new Random(146);
    for (String id : ZONES) {
      long zone = TimeZones.resolve(id);
      ZoneRules rules = ZoneId.of(id).getRules();
      for (int i = 0; i < 20_000; i++) {
        long second = sample(random);
        assertEquals(
            expectedLocal(rules, second), TimeZones.offsetAtLocal(zone, second), id + " " + second);
      }
    }
  }

  @Test
  void everyTransitionEdgeMatchesTheJdkRules() {
    for (String id : ZONES) {
      long zone = TimeZones.resolve(id);
      ZoneRules rules = ZoneId.of(id).getRules();
      Instant cursor = Instant.ofEpochSecond(MIN_SECOND);
      int seen = 0;
      for (ZoneOffsetTransition next = rules.nextTransition(cursor);
          next != null && next.toEpochSecond() < 32_503_680_000L;
          next = rules.nextTransition(next.getInstant())) {
        long at = next.toEpochSecond();
        for (long second = at - 1; second <= at; second++) {
          assertEquals(
              rules.getOffset(Instant.ofEpochSecond(second)).getTotalSeconds(),
              TimeZones.offsetAtInstant(zone, second));
        }
        long local = at + next.getOffsetBefore().getTotalSeconds();
        long other = at + next.getOffsetAfter().getTotalSeconds();
        for (long edge : new long[] {local - 1, local, other - 1, other}) {
          assertEquals(expectedLocal(rules, edge), TimeZones.offsetAtLocal(zone, edge), id);
        }
        seen++;
      }
      assertEquals(true, seen > 0, id);
    }
  }

  @Test
  void gapAndOverlapTakeTheOffsetBeforeTheTransition() {
    long zone = TimeZones.resolve("America/New_York");
    long gap = LocalDateTime.of(2024, 3, 10, 2, 30).toEpochSecond(ZoneOffset.UTC);
    long overlap = LocalDateTime.of(2024, 11, 3, 1, 30).toEpochSecond(ZoneOffset.UTC);
    assertEquals(-5 * 3600, TimeZones.offsetAtLocal(zone, gap));
    assertEquals(-4 * 3600, TimeZones.offsetAtLocal(zone, overlap));
  }

  @Test
  void fixedZonesAndSparkSpellings() {
    assertEquals(0, TimeZones.offsetAtInstant(TimeZones.UTC, 12345));
    assertEquals(19_800, TimeZones.offsetAtInstant(TimeZones.resolve("+05:30"), 0));
    assertEquals(-28_800, TimeZones.offsetAtLocal(TimeZones.resolve("-08:00"), 0));
    assertEquals(18_000, TimeZones.offsetAtInstant(TimeZones.resolve("GMT+5"), 0));
    assertEquals(-18_000, TimeZones.offsetAtInstant(TimeZones.resolve("EST"), 0));
    assertEquals(10_800, TimeZones.offsetAtInstant(TimeZones.resolve("Etc/GMT-3"), 0));
    long july = LocalDateTime.of(2024, 7, 1, 12, 0).toEpochSecond(ZoneOffset.UTC);
    assertEquals(-25_200, TimeZones.offsetAtInstant(TimeZones.resolve("PST"), july));
    assertEquals(0, TimeZones.offsetAtInstant(TimeZones.resolve("UT"), 0));
    assertEquals(0, TimeZones.offsetAtInstant(TimeZones.resolve("Z"), 0));
  }

  @Test
  void handleOfTextAgreesWithResolve() {
    List<String> names = new ArrayList<>(ZoneRulesProvider.getAvailableZoneIds());
    names.addAll(ZoneId.SHORT_IDS.keySet());
    names.addAll(
        List.of(
            "+5",
            "+05",
            "+0530",
            "+05:30",
            "+05:30:15",
            "+053015",
            "-18",
            "+18",
            "+18:01",
            "+19",
            "+5:30",
            "+05:3",
            "+05:",
            "-00",
            "UTC+3",
            "GMT-08:00",
            "UT+1",
            "UTC",
            "GMT",
            "UT",
            "Z",
            "z",
            "",
            "+",
            "UTC+",
            "Europe/amsterdam",
            "Europe/Amsterdam ",
            " Asia/Tokyo",
            "Asia/Tōkyō",
            "PST8PDT",
            "Etc/GMT-3",
            "UTC+05:30:15x",
            "GMT0"));
    try (Arena arena = Arena.ofConfined()) {
      for (String name : names) {
        byte[] bytes = ("xx" + name).getBytes(StandardCharsets.UTF_8);
        MemorySegment text = arena.allocate(bytes.length);
        MemorySegment.copy(bytes, 0, text, ValueLayout.JAVA_BYTE, 0, bytes.length);
        assertEquals(
            expectedHandle(name), TimeZones.handleOf(text, 2, bytes.length - 2), "'" + name + "'");
      }
    }
  }

  private static long expectedHandle(String name) {
    try {
      return TimeZones.resolve(name);
    } catch (DateTimeException unknown) {
      return TimeZones.INVALID;
    }
  }

  @Test
  void invalidZonesFail() {
    assertThrows(DateTimeException.class, () -> TimeZones.resolve("Nope/Zone"));
    assertThrows(DateTimeException.class, () -> TimeZones.resolve("utc"));
  }

  private static int expectedLocal(ZoneRules rules, long second) {
    LocalDateTime local = LocalDateTime.ofEpochSecond(second, 0, ZoneOffset.UTC);
    return rules.getOffset(local).getTotalSeconds();
  }

  private static long sample(Random random) {
    return switch (random.nextInt(3)) {
      case 0 -> MIN_SECOND + (long) (random.nextDouble() * (MAX_SECOND - MIN_SECOND));
      case 1 -> -2_000_000_000L + (long) (random.nextDouble() * 6_000_000_000L);
      default -> 4_000_000_000L + (long) (random.nextDouble() * 40_000_000_000L);
    };
  }
}
