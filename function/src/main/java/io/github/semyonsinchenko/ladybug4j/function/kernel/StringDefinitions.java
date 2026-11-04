package io.github.semyonsinchenko.ladybug4j.function.kernel;

import io.github.semyonsinchenko.ladybug4j.function.string.StringKernels;
import java.lang.foreign.MemorySegment;

/** The per-value byte-string containment definition. */
public final class StringDefinitions {

  private StringDefinitions() {}

  public static boolean contains(
      MemorySegment haystackData,
      long haystackOffset,
      int haystackLength,
      MemorySegment needleData,
      long needleOffset,
      int needleLength) {
    return StringKernels.contains(
        haystackData, haystackOffset, haystackLength, needleData, needleOffset, needleLength, null);
  }
}
