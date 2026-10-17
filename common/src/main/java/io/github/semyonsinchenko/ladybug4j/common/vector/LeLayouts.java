package io.github.semyonsinchenko.ladybug4j.common.vector;

import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;

/**
 * Explicit little-endian value layouts with single-byte alignment. Unaligned access is required by
 * sliced vectors whose byte offsets are not multiples of their element width; the little-endian
 * order is required by the Arrow-compatible on-wire layout.
 */
final class LeLayouts {

  static final ValueLayout.OfByte BYTE = ValueLayout.JAVA_BYTE;
  static final ValueLayout.OfShort SHORT =
      (ValueLayout.OfShort)
          ValueLayout.JAVA_SHORT.withOrder(ByteOrder.LITTLE_ENDIAN).withByteAlignment(1);
  static final ValueLayout.OfInt INT =
      (ValueLayout.OfInt)
          ValueLayout.JAVA_INT.withOrder(ByteOrder.LITTLE_ENDIAN).withByteAlignment(1);
  static final ValueLayout.OfLong LONG =
      (ValueLayout.OfLong)
          ValueLayout.JAVA_LONG.withOrder(ByteOrder.LITTLE_ENDIAN).withByteAlignment(1);
  static final ValueLayout.OfFloat FLOAT =
      (ValueLayout.OfFloat)
          ValueLayout.JAVA_FLOAT.withOrder(ByteOrder.LITTLE_ENDIAN).withByteAlignment(1);
  static final ValueLayout.OfDouble DOUBLE =
      (ValueLayout.OfDouble)
          ValueLayout.JAVA_DOUBLE.withOrder(ByteOrder.LITTLE_ENDIAN).withByteAlignment(1);

  private LeLayouts() {}
}
