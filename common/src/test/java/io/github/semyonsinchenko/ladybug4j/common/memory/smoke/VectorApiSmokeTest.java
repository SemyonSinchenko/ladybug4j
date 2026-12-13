package io.github.semyonsinchenko.ladybug4j.common.memory.smoke;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

import jdk.incubator.vector.FloatVector;
import jdk.incubator.vector.VectorSpecies;
import org.junit.jupiter.api.Test;

/**
 * Proves the incubator vector module is available and usable under the same JVM flags the
 * production launch uses (wired by the incubator-vector convention plugin). If the flags are
 * dropped anywhere, this test fails to even resolve the module classes.
 */
class VectorApiSmokeTest {

  private static final VectorSpecies<Float> SPECIES = FloatVector.SPECIES_256;

  @Test
  void vectorizedAddMatchesScalarEverywhereIncludingTail() {
    float[] a = new float[257];
    float[] b = new float[257];
    for (int i = 0; i < a.length; i++) {
      a[i] = i;
      b[i] = 2 * i - 1;
    }
    float[] vectorResult = new float[a.length];
    int i = 0;
    for (; i + SPECIES.length() <= a.length; i += SPECIES.length()) {
      FloatVector.fromArray(SPECIES, a, i)
          .add(FloatVector.fromArray(SPECIES, b, i))
          .intoArray(vectorResult, i);
    }
    for (; i < a.length; i++) {
      vectorResult[i] = a[i] + b[i];
    }
    float[] scalarResult = new float[a.length];
    for (int j = 0; j < a.length; j++) {
      scalarResult[j] = a[j] + b[j];
    }
    assertArrayEquals(scalarResult, vectorResult);
  }
}
