package io.github.semyonsinchenko.ladybug4j.function.kernel;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import java.lang.foreign.MemorySegment;
import java.nio.ByteOrder;
import jdk.incubator.vector.DoubleVector;
import jdk.incubator.vector.LongVector;
import jdk.incubator.vector.VectorMask;
import jdk.incubator.vector.VectorOperators;
import jdk.incubator.vector.VectorSpecies;

/**
 * The vector flavor of the interpreter's dense arithmetic loops: one whole 64-row word of two
 * unflat {@code INT64} or {@code DOUBLE} columns added, subtracted or multiplied lane by lane, the
 * results stored at {@code out}. Every lane is computed, null and unselected ones included; the
 * caller applies validity and selection, so a garbage lane's value is never kept.
 *
 * <p>{@code INT64} words return the lanes whose result overflowed, exactly as {@link
 * ArithmeticDefinitions#add}, {@link ArithmeticDefinitions#subtract} and {@link
 * ArithmeticDefinitions#multiply} decide it (for {@code *} a vector candidate test followed by the
 * exact check on candidate lanes only). The caller re-runs the selected valid lanes of a word with
 * any overflow lane through the scalar definition in position order, which raises the error the
 * per-row loop raises. {@code DOUBLE} words follow {@code addDouble}, {@code subtractDouble} and
 * {@code multiplyDouble}, including their NaN operand rule.
 *
 * <p>The caller passes only words whose 64 rows lie inside the batch, so every load and store is in
 * bounds; byte offsets need no alignment. The flavor runs only where {@link #ENABLED}: the
 * measurement recorded a win on 512-bit preferred species and none on 256-bit ones
 * (kernel-decisions.md).
 */
public final class VectorArithmetic {

  public static final int ADD = 0;
  public static final int SUBTRACT = 1;
  public static final int MULTIPLY = 2;

  /**
   * The system property that turns the flavor on whatever the species width; the expression tests
   * set it so that every machine runs the vector path. Not a user setting.
   */
  public static final String FORCE_PROPERTY = "ladybug4j.forceVectorArithmetic";

  /** The narrowest preferred species, in bits, with a measured win. */
  public static final int MEASURED_BITS = 512;

  private static final VectorSpecies<Long> LONGS = LongVector.SPECIES_PREFERRED;
  private static final VectorSpecies<Double> DOUBLES = DoubleVector.SPECIES_PREFERRED;

  /** Whether the interpreter's dense arithmetic loops take this flavor for whole words. */
  public static final boolean ENABLED =
      LONGS.vectorBitSize() >= MEASURED_BITS || Boolean.getBoolean(FORCE_PROPERTY);

  // Operands in [-2^31, 2^31) (after offsetting by 2^31, unsigned below 2^32) cannot overflow a
  // 64-bit product.
  private static final long HALF = 1L << 31;
  private static final long RANGE = 1L << 32;

  private VectorArithmetic() {}

  /**
   * Writes {@code left <op> right} for the 64 rows at byte offsets {@code leftAt}, {@code rightAt}
   * and {@code outAt}, and returns the word of lanes whose result overflowed {@code INT64}.
   */
  public static long int64Word(
      MemorySegment left,
      long leftAt,
      MemorySegment right,
      long rightAt,
      MemorySegment out,
      long outAt,
      int op) {
    return switch (op) {
      case ADD -> addInt64(left, leftAt, right, rightAt, out, outAt);
      case SUBTRACT -> subtractInt64(left, leftAt, right, rightAt, out, outAt);
      case MULTIPLY -> multiplyInt64(left, leftAt, right, rightAt, out, outAt);
      default -> throw new IllegalArgumentException("arithmetic code " + op);
    };
  }

  private static long addInt64(
      MemorySegment left,
      long leftAt,
      MemorySegment right,
      long rightAt,
      MemorySegment out,
      long outAt) {
    int lanes = LONGS.length();
    long flags = 0;
    for (int i = 0; i < 64; i += lanes) {
      long step = (long) i << 3;
      LongVector a = load(left, leftAt + step);
      LongVector b = load(right, rightAt + step);
      LongVector r = a.add(b);
      r.intoMemorySegment(out, outAt + step, ByteOrder.LITTLE_ENDIAN);
      VectorMask<Long> overflow =
          a.lanewise(VectorOperators.XOR, r)
              .and(b.lanewise(VectorOperators.XOR, r))
              .compare(VectorOperators.LT, 0L);
      flags |= overflow.toLong() << i;
    }
    return flags;
  }

  private static long subtractInt64(
      MemorySegment left,
      long leftAt,
      MemorySegment right,
      long rightAt,
      MemorySegment out,
      long outAt) {
    int lanes = LONGS.length();
    long flags = 0;
    for (int i = 0; i < 64; i += lanes) {
      long step = (long) i << 3;
      LongVector a = load(left, leftAt + step);
      LongVector b = load(right, rightAt + step);
      LongVector r = a.sub(b);
      r.intoMemorySegment(out, outAt + step, ByteOrder.LITTLE_ENDIAN);
      VectorMask<Long> overflow =
          a.lanewise(VectorOperators.XOR, b)
              .and(a.lanewise(VectorOperators.XOR, r))
              .compare(VectorOperators.LT, 0L);
      flags |= overflow.toLong() << i;
    }
    return flags;
  }

