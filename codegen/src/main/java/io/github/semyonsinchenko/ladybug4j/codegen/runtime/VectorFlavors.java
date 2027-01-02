package io.github.semyonsinchenko.ladybug4j.codegen.runtime;

import java.lang.foreign.MemorySegment;
import java.nio.ByteOrder;
import jdk.incubator.vector.IntVector;
import jdk.incubator.vector.LongVector;
import jdk.incubator.vector.VectorOperators;
import jdk.incubator.vector.VectorSpecies;

/**
 * The compare-to-bitmask flavor of compiled filter stages: one whole 64-row word of a fixed-width
 * column compared with a constant, as one result word whose bit {@code i} is row {@code firstRow +
 * i}. Values compare as the signed {@code ComparisonDefinitions} do; the caller ANDs the word once
 * with the validity and selection words, so null rows' bytes are compared but never kept.
 *
 * <p>The caller passes only words whose 64 rows lie inside the batch, so every lane load is in
 * bounds. Each operator has its own method per width, whose comparison is a constant in its own
 * body: C2 intrinsifies it whether or not it inlines the method into a stage. A stage call site C2
 * does not count as hot is not inlined (the method exceeds the small inline size), and a method
 * shared by every operator would then be compiled with a run-time comparison the Vector API does
 * not intrinsify, which allocates per call. The {@code EQ} to {@code GE} codes name the operators
 * in the stage IR.
 */
public final class VectorFlavors {

  public static final int EQ = 0;
  public static final int NE = 1;
  public static final int LT = 2;
  public static final int LE = 3;
  public static final int GT = 4;
  public static final int GE = 5;

  private static final VectorSpecies<Long> LONGS = LongVector.SPECIES_PREFERRED;
  private static final VectorSpecies<Integer> INTS = IntVector.SPECIES_PREFERRED;

  private VectorFlavors() {}

  /** The word of {@code data[firstRow .. firstRow + 63] = constant} over 64-bit rows. */
  public static long compareInt64WordEq(MemorySegment data, long firstRow, long constant) {
    LongVector right = LongVector.broadcast(LONGS, constant);
    long bits = 0;
    for (int i = 0; i < 64; i += LONGS.length()) {
      bits |= longs(data, firstRow + i).compare(VectorOperators.EQ, right).toLong() << i;
    }
    return bits;
  }

  /** The word of {@code data[firstRow .. firstRow + 63] &lt;&gt; constant} over 64-bit rows. */
  public static long compareInt64WordNe(MemorySegment data, long firstRow, long constant) {
    LongVector right = LongVector.broadcast(LONGS, constant);
    long bits = 0;
    for (int i = 0; i < 64; i += LONGS.length()) {
      bits |= longs(data, firstRow + i).compare(VectorOperators.NE, right).toLong() << i;
    }
    return bits;
  }

  /** The word of {@code data[firstRow .. firstRow + 63] &lt; constant} over 64-bit rows. */
  public static long compareInt64WordLt(MemorySegment data, long firstRow, long constant) {
    LongVector right = LongVector.broadcast(LONGS, constant);
    long bits = 0;
    for (int i = 0; i < 64; i += LONGS.length()) {
      bits |= longs(data, firstRow + i).compare(VectorOperators.LT, right).toLong() << i;
    }
    return bits;
  }

  /** The word of {@code data[firstRow .. firstRow + 63] &lt;= constant} over 64-bit rows. */
  public static long compareInt64WordLe(MemorySegment data, long firstRow, long constant) {
    LongVector right = LongVector.broadcast(LONGS, constant);
    long bits = 0;
    for (int i = 0; i < 64; i += LONGS.length()) {
      bits |= longs(data, firstRow + i).compare(VectorOperators.LE, right).toLong() << i;
    }
    return bits;
  }

