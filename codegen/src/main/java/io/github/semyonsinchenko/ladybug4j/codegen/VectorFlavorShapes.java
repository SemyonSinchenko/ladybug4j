package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.codegen.runtime.VectorFlavors;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptor;
import io.github.semyonsinchenko.ladybug4j.function.ScalarImplementation;

/**
 * Which kernels have a compare-to-bitmask flavor (change 151.3, its decision record in {@code
 * docs/not-for-humans/kernel-decisions.md}): the six signed comparisons, as {@link VectorFlavors}
 * comparison codes. The emitter stays free of operation names and asks here.
 */
final class VectorFlavorShapes {

  private VectorFlavorShapes() {}

  /** The flavor's comparison code of {@code kernel}, or -1 when it has no flavor. */
  static int comparisonCode(KernelDescriptor kernel) {
    ScalarImplementation implementation = kernel.implementation();
    if (implementation == ScalarImplementation.EQUALS) {
      return VectorFlavors.EQ;
    }
    if (implementation == ScalarImplementation.NOT_EQUALS) {
      return VectorFlavors.NE;
    }
    if (implementation == ScalarImplementation.LESS_THAN) {
      return VectorFlavors.LT;
    }
    if (implementation == ScalarImplementation.LESS_THAN_EQUALS) {
      return VectorFlavors.LE;
    }
    if (implementation == ScalarImplementation.GREATER_THAN) {
      return VectorFlavors.GT;
    }
    return implementation == ScalarImplementation.GREATER_THAN_EQUALS ? VectorFlavors.GE : -1;
  }

  /** The comparison code with its operands swapped: {@code a < b} is {@code b > a}. */
  static int flipped(int op) {
    return switch (op) {
      case VectorFlavors.LT -> VectorFlavors.GT;
      case VectorFlavors.LE -> VectorFlavors.GE;
      case VectorFlavors.GT -> VectorFlavors.LT;
      case VectorFlavors.GE -> VectorFlavors.LE;
      default -> op;
    };
  }
}
