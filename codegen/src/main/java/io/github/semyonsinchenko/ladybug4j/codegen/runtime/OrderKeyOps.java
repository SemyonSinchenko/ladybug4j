package io.github.semyonsinchenko.ladybug4j.codegen.runtime;

import io.github.semyonsinchenko.ladybug4j.function.row.Utf8Values;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;

/**
 * The big-endian loads and stores of order-key records at byte offsets, for generated top-k stages
 * (change 136): the byte movement around the order-key definitions, as {@link StateOps} is for
 * aggregate state. A string key's prefix assembly stays with its value-form owner, {@link
 * Utf8Values}, which these calls forward to, so it has one implementation.
 *
 * <p>Lifetime: stateless.
 */
public final class OrderKeyOps {

  private static final ValueLayout.OfLong BE_LONG =
      ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN);
  private static final ValueLayout.OfInt BE_INT =
      ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN);
  private static final ValueLayout.OfShort BE_SHORT =
      ValueLayout.JAVA_SHORT_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN);

  private OrderKeyOps() {}

  /** The unsigned byte at {@code at}. */
  public static int byteAt(MemorySegment records, long at) {
    return Byte.toUnsignedInt(records.get(ValueLayout.JAVA_BYTE, at));
  }

  public static long longAt(MemorySegment records, long at) {
    return records.get(BE_LONG, at);
  }

  public static int intAt(MemorySegment records, long at) {
    return records.get(BE_INT, at);
  }

  /** The unsigned big-endian short at {@code at}. */
  public static int shortAt(MemorySegment records, long at) {
    return Short.toUnsignedInt(records.get(BE_SHORT, at));
  }

  public static void setByte(MemorySegment records, long at, byte value) {
    records.set(ValueLayout.JAVA_BYTE, at, value);
  }

  public static void setShort(MemorySegment records, long at, short value) {
    records.set(BE_SHORT, at, value);
  }

  public static void setInt(MemorySegment records, long at, int value) {
    records.set(BE_INT, at, value);
  }

  public static void setLong(MemorySegment records, long at, long value) {
    records.set(BE_LONG, at, value);
  }

  /** The order key of the {@code length} UTF-8 bytes at {@code start} of {@code data}. */
  public static void utf8Key(
      MemorySegment records, long at, MemorySegment data, long start, long length, boolean desc) {
    Utf8Values.encodeOrderKey(records, at, data, start, length, desc);
  }

  /** A null UTF-8 order key. */
  public static void utf8NullKey(MemorySegment records, long at, boolean desc) {
    Utf8Values.encodeNullOrderKey(records, at, desc);
  }
}
