package io.github.semyonsinchenko.ladybug4j.codegen.runtime;

import java.lang.foreign.MemorySegment;
import java.nio.ByteOrder;
import jdk.incubator.vector.IntVector;
import jdk.incubator.vector.LongVector;
import jdk.incubator.vector.VectorOperators;
import jdk.incubator.vector.VectorSpecies;

/**
 * The compare-to-bitmask flavor of compiled filter stages (change 151.3): one whole 64-row word of
 * a fixed-width column compared with a constant, as one result word whose bit {@code i} is row
 * {@code firstRow + i}. Values compare as the signed {@code ComparisonDefinitions} do; the caller
 * ANDs the word once with the validity and selection words, so null rows' bytes are compared but
 * never kept.
 *
 * <p>The caller passes only words whose 64 rows lie inside the batch, so every lane load is in
 * bounds. The operator is one of the {@code EQ}, {@code NE}, {@code LT}, {@code LE}, {@code GT},
 * {@code GE} codes; a compiled stage passes it as a constant, so C2 folds the switch after
 * inlining.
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

  /** The result word of {@code data[firstRow .. firstRow + 63] <op> constant} over 64-bit rows. */
  public static long compareInt64Word(MemorySegment data, long firstRow, long constant, int op) {
    VectorOperators.Comparison comparison = comparison(op);
    LongVector right = LongVector.broadcast(LONGS, constant);
    int lanes = LONGS.length();
    long offset = firstRow * Long.BYTES;
    long bits = 0;
    for (int i = 0; i < 64; i += lanes) {
      LongVector left =
          LongVector.fromMemorySegment(
              LONGS, data, offset + (long) i * Long.BYTES, ByteOrder.LITTLE_ENDIAN);
      bits |= left.compare(comparison, right).toLong() << i;
    }
    return bits;
  }

  /** The result word of {@code data[firstRow .. firstRow + 63] <op> constant} over 32-bit rows. */
  public static long compareInt32Word(MemorySegment data, long firstRow, int constant, int op) {
    VectorOperators.Comparison comparison = comparison(op);
    IntVector right = IntVector.broadcast(INTS, constant);
    int lanes = INTS.length();
    long offset = firstRow * Integer.BYTES;
    long bits = 0;
    for (int i = 0; i < 64; i += lanes) {
      IntVector left =
          IntVector.fromMemorySegment(
              INTS, data, offset + (long) i * Integer.BYTES, ByteOrder.LITTLE_ENDIAN);
      bits |= left.compare(comparison, right).toLong() << i;
    }
    return bits;
  }

  private static VectorOperators.Comparison comparison(int op) {
    return switch (op) {
      case EQ -> VectorOperators.EQ;
      case NE -> VectorOperators.NE;
      case LT -> VectorOperators.LT;
      case LE -> VectorOperators.LE;
      case GT -> VectorOperators.GT;
      case GE -> VectorOperators.GE;
      default -> throw new IllegalArgumentException("comparison code " + op);
    };
  }
}
