package io.github.semyonsinchenko.ladybug4j.spike;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

import io.github.semyonsinchenko.ladybug4j.spike.memory.ArrowSegmentAdapter;
import java.lang.foreign.MemorySegment;
import java.lang.reflect.Method;
import java.nio.ByteOrder;
import jdk.incubator.vector.FloatVector;
import jdk.incubator.vector.VectorSpecies;
import org.apache.arrow.memory.ArrowBuf;
import org.apache.arrow.memory.RootAllocator;
import org.codehaus.janino.SimpleCompiler;
import org.junit.jupiter.api.Test;

/**
 * Proves a Janino-compiled stage, running under the production flag set, can operate on Arrow-owned
 * buffers through the sanctioned adapter's segments. The generated source deliberately uses only
 * plain Java constructs: this is the shape stage 17's generated classes will have.
 */
class JaninoCompiledStageTest {

  private static final VectorSpecies<Float> SPECIES = FloatVector.SPECIES_256;

  private static final String GENERATED_SOURCE =
      """
      package gen;

      import java.lang.foreign.MemorySegment;
      import java.lang.foreign.ValueLayout;
      import java.nio.ByteOrder;

      import jdk.incubator.vector.FloatVector;
      import jdk.incubator.vector.VectorSpecies;

      public final class GenAddStage {
          private static final VectorSpecies SPECIES = FloatVector.SPECIES_256;

          private GenAddStage() {
          }

          public static void add(MemorySegment a, MemorySegment b, MemorySegment c, int rows) {
              int lane = SPECIES.length();
              int i = 0;
              for (; i + lane <= rows; i += lane) {
                  long offset = (long) i * 4L;
                  FloatVector.fromMemorySegment(SPECIES, a, offset, ByteOrder.LITTLE_ENDIAN)
                          .add(FloatVector.fromMemorySegment(SPECIES, b, offset, ByteOrder.LITTLE_ENDIAN))
                          .intoMemorySegment(c, offset, ByteOrder.LITTLE_ENDIAN);
              }
              for (; i < rows; i++) {
                  c.setAtIndex(
                          ValueLayout.JAVA_FLOAT,
                          i,
                          a.getAtIndex(ValueLayout.JAVA_FLOAT, i) + b.getAtIndex(ValueLayout.JAVA_FLOAT, i));
              }
          }
      }
      """;

  @Test
  void janinoCompiledStageOperatesOnArrowSegments() throws Exception {
    SimpleCompiler compiler = new SimpleCompiler();
    compiler.setParentClassLoader(getClass().getClassLoader());
    compiler.cook(GENERATED_SOURCE);
    Class<?> generated = compiler.getClassLoader().loadClass("gen.GenAddStage");
    Method add =
        generated.getDeclaredMethod(
            "add", MemorySegment.class, MemorySegment.class, MemorySegment.class, int.class);

    int rows = 70; // 8 full 256-bit lanes plus a 6-lane tail
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      ArrowBuf aBuf = allocator.buffer(512);
      ArrowBuf bBuf = allocator.buffer(512);
      ArrowBuf cBuf = allocator.buffer(512);
      try (ArrowSegmentAdapter a = ArrowSegmentAdapter.own(aBuf);
          ArrowSegmentAdapter b = ArrowSegmentAdapter.own(bBuf);
          ArrowSegmentAdapter c = ArrowSegmentAdapter.own(cBuf);
          ArrowSegmentAdapter.Lease aLease = a.lease();
          ArrowSegmentAdapter.Lease bLease = b.lease();
          ArrowSegmentAdapter.Lease cLease = c.lease()) {
        MemorySegment aSegment = aLease.segment();
        MemorySegment bSegment = bLease.segment();
        MemorySegment cSegment = cLease.segment();
        float[] expected = new float[rows];
        for (int i = 0; i < rows; i++) {
          float av = i + 0.25f;
          float bv = rows - i;
          aSegment.setAtIndex(java.lang.foreign.ValueLayout.JAVA_FLOAT, i, av);
          bSegment.setAtIndex(java.lang.foreign.ValueLayout.JAVA_FLOAT, i, bv);
          expected[i] = av + bv;
        }
        add.invoke(null, aSegment, bSegment, cSegment, rows);
        float[] result = new float[rows];
        FloatVector.fromMemorySegment(SPECIES, cSegment, 0, ByteOrder.LITTLE_ENDIAN)
            .intoArray(result, 0);
        for (int i = SPECIES.length(); i < rows; i++) {
          result[i] = cSegment.getAtIndex(java.lang.foreign.ValueLayout.JAVA_FLOAT, i);
        }
        assertArrayEquals(expected, result);
      }
    }
  }
}
