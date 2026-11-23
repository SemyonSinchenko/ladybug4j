package io.github.semyonsinchenko.ladybug4j.common.testing;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;

/**
 * The execution vector capacity of tests below the processor module, which cannot read the
 * execution options' default: {@link Limits#DEFAULT_VECTOR_CAPACITY}, or the value of the {@value
 * #PROPERTY} system property that the {@code capacityTest} Gradle task sets. The processor's {@code
 * ExecutionOptions} reads the same property for its default; a test that pins the native default
 * uses {@link Limits#DEFAULT_VECTOR_CAPACITY} directly instead.
 */
public final class TestVectorCapacity {

  /** The system property of the capacity test task; equal to {@code ExecutionOptions}'s. */
  public static final String PROPERTY = "ladybug4j.vectorCapacity";

  private TestVectorCapacity() {}

  /** The vector capacity of this test JVM. */
  public static int rows() {
    String value = System.getProperty(PROPERTY);
    return value == null || value.isBlank()
        ? Limits.DEFAULT_VECTOR_CAPACITY
        : Integer.parseInt(value.strip());
  }
}
