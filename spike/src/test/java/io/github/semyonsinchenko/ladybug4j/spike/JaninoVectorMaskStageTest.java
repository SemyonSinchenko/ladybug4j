package io.github.semyonsinchenko.ladybug4j.spike;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.reflect.Method;
import java.nio.ByteOrder;
import java.util.Random;
import org.codehaus.commons.compiler.CompileException;
import org.codehaus.janino.SimpleCompiler;
import org.junit.jupiter.api.Test;

/**
 * Stage-21 feasibility: the Vector API constructs the generated comparison templates need compile
 * with Janino 3.1.12 under the production flags, using raw {@code VectorSpecies}/{@code VectorMask}
 * types: {@code LongVector}/{@code IntVector} {@code compare} against a broadcast scalar, {@code
 * VectorMask.fromLong} of a shifted validity word, {@code indexInRange} tails with masked
 * little-endian {@code fromMemorySegment} loads, and {@code toLong} packing into 64-row words. The
 * compiled class must equal a scalar loop on full, tail, and sliced (unaligned) segments.
 */
public class JaninoVectorMaskStageTest {

  private static final ValueLayout.OfLong LONG_LE =
      ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
  private static final ValueLayout.OfInt INT_LE =
      ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

  /**
   * One 64-row word of {@code value > threshold} over rows {@code [row, min(row + 64, end))}, each
   * result bit ANDed with the row's validity bit from {@code validWord}. Raw generic types only, as
   * Janino has limited generics.
   */
  private static final String SOURCE =
      """
      package gen;

      import java.lang.foreign.MemorySegment;
      import java.nio.ByteOrder;
      import jdk.incubator.vector.IntVector;
      import jdk.incubator.vector.LongVector;
      import jdk.incubator.vector.VectorMask;
      import jdk.incubator.vector.VectorOperators;
      import jdk.incubator.vector.VectorSpecies;

      public final class GenMaskStage {
          private static final VectorSpecies LONGS = LongVector.SPECIES_PREFERRED;
          private static final VectorSpecies INTS = IntVector.SPECIES_PREFERRED;

          private GenMaskStage() {
          }

          public static long longWord(
                  MemorySegment data, int base, int row, int end, long threshold, long validWord) {
              int lanes = LONGS.length();
              long bits = 0L;
              for (int j = 0; j < 64; j += lanes) {
                  int r = row + j;
                  if (r >= end) {
                      break;
                  }
                  long offset = ((long) base + r) << 3;
                  VectorMask valid = VectorMask.fromLong(LONGS, validWord >>> j);
                  VectorMask hit;
                  if (r + lanes <= end) {
                      LongVector v = LongVector.fromMemorySegment(LONGS, data, offset, ByteOrder.LITTLE_ENDIAN);
                      hit = v.compare(VectorOperators.GT, threshold);
                  } else {
                      VectorMask tail = LONGS.indexInRange(r, end);
                      LongVector v = LongVector.fromMemorySegment(LONGS, data, offset, ByteOrder.LITTLE_ENDIAN, tail);
                      hit = v.compare(VectorOperators.GT, threshold).and(tail);
                  }
                  bits |= hit.and(valid).toLong() << j;
              }
              return bits;
          }

          public static long intWord(
                  MemorySegment data, int base, int row, int end, int threshold, long validWord) {
              int lanes = INTS.length();
              long bits = 0L;
              for (int j = 0; j < 64; j += lanes) {
                  int r = row + j;
                  if (r >= end) {
                      break;
                  }
                  long offset = ((long) base + r) << 2;
                  VectorMask valid = VectorMask.fromLong(INTS, validWord >>> j);
                  VectorMask hit;
                  if (r + lanes <= end) {
                      IntVector v = IntVector.fromMemorySegment(INTS, data, offset, ByteOrder.LITTLE_ENDIAN);
                      hit = v.compare(VectorOperators.GT, threshold);
                  } else {
                      VectorMask tail = INTS.indexInRange(r, end);
                      IntVector v = IntVector.fromMemorySegment(INTS, data, offset, ByteOrder.LITTLE_ENDIAN, tail);
                      hit = v.compare(VectorOperators.GT, threshold).and(tail);
                  }
                  bits |= hit.and(valid).toLong() << j;
              }
              return bits;
          }
      }
      """;