  /** The word of {@code data[firstRow .. firstRow + 63] &gt; constant} over 64-bit rows. */
  public static long compareInt64WordGt(MemorySegment data, long firstRow, long constant) {
    LongVector right = LongVector.broadcast(LONGS, constant);
    long bits = 0;
    for (int i = 0; i < 64; i += LONGS.length()) {
      bits |= longs(data, firstRow + i).compare(VectorOperators.GT, right).toLong() << i;
    }
    return bits;
  }

  /** The word of {@code data[firstRow .. firstRow + 63] &gt;= constant} over 64-bit rows. */
  public static long compareInt64WordGe(MemorySegment data, long firstRow, long constant) {
    LongVector right = LongVector.broadcast(LONGS, constant);
    long bits = 0;
    for (int i = 0; i < 64; i += LONGS.length()) {
      bits |= longs(data, firstRow + i).compare(VectorOperators.GE, right).toLong() << i;
    }
    return bits;
  }

  /** The word of {@code data[firstRow .. firstRow + 63] = constant} over 32-bit rows. */
  public static long compareInt32WordEq(MemorySegment data, long firstRow, int constant) {
    IntVector right = IntVector.broadcast(INTS, constant);
    long bits = 0;
    for (int i = 0; i < 64; i += INTS.length()) {
      bits |= ints(data, firstRow + i).compare(VectorOperators.EQ, right).toLong() << i;
    }
    return bits;
  }

  /** The word of {@code data[firstRow .. firstRow + 63] &lt;&gt; constant} over 32-bit rows. */
  public static long compareInt32WordNe(MemorySegment data, long firstRow, int constant) {
    IntVector right = IntVector.broadcast(INTS, constant);
    long bits = 0;
    for (int i = 0; i < 64; i += INTS.length()) {
      bits |= ints(data, firstRow + i).compare(VectorOperators.NE, right).toLong() << i;
    }
    return bits;
  }

  /** The word of {@code data[firstRow .. firstRow + 63] &lt; constant} over 32-bit rows. */
  public static long compareInt32WordLt(MemorySegment data, long firstRow, int constant) {
    IntVector right = IntVector.broadcast(INTS, constant);
    long bits = 0;
    for (int i = 0; i < 64; i += INTS.length()) {
      bits |= ints(data, firstRow + i).compare(VectorOperators.LT, right).toLong() << i;
    }
    return bits;
  }

  /** The word of {@code data[firstRow .. firstRow + 63] &lt;= constant} over 32-bit rows. */
  public static long compareInt32WordLe(MemorySegment data, long firstRow, int constant) {
    IntVector right = IntVector.broadcast(INTS, constant);
    long bits = 0;
    for (int i = 0; i < 64; i += INTS.length()) {
      bits |= ints(data, firstRow + i).compare(VectorOperators.LE, right).toLong() << i;
    }
    return bits;
  }

  /** The word of {@code data[firstRow .. firstRow + 63] &gt; constant} over 32-bit rows. */
  public static long compareInt32WordGt(MemorySegment data, long firstRow, int constant) {
    IntVector right = IntVector.broadcast(INTS, constant);
    long bits = 0;
    for (int i = 0; i < 64; i += INTS.length()) {
      bits |= ints(data, firstRow + i).compare(VectorOperators.GT, right).toLong() << i;
    }
    return bits;
  }

  /** The word of {@code data[firstRow .. firstRow + 63] &gt;= constant} over 32-bit rows. */
  public static long compareInt32WordGe(MemorySegment data, long firstRow, int constant) {
    IntVector right = IntVector.broadcast(INTS, constant);
    long bits = 0;
    for (int i = 0; i < 64; i += INTS.length()) {
      bits |= ints(data, firstRow + i).compare(VectorOperators.GE, right).toLong() << i;
    }
    return bits;
  }

  private static LongVector longs(MemorySegment data, long row) {
    return LongVector.fromMemorySegment(LONGS, data, row * Long.BYTES, ByteOrder.LITTLE_ENDIAN);
  }

  private static IntVector ints(MemorySegment data, long row) {
    return IntVector.fromMemorySegment(INTS, data, row * Integer.BYTES, ByteOrder.LITTLE_ENDIAN);
  }
}
