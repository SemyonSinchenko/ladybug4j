package io.github.semyonsinchenko.ladybug4j.common.types.internal;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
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
import java.util.Map;
import java.util.TreeMap;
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

  /** What {@link #handleOf} returns for text that names no zone; never a valid handle. */
  public static final long INVALID = Long.MAX_VALUE;

  /**
   * The longest offset spelling {@link #handleOf} parses: a prefix, a sign and {@code hh:mm:ss}.
   */
  private static final int MAX_OFFSET_TEXT = 12;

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
    long handle = handleWithoutTable(id);
    if (handle == INVALID) {
      throw new DateTimeException("Unknown time zone: " + id);
    }
    ensureTable(handle);
    return handle;
  }

  /**
   * The handle {@link #resolve} gives for the UTF-8 zone name {@code text[start, start + length)},
   * or {@link #INVALID} when it names no zone. Region and short IDs are found by a binary search
   * over their bytes and offsets ({@code +hh:mm}, {@code UTC+h}, ...) are parsed in place, so a
   * lookup allocates nothing once its region's table exists. The first lookup loads the names of
   * every region and short ID; a region's table is built on its first lookup.
   */
  public static long handleOf(MemorySegment text, long start, int length) {
    long handle = Names.find(text, start, length);
    if (handle == INVALID) {
      return offsetHandle(text, start, length);
    }
    ensureTable(handle);
    return handle;
  }

  /** A region's handle is its index, an offset's carries the offset, without building a table. */
  private static long handleWithoutTable(String id) {
    ZoneRules rules;
    ZoneId zone;
    try {
      zone = ZoneId.of(id, ZoneId.SHORT_IDS);
      rules = zone.getRules();
    } catch (DateTimeException unknown) {
      return INVALID;
    }
    if (rules.isFixedOffset()) {
      return fixedHandle(rules.getOffset(Instant.EPOCH).getTotalSeconds());
    }
    int index = Arrays.binarySearch(REGIONS, zone.getId());
    return index < 0 ? INVALID : index;
  }

  /** Builds a region's table on its first use; a fixed offset has none. */
  private static void ensureTable(long handle) {
    // A table is immutable with final fields, so a racy non-null read sees it complete.
    if (handle >= 0 && TABLES[(int) handle] == null) {
      synchronized (TABLES) {
        if (TABLES[(int) handle] == null) {
          TABLES[(int) handle] = Table.of(ZoneId.of(REGIONS[(int) handle]).getRules());
        }
      }
    }
  }

  /**
   * The fixed handle of an offset spelled as {@link ZoneId#of} accepts it: {@code Z}, or an
   * optional {@code UTC}, {@code GMT} or {@code UT} prefix followed by a sign and {@code h}, {@code
   * hh}, {@code hhmm}, {@code hh:mm}, {@code hhmmss} or {@code hh:mm:ss}, at most 18 hours; a bare
   * prefix is UTC. {@link #INVALID} otherwise.
   */
  private static long offsetHandle(MemorySegment text, long start, int length) {
    if (length == 0 || length > MAX_OFFSET_TEXT) {
      return INVALID;
    }
    int prefix = 0;
    if (startsWith(text, start, length, "UTC") || startsWith(text, start, length, "GMT")) {
      prefix = 3;
    } else if (startsWith(text, start, length, "UT")) {
      prefix = 2;
    }
    int rest = length - prefix;
    if (rest == 0) {
      return prefix == 0 ? INVALID : UTC;
    }
    byte sign = text.get(ValueLayout.JAVA_BYTE, start + prefix);
    if (prefix == 0 && rest == 1 && sign == 'Z') {
      return UTC;
    }
    if (sign != '+' && sign != '-') {
      return INVALID;
    }
    long digits = start + prefix + 1;
    int hours;
    int minutes = 0;
    int seconds = 0;
    switch (rest - 1) {
      case 1 -> hours = digit(text, digits);
      case 2 -> hours = twoDigits(text, digits);
      case 4 -> {
        hours = twoDigits(text, digits);
        minutes = twoDigits(text, digits + 2);
      }
      case 5 -> {
        hours = twoDigits(text, digits);
        minutes = colonTwoDigits(text, digits + 2);
      }
      case 6 -> {
        hours = twoDigits(text, digits);
        minutes = twoDigits(text, digits + 2);
        seconds = twoDigits(text, digits + 4);
      }
      case 8 -> {
        hours = twoDigits(text, digits);
        minutes = colonTwoDigits(text, digits + 2);
        seconds = colonTwoDigits(text, digits + 5);
      }
      default -> {
        return INVALID;
      }
    }
    boolean valid =
        hours >= 0
            && minutes >= 0
            && seconds >= 0
            && hours <= 18
            && minutes <= 59
            && seconds <= 59
            && (hours < 18 || (minutes | seconds) == 0);
    if (!valid) {
      return INVALID;
    }
    int total = hours * 3600 + minutes * 60 + seconds;
    return fixedHandle(sign == '-' ? -total : total);
  }

  private static boolean startsWith(MemorySegment text, long start, int length, String prefix) {
    if (length < prefix.length()) {
      return false;
    }
    for (int i = 0; i < prefix.length(); i++) {
      if (text.get(ValueLayout.JAVA_BYTE, start + i) != prefix.charAt(i)) {
        return false;
      }
    }
    return true;
  }

  /** A decimal digit's value, or -1. */
  private static int digit(MemorySegment text, long at) {
    int value = text.get(ValueLayout.JAVA_BYTE, at) - '0';
    return value >= 0 && value <= 9 ? value : -1;
  }

  /** Two decimal digits' value, or -1. */
  private static int twoDigits(MemorySegment text, long at) {
    int high = digit(text, at);
    int low = digit(text, at + 1);
    return high < 0 || low < 0 ? -1 : high * 10 + low;
  }

  /** A colon followed by two decimal digits: their value, or -1. */
  private static int colonTwoDigits(MemorySegment text, long at) {
    return text.get(ValueLayout.JAVA_BYTE, at) == ':' ? twoDigits(text, at + 1) : -1;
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

  /**
   * The region IDs and the short IDs ({@link ZoneId#SHORT_IDS}, which take precedence, as in {@link
   * ZoneId#of}), sorted, with their handles. Loaded on the first {@link #handleOf}, since it reads
   * the rules of every region.
   */
  private static final class Names {

    private static final String[] IDS;
    private static final long[] HANDLES;

    static {
      Map<String, Long> handles = new TreeMap<>();
      for (String region : REGIONS) {
        handles.put(region, handleWithoutTable(region));
      }
      for (String shortId : ZoneId.SHORT_IDS.keySet()) {
        handles.put(shortId, handleWithoutTable(shortId));
      }
      handles.values().removeIf(handle -> handle == INVALID);
      IDS = handles.keySet().toArray(String[]::new);
      HANDLES = new long[IDS.length];
      int i = 0;
      for (long handle : handles.values()) {
        HANDLES[i++] = handle;
      }
    }

    private Names() {}

    /** The handle of the ID spelled by the bytes, or {@link #INVALID}. */
    static long find(MemorySegment text, long start, int length) {
      int low = 0;
      int high = IDS.length - 1;
      while (low <= high) {
        int middle = (low + high) >>> 1;
        int order = compare(IDS[middle], text, start, length);
        if (order < 0) {
          low = middle + 1;
        } else if (order > 0) {
          high = middle - 1;
        } else {
          return HANDLES[middle];
        }
      }
      return INVALID;
    }

    /**
     * {@link String#compareTo} order for ASCII IDs against bytes; a non-ASCII byte matches none.
     */
    private static int compare(String id, MemorySegment text, long start, int length) {
      int shared = Math.min(id.length(), length);
      for (int i = 0; i < shared; i++) {
        int order = id.charAt(i) - (text.get(ValueLayout.JAVA_BYTE, start + i) & 0xFF);
        if (order != 0) {
          return order;
        }
      }
      return id.length() - length;
    }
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
