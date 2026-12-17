package io.github.semyonsinchenko.ladybug4j.storage;

/**
 * Worker-local heap staging for bit-packed block decode: a run of whole 32-value chunks is copied
 * out of the pinned page into {@link #words} with one bounded copy, unpacked by the generated
 * heap-word routines into {@link #values}, finished there (frame of reference, sign, stored width)
 * and copied into the destination with one bounded copy. Array accesses are checked once per
 * generated part instead of once per memory-segment load and store.
 *
 * <p>Lifetime: one column of one scan state ({@code WORKER_LOCAL}); never shared between threads.
 */
final class UnpackScratch {

  /** Chunks staged per copy: 256 values. */
  static final int CHUNKS = 8;

  /** The 32-bit words of up to {@link #CHUNKS} chunks of the widest (64-bit) values. */
  final int[] words = new int[CHUNKS * 64];

  /** The unpacked values of up to {@link #CHUNKS} chunks. */
  final long[] values = new long[CHUNKS * 32];

  /** The same values narrowed to four bytes, for 4-byte destinations. */
  final int[] narrow = new int[CHUNKS * 32];
}
