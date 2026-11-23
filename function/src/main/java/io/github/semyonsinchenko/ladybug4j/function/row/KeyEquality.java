package io.github.semyonsinchenko.ladybug4j.function.row;

/**
 * The key equality a hash table or a vector key comparison uses, chosen once per table or call by
 * its owner, never per row. Only nulls and {@code FLOAT}/{@code DOUBLE} values depend on it; every
 * other key type compares the same way under both, {@code INTERVAL} by its normalized key.
 *
 * <p>Lifetime: immutable metadata ({@code IMMUTABLE_PLAN}).
 */
public enum KeyEquality {
  /**
   * Hash-join equality, native {@code Equals}: a null key matches nothing and floating values
   * compare by IEEE {@code ==}, so {@code -0.0} equals {@code 0.0} and a NaN matches nothing.
   */
  JOIN,
  /**
   * Grouping equality of {@code GROUP BY}, {@code DISTINCT} and the {@code DISTINCT} aggregates: a
   * null equals a null, {@code -0.0} equals {@code 0.0}, and every NaN, of any sign and payload,
   * equals every other NaN, so all NaNs form one group (change 135.17, D2; native {@code v0.22.1}
   * makes one group per NaN row).
   */
  GROUPING;

  /** Whether two null keys are equal. */
  public boolean nullsEqual() {
    return this == GROUPING;
  }
}
