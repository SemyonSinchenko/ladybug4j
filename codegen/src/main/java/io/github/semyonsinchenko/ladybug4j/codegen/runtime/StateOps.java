package io.github.semyonsinchenko.ladybug4j.codegen.runtime;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * Little-endian loads and stores at byte offsets of an aggregate state area, and its seen bits, for
 * generated aggregate update stages (change 136). A state column starts at {@code base + capacity *
 * offset}, which need not be a multiple of the value width, so these address bytes, not rows. They
 * are the operand access of the generated loops, as {@link VectorOps} is for vectors, and carry no
 * operation of their own.
 *
 * <p>Lifetime: stateless.
 */
public final class StateOps {

  private StateOps() {}

  public static byte getByte(MemorySegment region, long at) {
    return region.get(ValueLayout.JAVA_BYTE, at);
  }

  public static void setByte(MemorySegment region, long at, byte value) {
    region.set(ValueLayout.JAVA_BYTE, at, value);
  }

  public static short getShort(MemorySegment region, long at) {
    return region.get(NativeLayouts.LE_SHORT, at);
  }

  public static void setShort(MemorySegment region, long at, short value) {
    region.set(NativeLayouts.LE_SHORT, at, value);
  }

  public static int getInt(MemorySegment region, long at) {
    return region.get(NativeLayouts.LE_INT, at);
  }

  public static void setInt(MemorySegment region, long at, int value) {
    region.set(NativeLayouts.LE_INT, at, value);
  }

  public static long getLong(MemorySegment region, long at) {
    return region.get(NativeLayouts.LE_LONG, at);
  }

  public static void setLong(MemorySegment region, long at, long value) {
    region.set(NativeLayouts.LE_LONG, at, value);
  }

  /**
   * Sets the seen bit of entry row {@code row} in the bitmap column at {@code bits}, one byte per
   * eight rows, and returns whether it was already set.
   */
  public static boolean testAndSetSeen(MemorySegment region, long bits, long row) {
    long at = bits + (row >>> 3);
    int mask = 1 << (row & 7);
    int current = region.get(ValueLayout.JAVA_BYTE, at);
    if ((current & mask) != 0) {
      return true;
    }
    region.set(ValueLayout.JAVA_BYTE, at, (byte) (current | mask));
    return false;
  }
}