  private static long multiplyInt64(
      MemorySegment left,
      long leftAt,
      MemorySegment right,
      long rightAt,
      MemorySegment out,
      long outAt) {
    int lanes = LONGS.length();
    long candidates = 0;
    for (int i = 0; i < 64; i += lanes) {
      long step = (long) i << 3;
      LongVector a = load(left, leftAt + step);
      LongVector b = load(right, rightAt + step);
      a.mul(b).intoMemorySegment(out, outAt + step, ByteOrder.LITTLE_ENDIAN);
      VectorMask<Long> wide =
          a.add(HALF)
              .compare(VectorOperators.UGE, RANGE)
              .or(b.add(HALF).compare(VectorOperators.UGE, RANGE));
      candidates |= wide.toLong() << i;
    }
    return candidates == 0 ? 0 : exactMultiplyOverflows(left, leftAt, right, rightAt, candidates);
  }

  /** The candidate lanes whose product really overflows, by the scalar definition's test. */
  private static long exactMultiplyOverflows(
      MemorySegment left, long leftAt, MemorySegment right, long rightAt, long candidates) {
    long overflows = 0;
    long remaining = candidates;
    while (remaining != 0) {
      int lane = Long.numberOfTrailingZeros(remaining);
      remaining &= remaining - 1;
      long a = left.get(NativeLayouts.LE_LONG, leftAt + ((long) lane << 3));
      long b = right.get(NativeLayouts.LE_LONG, rightAt + ((long) lane << 3));
      if (Math.multiplyHigh(a, b) != ((a * b) >> 63)) {
        overflows |= 1L << lane;
      }
    }
    return overflows;
  }

  // DOUBLE words: left <op> right for the 64 rows at byte offsets leftAt, rightAt and outAt, by
  // ArithmeticDefinitions.addDouble, subtractDouble and multiplyDouble. Each operator has a method
  // of its own that the generated loops call directly: a method taking the operator as a value was
  // compiled without vector intrinsics where a query used two operators.
  //
  // The NaN rule: a vector holding a NaN left lane recomputes those lanes as left + left. x86
  // already
  // returns the first NaN operand, but AArch64 prefers a signalling right NaN, and C2 may commute
  // the operands of + and *, so the rule is applied explicitly as the scalar definitions do.

  public static void addDoubleWord(
      MemorySegment left,
      long leftAt,
      MemorySegment right,
      long rightAt,
      MemorySegment out,
      long outAt) {
    int lanes = DOUBLES.length();
    for (int i = 0; i < 64; i += lanes) {
      long step = (long) i << 3;
      DoubleVector a = loadDoubles(left, leftAt + step);
      DoubleVector b = loadDoubles(right, rightAt + step);
      DoubleVector r = a.add(b);
      VectorMask<Double> nan = a.compare(VectorOperators.NE, a);
      if (nan.anyTrue()) {
        r = r.blend(a.add(a), nan);
      }
      r.intoMemorySegment(out, outAt + step, ByteOrder.LITTLE_ENDIAN);
    }
  }

  public static void subtractDoubleWord(
      MemorySegment left,
      long leftAt,
      MemorySegment right,
      long rightAt,
      MemorySegment out,
      long outAt) {
    int lanes = DOUBLES.length();
    for (int i = 0; i < 64; i += lanes) {
      long step = (long) i << 3;
      DoubleVector a = loadDoubles(left, leftAt + step);
      DoubleVector b = loadDoubles(right, rightAt + step);
      DoubleVector r = a.sub(b);
      VectorMask<Double> nan = a.compare(VectorOperators.NE, a);
      if (nan.anyTrue()) {
        r = r.blend(a.add(a), nan);
      }
      r.intoMemorySegment(out, outAt + step, ByteOrder.LITTLE_ENDIAN);
    }
  }

  public static void multiplyDoubleWord(
      MemorySegment left,
      long leftAt,
      MemorySegment right,
      long rightAt,
      MemorySegment out,
      long outAt) {
    int lanes = DOUBLES.length();
    for (int i = 0; i < 64; i += lanes) {
      long step = (long) i << 3;
      DoubleVector a = loadDoubles(left, leftAt + step);
      DoubleVector b = loadDoubles(right, rightAt + step);
      DoubleVector r = a.mul(b);
      VectorMask<Double> nan = a.compare(VectorOperators.NE, a);
      if (nan.anyTrue()) {
        r = r.blend(a.add(a), nan);
      }
      r.intoMemorySegment(out, outAt + step, ByteOrder.LITTLE_ENDIAN);
    }
  }

  private static DoubleVector loadDoubles(MemorySegment segment, long at) {
    return DoubleVector.fromMemorySegment(DOUBLES, segment, at, ByteOrder.LITTLE_ENDIAN);
  }

  private static LongVector load(MemorySegment segment, long at) {
    return LongVector.fromMemorySegment(LONGS, segment, at, ByteOrder.LITTLE_ENDIAN);
  }
}
