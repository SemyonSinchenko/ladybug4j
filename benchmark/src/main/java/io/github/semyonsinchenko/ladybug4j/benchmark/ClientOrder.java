package io.github.semyonsinchenko.ladybug4j.benchmark;

/**
 * The query order of one load-mode client, shared with the native runner, which reproduces it from
 * the same committed test vectors ({@code client-order-vectors.json}). A client executes rounds;
 * each round is a permutation of the query indices {@code 0 .. queries - 1}, shuffled by
 * Fisher-Yates from the last index down, with {@code j = unsigned(next()) mod (i + 1)}. {@code
 * next()} is SplitMix64 whose state starts at {@code seed XOR ((client + 1) * 0x9E3779B97F4A7C15)},
 * all arithmetic modulo 2^64.
 *
 * <p>Lifetime: one per client thread; not thread-safe.
 */
final class ClientOrder {

  private static final long GOLDEN = 0x9E3779B97F4A7C15L;

  private final int[] round;
  private long state;
  private int position;

  ClientOrder(long seed, int client, int queries) {
    if (queries < 1 || client < 0) {
      throw new IllegalArgumentException("queries " + queries + ", client " + client);
    }
    this.round = new int[queries];
    this.state = seed ^ ((client + 1L) * GOLDEN);
    this.position = queries;
  }

  /** The next query index of this client. */
  int next() {
    if (position == round.length) {
      shuffle();
      position = 0;
    }
    return round[position++];
  }

  private void shuffle() {
    for (int i = 0; i < round.length; i++) {
      round[i] = i;
    }
    for (int i = round.length - 1; i > 0; i--) {
      int j = (int) Long.remainderUnsigned(splitMix(), i + 1);
      int swap = round[i];
      round[i] = round[j];
      round[j] = swap;
    }
  }

  private long splitMix() {
    state += GOLDEN;
    long z = state;
    z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
    z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
    return z ^ (z >>> 31);
  }
}
