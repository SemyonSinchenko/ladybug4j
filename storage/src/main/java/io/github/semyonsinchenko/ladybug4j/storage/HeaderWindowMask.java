package io.github.semyonsinchenko.ladybug4j.storage;

import java.util.concurrent.atomic.AtomicLong;

/**
 * The CSR header windows of one node group that passed the header rule, shared by the scans of an
 * open database: bit {@code w} covers header entries {@code [w * WINDOW, (w + 1) * WINDOW)}. A
 * group's bytes do not change while the database is open, so a passed window stays valid. Kept out
 * of the decode classes, which take no lock or atomic, like {@link SegmentCache}.
 */
final class HeaderWindowMask {

  /** Header entries per bit; a node group of 131,072 nodes has 64 windows. */
  static final int WINDOW = 2048;

  private final AtomicLong passed = new AtomicLong();

  /** Whether header entries {@code [from, to)} all lie in windows that passed. */
  boolean covers(int from, int to) {
    long bits = passed.get();
    for (int window = from / WINDOW; window <= (to - 1) / WINDOW; window++) {
      if ((bits & (1L << window)) == 0) {
        return false;
      }
    }
    return true;
  }

  /** Records that the whole window starting at entry {@code from} passed. */
  void markPassed(int from) {
    long bit = 1L << (from / WINDOW);
    long bits;
    do {
      bits = passed.get();
    } while ((bits & bit) == 0 && !passed.compareAndSet(bits, bits | bit));
  }
}
