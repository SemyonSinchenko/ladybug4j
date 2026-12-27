package io.github.semyonsinchenko.ladybug4j.common.memory.accounting;

/**
 * Checked arithmetic helpers for allocation sizing. Every buffer byte size and offset count in the
 * execution layer is formed through these checks or equivalent code before any allocation or
 * access; overflow is a deterministic failure, never a wrap.
 *
 * <p>Lifetime: stateless utility ({@code IMMUTABLE_PLAN} semantics, no state).
 */
public final class MemorySizes {

  /**
   * The offset alignment of every member of a buffer group, Arrow's recommended buffer alignment.
   * Allocations themselves come from the C allocator and are at least 16-byte aligned.
   */
  public static final long GROUP_MEMBER_ALIGNMENT = 64;

  /**
   * How many bytes a buffer group may round to beyond its members rounded one by one: the most
   * {@link #groupFits} accepts. One kibibyte costs far less than the shared arena a separate owner
   * opens and closes, so tiny buffers may share an owner, while groups that would round to the next
   * power of two of a large buffer are refused.
   */
  public static final long GROUP_ROUNDING_ALLOWANCE = 1024;

  /** Requests below this size round to the next power of two; 16 MiB. */
  public static final long ROUNDING_CHUNK_BYTES = 16L << 20;

  private MemorySizes() {}

  /**
   * Whether buffers of {@code memberBytes} may share one owner: the rounded size of their {@link
   * #groupOffsets} layout exceeds the sum of their individually rounded sizes by at most {@link
   * #GROUP_ROUNDING_ALLOWANCE}. Below its chunk size the allocator rounds to a power of two, so,
   * for example, 16 384 value bytes and 256 validity bytes do not fit (32 KiB against 16 640
   * bytes), while two 16 KiB arrays do (32 KiB exactly).
   *
   * @throws IllegalArgumentException if a member size is negative
   * @throws ArithmeticException if the layout overflows
   */
  public static boolean groupFits(long... memberBytes) {
    long[] offsets = groupOffsets(memberBytes);
    long separate = 0;
    for (long bytes : memberBytes) {
      separate = checkedAdd(separate, roundedAllocationBytes(bytes));
    }
    return roundedAllocationBytes(offsets[memberBytes.length])
        <= checkedAdd(separate, GROUP_ROUNDING_ALLOWANCE);
  }

  /**
   * Lays out a buffer group: one allocation whose members are the ranges {@code [offsets[i],
   * offsets[i] + memberBytes[i])}, each starting at a multiple of {@link #GROUP_MEMBER_ALIGNMENT}
   * and in the given order. Returns {@code memberBytes.length + 1} offsets; the last is the group's
   * logical size, the end of the last member. A zero-byte member gets an offset and an empty range.
   *
   * @throws IllegalArgumentException if a member size is negative
   * @throws ArithmeticException if the layout overflows
   */
  public static long[] groupOffsets(long... memberBytes) {
    long[] offsets = new long[memberBytes.length + 1];
    long end = 0;
    for (int i = 0; i < memberBytes.length; i++) {
      if (memberBytes[i] < 0) {
        throw new IllegalArgumentException(
            "negative size of group member " + i + ": " + memberBytes[i]);
      }
      offsets[i] = alignedSize(end, GROUP_MEMBER_ALIGNMENT);
      end = checkedAdd(offsets[i], memberBytes[i]);
    }
    offsets[memberBytes.length] = end;
    return offsets;
  }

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
   * The exact capacity {@link NativeAllocator} hands out for a request of {@code logicalBytes}.
   * Below {@link #ROUNDING_CHUNK_BYTES} that is the next power of two, with 1 rounding to 2; at or
   * above it, the request itself. Zero and negative sizes map to zero, as an empty request
   * allocates nothing. Admission reserves this complete target before allocation, so rounding
   * overhead can never push live bytes past the hard limit; {@link MemoryOwner#allocate} asks the
   * serving allocator's own policy and fails deterministically on a capacity mismatch.
   */
  public static long roundedAllocationBytes(long logicalBytes) {
    if (logicalBytes <= 0) {
      return 0;
    }
    // Below the chunk size the next power of two, at or above it the request itself: the policy
    // the engine's allocator kept from Arrow's default, so reservations stay unchanged.
    if (logicalBytes >= ROUNDING_CHUNK_BYTES) {
      return logicalBytes;
    }
    if (logicalBytes == 1) {
      return 2;
    }
    return Long.highestOneBit(logicalBytes - 1) << 1;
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
