package io.github.semyonsinchenko.ladybug4j.common.types.internal;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.zone.ZoneOffsetTransition;
import java.time.zone.ZoneRules;
import java.time.zone.ZoneRulesProvider;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.TreeSet;

/**
 * UTC offsets of a session time zone without allocation per value. A zone is a {@code long} handle,
 * so a kernel takes it as a constant and a generated stage holds a number, never an object: a fixed
 * zone carries its offset in the handle, and a region zone indexes an immutable table of its
 * transitions.
 *
 * <p>A table holds the explicit transitions and one 400-year Gregorian cycle of the recurring rules
 * after them. Later values map into that cycle, which is exact because the rules name months and
 * weekdays, and both repeat every 146,097 days.
 *
 * <p>Lifetime: tables are immutable and live for the JVM, bounded by the JDK's list of regions.
 * {@link #resolve} publishes a table before it returns the handle.
 */
public final class TimeZones {

  /** The handle of UTC. */
  public static final long UTC = fixedHandle(0);

  private static final long CYCLE_SECONDS = 146_097L * 86_400L;
  private static final int CYCLE_YEARS = 400;

  private static final String[] REGIONS =
      new TreeSet<>(ZoneRulesProvider.getAvailableZoneIds()).toArray(String[]::new);
  private static final Table[] TABLES = new Table[REGIONS.length];

  private TimeZones() {}

  /**
   * The handle of a region ID, an offset, or a short ID such as {@code PST}.
   *
   * @throws DateTimeException when {@code id} names no zone
   */
  public static long resolve(String id) {
    ZoneId zone = ZoneId.of(id, ZoneId.SHORT_IDS);
    ZoneRules rules = zone.getRules();
    if (rules.isFixedOffset()) {
      return fixedHandle(rules.getOffset(Instant.EPOCH).getTotalSeconds());
    }
    int index = Arrays.binarySearch(REGIONS, zone.getId());
    if (index < 0) {
      throw new DateTimeException("Unknown time zone: " + id);
    }
    synchronized (TABLES) {
      if (TABLES[index] == null) {
        TABLES[index] = Table.of(rules);
      }
    }
    return index;
  }

  /** The offset in seconds at the instant {@code epochSecond}. */
  public static int offsetAtInstant(long zone, long epochSecond) {
    if (zone < 0) {
      return (int) zone;
    }
    return TABLES[(int) zone].offsetAtInstant(epochSecond);
  }

  /**
   * The offset in seconds of the wall-clock value {@code localSecond}, counted as if it were UTC. A
   * value in a gap takes the offset before the transition, and one in an overlap the earlier
   * offset, which is also the offset before the transition.
   */
  public static int offsetAtLocal(long zone, long localSecond) {
    if (zone < 0) {
      return (int) zone;
    }
    return TABLES[(int) zone].offsetAtLocal(localSecond);
  }

  /** A zone ID for the handle, which {@link #resolve} maps back to the same offsets. */
  public static String idOf(long zone) {
    if (zone >= 0) {
      return REGIONS[(int) zone];
    }
    return ZoneOffset.ofTotalSeconds((int) zone).getId();
  }

  private static long fixedHandle(int offsetSeconds) {
    return Long.MIN_VALUE | (offsetSeconds & 0xFFFF_FFFFL);
  }

  /**
   * Transition {@code i} happens at {@code instants[i]}, with offset {@code offsets[i]} before it
   * and {@code offsets[i + 1]} after it. {@code localBounds[i]} is the first wall-clock second that
   * takes the offset after it.
   */
  private record Table(
      long[] instants, long[] localBounds, int[] offsets, long cycleStart, long cycleEnd) {

    static Table of(ZoneRules rules) {
      List<ZoneOffsetTransition> transitions = new ArrayList<>(rules.getTransitions());
      long cycleStart = Long.MAX_VALUE;
      long cycleEnd = Long.MAX_VALUE;
      if (!rules.getTransitionRules().isEmpty()) {
        int lastYear =
            transitions.isEmpty() ? 1800 : transitions.getLast().getDateTimeBefore().getYear();
        int firstCycleYear = lastYear + 1;
        cycleStart = LocalDate.of(firstCycleYear, 1, 1).toEpochDay() * 86_400L;
        cycleEnd = cycleStart + CYCLE_SECONDS;
        // One more year, so a wall-clock value near the cycle's end still finds its bound.
        long tableEnd = cycleEnd + 366L * 86_400L;
        Instant cursor =
            transitions.isEmpty()
                ? Instant.ofEpochSecond(cycleStart)
                : transitions.getLast().getInstant();
        for (ZoneOffsetTransition next = rules.nextTransition(cursor);
            next != null && next.toEpochSecond() < tableEnd;
            next = rules.nextTransition(next.getInstant())) {
          transitions.add(next);
        }
      }
      int count = transitions.size();
      long[] instants = new long[count];
      long[] localBounds = new long[count];
      int[] offsets = new int[count + 1];
      offsets[0] =
          count == 0
              ? rules.getOffset(Instant.EPOCH).getTotalSeconds()
              : transitions.getFirst().getOffsetBefore().getTotalSeconds();
      for (int i = 0; i < count; i++) {
        ZoneOffsetTransition transition = transitions.get(i);
        ZoneOffset before = transition.getOffsetBefore();
        ZoneOffset after = transition.getOffsetAfter();
        instants[i] = transition.toEpochSecond();
        localBounds[i] = instants[i] + Math.max(before.getTotalSeconds(), after.getTotalSeconds());
        offsets[i + 1] = after.getTotalSeconds();
      }
      return new Table(instants, localBounds, offsets, cycleStart, cycleEnd);
    }

    int offsetAtInstant(long epochSecond) {
      return offsets[firstAbove(instants, intoCycle(epochSecond))];
    }

    int offsetAtLocal(long localSecond) {
      return offsets[firstAbove(localBounds, intoCycle(localSecond))];
    }

    private long intoCycle(long second) {
      if (second < cycleEnd) {
        return second;
      }
      return cycleStart + Math.floorMod(second - cycleStart, CYCLE_SECONDS);
    }

    /** The number of entries at or below {@code value}, which indexes the offset in force. */
    private static int firstAbove(long[] sorted, long value) {
      int low = 0;
      int high = sorted.length;
      while (low < high) {
        int middle = (low + high) >>> 1;
        if (sorted[middle] <= value) {
          low = middle + 1;
        } else {
          high = middle;
        }
      }
      return low;
    }
  }
}
