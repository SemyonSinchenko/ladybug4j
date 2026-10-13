package io.github.semyonsinchenko.ladybug4j.main;

/** Test-side port of the pinned WAL checksum for building small WAL artifacts in main tests. */
final class WalRoutingSupport {

  private WalRoutingSupport() {}

  static long checksum(byte[] data) {
    long result = 5381L;
    int words = data.length / 8;
    for (int i = 0; i < words; i++) {
      long word = 0;
      for (int j = 7; j >= 0; j--) {
        word = (word << 8) | (data[i * 8 + j] & 0xFFL);
      }
      result ^= word * 0xbf58476d1ce4e5b9L;
    }
    int remainder = data.length % 8;
    if (remainder > 0) {
      long hash = 0xe17a1465L ^ ((long) remainder * 0xc6a4a7935bd1e995L);
      for (int i = 0; i < remainder; i++) {
        hash ^= (data[words * 8 + i] & 0xFFL) << (8 * i);
      }
      hash *= 0xc6a4a7935bd1e995L;
      hash ^= hash >>> 47;
      hash *= 0xc6a4a7935bd1e995L;
      hash ^= hash >>> 47;
      result ^= hash;
    }
    return result;
  }
}
