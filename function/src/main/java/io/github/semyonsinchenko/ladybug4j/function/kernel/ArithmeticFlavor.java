package io.github.semyonsinchenko.ladybug4j.function.kernel;

import io.github.semyonsinchenko.ladybug4j.common.support.PlatformSupport;

/**
 * The guard the generated interpreter kernels test before they call {@link VectorArithmetic}. This
 * class imports no Vector API type, and {@link #VECTOR} reads {@link VectorArithmetic#ENABLED} only
 * when the Vector API module is present, so a JVM without the module never loads {@code
 * VectorArithmetic}.
 */
public final class ArithmeticFlavor {

  /** Whether the dense arithmetic loops take the vector flavor for whole words. */
  public static final boolean VECTOR = PlatformSupport.VECTOR_API && VectorArithmetic.ENABLED;

  private ArithmeticFlavor() {}
}
