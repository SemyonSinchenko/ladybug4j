package io.github.semyonsinchenko.ladybug4j.common.memory;

/**
 * Checked arithmetic helpers for allocation sizing. Every buffer byte size and offset count in the
 * execution layer is formed through these checks or equivalent code before any allocation or
 * access; overflow is a deterministic failure, never a wrap.
 *
 * <p>Lifetime: stateless utility ({@code IMMUTABLE_PLAN} semantics, no state).
 */
public final class MemorySizes {

  private MemorySizes() {}

  /** Returns {@code a + b}, rejecting overflow with a descriptive error. */
  public static long checkedAdd(long a, long b) {
    try {
      return Math.addExact(a, b);
    } catch (ArithmeticException overflow) {
      throw new ArithmeticException("memory size overflow: " + a + " + " + b);
    }
  }

  /** Returns {@code a * b}, rejecting overflow with a descriptive error. */
  public static long checkedMultiply(long a, long b) {
    try {
      return Math.multiplyExact(a, b);
    } catch (ArithmeticException overflow) {
      throw new ArithmeticException("memory size overflow: " + a + " * " + b);
    }
  }

  /**
   * Rounds a logical byte size up to the exact capacity the pinned Arrow allocator hands out:
   * powers of two, with 1 rounding to 2. Admission reserves this complete rounded target before
   * allocation, so rounding overhead can never push live bytes past the hard limit; a size-probe
   * test pins the mirror against the allocator, and a mismatch fails the allocation
   * deterministically.
   */
  public static long roundedAllocationBytes(long logicalBytes) {
    if (logicalBytes <= 0) {
      return 0;
    }
    if (logicalBytes == 1) {
      return 2;
    }
    long rounded = Long.highestOneBit(logicalBytes);
    if (rounded > Long.MAX_VALUE >> 1) {
      throw new ArithmeticException("memory size overflow: rounding " + logicalBytes + " bytes");
    }
    return rounded < logicalBytes ? rounded << 1 : rounded;
  }

  /**
   * Rounds {@code size} up to the next multiple of {@code alignment}, rejecting overflow. The
   * alignment must be a positive power of two.
   */
  public static long alignedSize(long size, long alignment) {
    if (alignment <= 0 || Long.bitCount(alignment) != 1) {
      throw new IllegalArgumentException("alignment must be a positive power of two: " + alignment);
    }
    if (size < 0) {
      throw new IllegalArgumentException("negative size: " + size);
    }
    long mask = alignment - 1;
    if (size > Long.MAX_VALUE - mask) {
      throw new ArithmeticException("memory size overflow: aligning " + size + " to " + alignment);
    }
    return (size + mask) & ~mask;
  }
}