  /** An unsigned comparison constant read through a precompiled helper field. */
  private static final String UNSIGNED_SOURCE =
      """
      package gen;

      import java.lang.foreign.MemorySegment;
      import java.nio.ByteOrder;
      import jdk.incubator.vector.LongVector;
      import jdk.incubator.vector.VectorOperators;
      import jdk.incubator.vector.VectorSpecies;

      public final class GenUnsignedStage {
          private static final VectorSpecies LONGS = LongVector.SPECIES_PREFERRED;
          private static final VectorOperators.Comparison ULT =
                  io.github.semyonsinchenko.ladybug4j.spike.JaninoVectorMaskStageTest.UNSIGNED_LESS;

          private GenUnsignedStage() {
          }

          public static long lessBits(MemorySegment data, long bound) {
              LongVector v = LongVector.fromMemorySegment(LONGS, data, 0L, ByteOrder.LITTLE_ENDIAN);
              return v.compare(ULT, bound).toLong();
          }
      }
      """;

  /** The JDK 25 name of the unsigned less-than comparison; JDK 21 named it {@code UNSIGNED_LT}. */
  public static final jdk.incubator.vector.VectorOperators.Comparison UNSIGNED_LESS =
      jdk.incubator.vector.VectorOperators.ULT;

  @Test
  void maskTemplatesCompileAndEqualScalarOnFullTailAndSlicedSegments() throws Exception {
    Class<?> stage = compile(SOURCE, "gen.GenMaskStage");
    Method longWord =
        stage.getDeclaredMethod(
            "longWord",
            MemorySegment.class,
            int.class,
            int.class,
            int.class,
            long.class,
            long.class);
    Method intWord =
        stage.getDeclaredMethod(
            "intWord", MemorySegment.class, int.class, int.class, int.class, int.class, long.class);
    Random random = new Random(21);
    try (Arena arena = Arena.ofConfined()) {
      for (int base : new int[] {0, 3}) {
        for (int end : new int[] {64, 128, 61, 70, 1, 0}) {
          int rows = base + Math.max(end, 64);
          // Exactly the bytes the rows need: a tail load past them would fail its bound check.
          MemorySegment longs = arena.allocate((long) (base + end) * 8 + 1).asSlice(1);
          MemorySegment ints = arena.allocate((long) (base + end) * 4 + 1).asSlice(1);
          long[] longValues = new long[rows];
          int[] intValues = new int[rows];
          for (int r = 0; r < base + end; r++) {
            longValues[r] = random.nextLong(-50, 50);
            intValues[r] = random.nextInt(-50, 50);
            longs.set(LONG_LE, (long) r << 3, longValues[r]);
            ints.set(INT_LE, (long) r << 2, intValues[r]);
          }
          for (int row = 0; row < end; row += 64) {
            long validWord = random.nextLong();
            long expectedLong = 0;
            long expectedInt = 0;
            for (int lane = 0; lane < 64 && row + lane < end; lane++) {
              boolean valid = (validWord >>> lane & 1) != 0;
              if (valid && longValues[base + row + lane] > 7) {
                expectedLong |= 1L << lane;
              }
              if (valid && intValues[base + row + lane] > 7) {
                expectedInt |= 1L << lane;
              }
            }
            assertEquals(expectedLong, longWord.invoke(null, longs, base, row, end, 7L, validWord));
            assertEquals(expectedInt, intWord.invoke(null, ints, base, row, end, 7, validWord));
          }
        }
      }
    }
  }

  @Test
  void unsignedComparisonConstantsComeFromAPrecompiledHelper() throws Exception {
    Class<?> stage = compile(UNSIGNED_SOURCE, "gen.GenUnsignedStage");
    Method less = stage.getDeclaredMethod("lessBits", MemorySegment.class, long.class);
    int lanes = jdk.incubator.vector.LongVector.SPECIES_PREFERRED.length();
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment data = arena.allocate((long) lanes * 8);
      long expected = 0;
      for (int lane = 0; lane < lanes; lane++) {
        long value = lane % 2 == 0 ? -1L : lane;
        data.set(LONG_LE, (long) lane << 3, value);
        if (Long.compareUnsigned(value, 100) < 0) {
          expected |= 1L << lane;
        }
      }
      assertEquals(expected, less.invoke(null, data, 100L));
    }
  }

  @Test
  void theJdk21UnsignedNameDoesNotCompileOnThisJdk() {
    String renamed = SOURCE.replace("VectorOperators.GT", "VectorOperators.UNSIGNED_GT");
    assertThrows(CompileException.class, () -> compile(renamed, "gen.GenMaskStage"));
  }

  private Class<?> compile(String source, String name) throws Exception {
    SimpleCompiler compiler = new SimpleCompiler();
    compiler.setParentClassLoader(getClass().getClassLoader());
    compiler.cook(source);
    return compiler.getClassLoader().loadClass(name);
  }
}
