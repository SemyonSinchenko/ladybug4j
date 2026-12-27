package io.github.semyonsinchenko.ladybug4j.function.kernel;

import io.github.semyonsinchenko.ladybug4j.common.types.internal.TimeZones;
import io.github.semyonsinchenko.ladybug4j.function.scalar.DatetimePattern;
import io.github.semyonsinchenko.ladybug4j.function.scalar.IntervalText;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;

/**
 * The last compiled datetime pattern of one evaluator, and its scratch. A constant pattern compiles
 * once; a pattern column compiles only when its text changes from the previous row.
 *
 * <p>Lifetime: worker-local ({@code WORKER_LOCAL}), one per evaluator. Not thread-safe.
 */
public final class PatternCache {

  private byte[] patternBytes = new byte[0];
  private long zone = Long.MIN_VALUE;
  private DatetimePattern pattern;
  private byte[] text = new byte[128];
  private final long[] intervalFields = new long[IntervalText.FIELD_COUNT];
  private final byte[] formatted = new byte[DatetimePattern.MAX_FORMATTED_BYTES];

  /** The compiled pattern, or {@code null} when Spark rejects its text. */
  DatetimePattern get(MemorySegment data, long start, int length, long zoneHandle) {
    if (pattern != null && zone == zoneHandle && same(data, start, length)) {
      return pattern;
    }
    patternBytes = new byte[length];
    MemorySegment.copy(data, ValueLayout.JAVA_BYTE, start, patternBytes, 0, length);
    zone = zoneHandle;
    try {
      pattern =
          DatetimePattern.compile(
              new String(patternBytes, StandardCharsets.UTF_8), TimeZones.idOf(zoneHandle));
    } catch (IllegalArgumentException invalid) {
      pattern = null;
    }
    return pattern;
  }

  /** The bytes at {@code start}, copied to scratch that the next call overwrites. */
  byte[] text(MemorySegment data, long start, int length) {
    if (text.length < length) {
      text = new byte[Math.max(length, text.length * 2)];
    }
    MemorySegment.copy(data, ValueLayout.JAVA_BYTE, start, text, 0, length);
    return text;
  }

  long[] intervalFields() {
    return intervalFields;
  }

  byte[] formatted() {
    return formatted;
  }

  private boolean same(MemorySegment data, long start, int length) {
    if (length != patternBytes.length) {
      return false;
    }
    for (int i = 0; i < length; i++) {
      if (data.get(ValueLayout.JAVA_BYTE, start + i) != patternBytes[i]) {
        return false;
      }
    }
    return true;
  }
}
