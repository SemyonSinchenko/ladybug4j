package io.github.semyonsinchenko.ladybug4j.codegen.runtime;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128;
import io.github.semyonsinchenko.ladybug4j.expression.SourceRef;
import io.github.semyonsinchenko.ladybug4j.function.kernel.DivisorMagic;
import io.github.semyonsinchenko.ladybug4j.function.string.Utf8Constant;
import java.util.List;

/**
 * The typed constant slots of one generated stage instance: literal values and their nullness,
 * UTF-8 constants, and the source references fallible nodes raise errors with. Generated source
 * reads values only through these slots, so it never contains a literal value or query text, and
 * statements differing only in literal values share one class with different constants.
 *
 * <p>Lifetime: immutable, bound per prepared statement ({@code IMMUTABLE_PLAN}); holds no buffer.
 */
public final class StageConstants {

  private final long[] longs;

  /** The high word of a two-word ({@code INT128}, {@code UINT128}) slot; zero for the others. */
  private final long[] highs;

  private final boolean[] valid;
  private final Object[] objects;

  /**
   * The {@link DivisorMagic} reciprocal of each signed integer slot ({@code int128Reciprocal} for a
   * two-word slot), for the {@code ByMagic} division and remainder definitions; zero, the plain
   * overload's marker, for the others.
   */
  private final long[] divisorMagics;

  private final int[] divisorShifts;

  /**
   * Slots from {@code values}: {@code Long}, {@code Integer} day counts, {@code Double}, {@code
   * Float}, {@code Boolean}, {@link Int128} words, {@link Utf8Constant}, {@link SourceRef}, or
   * {@code null} for a null literal.
   */
  public StageConstants(List<Object> values) {
    int size = values.size();
    longs = new long[size];
    highs = new long[size];
    valid = new boolean[size];
    objects = new Object[size];
    divisorMagics = new long[size];
    divisorShifts = new int[size];
    for (int slot = 0; slot < size; slot++) {
      Object value = values.get(slot);
      valid[slot] = value != null;
      switch (value) {
        case null -> {}
        case Long l -> longs[slot] = l;
        case Integer i -> longs[slot] = i;
        case Short v -> longs[slot] = v;
        case Byte v -> longs[slot] = v;
        case Boolean b -> longs[slot] = b ? 1 : 0;
        // Floating constants keep their exact bits; the accessors convert back without loss.
        case Double d -> longs[slot] = Double.doubleToRawLongBits(d);
        case Float f -> longs[slot] = Float.floatToRawIntBits(f);
        case Int128 words -> {
          longs[slot] = words.low();
          highs[slot] = words.high();
          divisorMagics[slot] = DivisorMagic.int128Reciprocal(words.low(), words.high());
          divisorShifts[slot] = DivisorMagic.int128Shift(words.low(), words.high());
        }
        case Utf8Constant text -> objects[slot] = text;
        case SourceRef source -> objects[slot] = source;
        default ->
            throw new IllegalArgumentException(
                "slot " + slot + " cannot hold " + value.getClass().getName());
      }
      if (value instanceof Long
          || value instanceof Integer
          || value instanceof Short
          || value instanceof Byte) {
        divisorMagics[slot] = DivisorMagic.magic(longs[slot]);
        divisorShifts[slot] = DivisorMagic.shift(longs[slot]);
      }
    }
  }

  /** The number of slots. */
  public int size() {
    return longs.length;
  }

  /** Whether slot {@code slot} holds a non-null value. */
  public boolean isValid(int slot) {
    return valid[slot];
  }

  /** The {@code INT64} value of slot {@code slot}; zero for null. */
  public long longAt(int slot) {
    return longs[slot];
  }

  /** The high word of the two-word value of slot {@code slot}; zero for null. */
  public long highAt(int slot) {
    return highs[slot];
  }

  /** The {@code INT32} value of slot {@code slot}; zero for null. */
  public int intAt(int slot) {
    return (int) longs[slot];
  }

  /** The 16-bit value of slot {@code slot}; zero for null. */
  public short shortAt(int slot) {
    return (short) longs[slot];
  }

  /** The 8-bit value of slot {@code slot}; zero for null. */
  public byte byteAt(int slot) {
    return (byte) longs[slot];
  }

  /**
   * The divisor reciprocal of slot {@code slot}; zero when it has none (see {@link DivisorMagic}).
   */
  public long divisorMagicAt(int slot) {
    return divisorMagics[slot];
  }

  /** The divisor reciprocal's shift of slot {@code slot}. */
  public int divisorShiftAt(int slot) {
    return divisorShifts[slot];
  }

  /** The {@code DOUBLE} value of slot {@code slot}; zero for null. */
  public double doubleAt(int slot) {
    return Double.longBitsToDouble(longs[slot]);
  }

  /** The {@code FLOAT} value of slot {@code slot}; zero for null. */
  public float floatAt(int slot) {
    return Float.intBitsToFloat((int) longs[slot]);
  }

  /** The Boolean value of slot {@code slot}; {@code false} for null. */
  public boolean booleanAt(int slot) {
    return longs[slot] != 0;
  }

  /** The byte length of the UTF-8 constant in slot {@code slot}; zero for null. */
  public int utf8Length(int slot) {
    return objects[slot] instanceof Utf8Constant text ? text.length() : 0;
  }

  /** The UTF-8 constant in slot {@code slot}, or {@code null}. */
  public Utf8Constant utf8(int slot) {
    return objects[slot] instanceof Utf8Constant text ? text : null;
  }

  /** The source reference in slot {@code slot}. */
  public SourceRef source(int slot) {
    return (SourceRef) objects[slot];
  }
}
